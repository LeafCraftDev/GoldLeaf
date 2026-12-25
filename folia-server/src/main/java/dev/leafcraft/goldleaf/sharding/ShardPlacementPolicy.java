package dev.leafcraft.goldleaf.sharding;

import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Deterministic spatial placement and declustered RAID-1 redundancy policy for native {@code .lca}
 * sharding ({@code goldleaf-ADR-036} §3.4–§3.6, A.3.1–A.3.3, {@code S-004}, {@code S-005}).
 *
 * <p>All GoldLeaf shards and Quicksilver proxies execute the exact same Exponential Weighted
 * Rendezvous Hashing (E-HRW) and coarse-grid {@code 4x4} super-region partitioner so independent
 * nodes converge identically without external consensus.</p>
 */
public final class ShardPlacementPolicy {

    private static final byte[] EHRW_DOMAIN_PREFIX = "GL-HRW-v1\0".getBytes(StandardCharsets.UTF_8);
    private static final double TWO_POW_53 = (double) (1L << 53);
    private static final double MAX_STRICT_UNIT = Math.nextDown(1.0D);
    private static final ThreadLocal<MessageDigest> SHA256_LOCAL = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", ex);
        }
    });

    /** Releases the calling thread's cached SHA-256 digest instance ({@code S-002}). */
    public static void clearThreadLocalDigest() {
        SHA256_LOCAL.remove();
    }

    public static final int MIN_CAPACITY_WEIGHT_MILLI = 250;
    public static final int MAX_CAPACITY_WEIGHT_MILLI = 16_000;
    public static final int DEFAULT_CAPACITY_WEIGHT_MILLI = 1_000;
    public static final int SUPER_REGION_SIZE = 4;

    public enum PolicyMode {
        NONE,
        STATIC,
        SPATIAL_DECLUSTERED_RAID1;

        public static PolicyMode parse(final @Nullable String raw) {
            if (raw == null || raw.isBlank()) {
                return SPATIAL_DECLUSTERED_RAID1;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "NONE" -> NONE;
                case "STATIC" -> STATIC;
                default -> SPATIAL_DECLUSTERED_RAID1;
            };
        }
    }

    public record ShardCandidate(
        String shardId,
        String localeGroup,
        int capacityWeightMilli,
        int activePlayers,
        double msptMean,
        boolean active
    ) {
        public ShardCandidate {
            Objects.requireNonNull(shardId, "shardId");
            if (shardId.isBlank()) {
                throw new IllegalArgumentException("shardId must not be blank");
            }
            localeGroup = normalizeLocale(localeGroup);
            capacityWeightMilli = clampWeightMilli(capacityWeightMilli);
            activePlayers = Math.max(0, activePlayers);
            msptMean = Double.isFinite(msptMean) && msptMean >= 0.0D ? msptMean : 0.0D;
        }

        public boolean isUnsaturated(final int softPlayerCap, final double msptSoftCeiling) {
            return this.activePlayers < softPlayerCap && this.msptMean < msptSoftCeiling;
        }
    }

    public record StaticTerritory(
        String worldId,
        int minRegionX,
        int maxRegionX,
        int minRegionZ,
        int maxRegionZ,
        String primaryShardId
    ) {
        public StaticTerritory {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(primaryShardId, "primaryShardId");
            if (worldId.isBlank() || primaryShardId.isBlank()) {
                throw new IllegalArgumentException("worldId and primaryShardId must not be blank");
            }
            if (minRegionX > maxRegionX || minRegionZ > maxRegionZ) {
                throw new IllegalArgumentException("StaticTerritory min must be <= max");
            }
        }

        public boolean matches(final String worldId, final int regionX, final int regionZ) {
            return this.worldId.equals(worldId)
                && regionX >= this.minRegionX && regionX <= this.maxRegionX
                && regionZ >= this.minRegionZ && regionZ <= this.maxRegionZ;
        }
    }

    private record RankedCandidate(String shardId, double score, long hash64) {
        static final Comparator<RankedCandidate> ORDER = (a, b) -> {
            final int scoreCmp = Double.compare(b.score, a.score);
            if (scoreCmp != 0) {
                return scoreCmp;
            }
            final int hashCmp = Long.compareUnsigned(b.hash64, a.hash64);
            if (hashCmp != 0) {
                return hashCmp;
            }
            return a.shardId.compareTo(b.shardId);
        };
    }

    private ShardPlacementPolicy() {
    }

    public static int clampWeightMilli(final int capacityWeightMilli) {
        if (capacityWeightMilli <= 0) {
            return DEFAULT_CAPACITY_WEIGHT_MILLI;
        }
        return Math.max(MIN_CAPACITY_WEIGHT_MILLI, Math.min(MAX_CAPACITY_WEIGHT_MILLI, capacityWeightMilli));
    }

    public static String normalizeLocale(final @Nullable String localeGroup) {
        if (localeGroup == null || localeGroup.isBlank()) {
            return "global";
        }
        return localeGroup.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Computes the exact {@code goldleaf-ADR-036} A.3.3 automatic {@code capacityWeightMilli} in
     * {@code [250, 16000]} from CPU cores, JVM max heap bytes, and free NVMe MiB.
     */
    public static int computeAutoCapacityWeightMilli(
        final int availableProcessors,
        final long maxHeapBytes,
        final long nvmeFreeMb
    ) {
        final double cpuFactor = Math.max(1, availableProcessors) / 4.0D;
        final double heapGiB = Math.max(1.0D, Math.max(0L, maxHeapBytes) / 1_073_741_824.0D);
        final double heapFactor = heapGiB / 8.0D;
        final double nvmeFactor = Math.max(0.25D, Math.min(4.0D, Math.max(0L, nvmeFreeMb) / 51_200.0D));
        final double weight = Math.max(
            0.25D,
            Math.min(16.0D, 0.55D * cpuFactor + 0.35D * heapFactor + 0.10D * nvmeFactor)
        );
        return clampWeightMilli((int) Math.round(weight * 1_000.0D));
    }

    /**
     * Computes the deterministic 64-bit unsigned E-HRW hash ({@code goldleaf-ADR-036} A.3.1):
     * {@code SHA-256(UTF8("GL-HRW-v1\0") || UTF8(worldId) || 0x00 || int32be(rx) || int32be(rz) || 0x00 || UTF8(shardId))}.
     */
    public static long computeEhrwHash64(
        final String worldId,
        final int rx,
        final int rz,
        final String shardId
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(shardId, "shardId");
        final byte[] worldBytes = worldId.getBytes(StandardCharsets.UTF_8);
        final byte[] shardBytes = shardId.getBytes(StandardCharsets.UTF_8);
        final ByteBuffer input = ByteBuffer.allocate(
            EHRW_DOMAIN_PREFIX.length + worldBytes.length + 1 + 8 + 1 + shardBytes.length
        );
        input.put(EHRW_DOMAIN_PREFIX);
        input.put(worldBytes);
        input.put((byte) 0);
        input.putInt(rx);
        input.putInt(rz);
        input.put((byte) 0);
        input.put(shardBytes);
        final MessageDigest digest = SHA256_LOCAL.get();
        digest.reset();
        final byte[] hash = digest.digest(input.array());
        return ((hash[0] & 0xFFL) << 56)
            | ((hash[1] & 0xFFL) << 48)
            | ((hash[2] & 0xFFL) << 40)
            | ((hash[3] & 0xFFL) << 32)
            | ((hash[4] & 0xFFL) << 24)
            | ((hash[5] & 0xFFL) << 16)
            | ((hash[6] & 0xFFL) << 8)
            | (hash[7] & 0xFFL);
    }

    /**
     * Computes the exact {@code goldleaf-ADR-036} A.3.1 E-HRW score {@code -w_s / ln(u)} using
     * IEEE-754 53-bit uniform mapping, guarding {@code u = 1.0} from producing {@code -Infinity}.
     */
    public static double computeEhrwScore(final long hash64, final int capacityWeightMilli) {
        final double weight = clampWeightMilli(capacityWeightMilli) / 1_000.0D;
        final double rawU = ((double) (hash64 >>> 11) + 1.0D) / TWO_POW_53;
        final double u = Math.min(rawU, MAX_STRICT_UNIT);
        return -weight / Math.log(u);
    }

    /**
     * Resolves primary ownership for region {@code (worldId, regionX, regionZ)} using the exact
     * {@code goldleaf-ADR-036} A.3.2 3-step partitioner:
     * <ol>
     *   <li>Matching {@code staticTerritories} entry whose named shard is {@code ACTIVE}.</li>
     *   <li>Existing unexpired lease {@code existingOwnerShardId}, if present.</li>
     *   <li>Coarse-grid {@code 4x4} super-region E-HRW filtered by (same locale &amp; unsaturated)
     *       -&gt; (global unsaturated) -&gt; (global ACTIVE).</li>
     * </ol>
     */
    public static @Nullable String selectPrimaryForRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final @Nullable String requestingLocaleGroup,
        final @Nullable String existingOwnerShardId,
        final Collection<ShardCandidate> candidates,
        final Collection<StaticTerritory> staticTerritories,
        final int softPlayerCap,
        final double msptSoftCeiling
    ) {
        Objects.requireNonNull(worldId, "worldId");
        final Map<String, ShardCandidate> activeById = new LinkedHashMap<>();
        if (candidates != null) {
            for (final ShardCandidate candidate : candidates) {
                if (candidate != null && candidate.active()) {
                    activeById.put(candidate.shardId(), candidate);
                }
            }
        }
        if (staticTerritories != null) {
            for (final StaticTerritory territory : staticTerritories) {
                if (territory != null && territory.matches(worldId, regionX, regionZ)) {
                    if (activeById.containsKey(territory.primaryShardId())) {
                        return territory.primaryShardId();
                    }
                }
            }
        }
        if (existingOwnerShardId != null && !existingOwnerShardId.isBlank()) {
            return existingOwnerShardId;
        }
        if (activeById.isEmpty()) {
            return null;
        }
        final String normLocale = normalizeLocale(requestingLocaleGroup);
        final boolean isGlobalLocale = "global".equals(normLocale);
        final List<ShardCandidate> sameLocaleUnsaturated = new ArrayList<>();
        final List<ShardCandidate> globalUnsaturated = new ArrayList<>();
        final List<ShardCandidate> allActive = new ArrayList<>(activeById.values());

        for (final ShardCandidate candidate : allActive) {
            final boolean unsaturated = candidate.isUnsaturated(softPlayerCap, msptSoftCeiling);
            if (unsaturated) {
                globalUnsaturated.add(candidate);
                if (!isGlobalLocale && normLocale.equals(candidate.localeGroup())) {
                    sameLocaleUnsaturated.add(candidate);
                }
            }
        }
        final List<ShardCandidate> pool;
        if (!sameLocaleUnsaturated.isEmpty()) {
            pool = sameLocaleUnsaturated;
        } else if (!globalUnsaturated.isEmpty()) {
            pool = globalUnsaturated;
        } else {
            pool = buildOverloadWeightedPool(allActive, softPlayerCap, msptSoftCeiling);
        }
        final int superX = Math.floorDiv(regionX, SUPER_REGION_SIZE);
        final int superZ = Math.floorDiv(regionZ, SUPER_REGION_SIZE);
        final List<String> ranked = rankCandidatesByEhrw(worldId, superX, superZ, pool, 1);
        return ranked.isEmpty() ? null : ranked.get(0);
    }

    private static List<ShardCandidate> buildOverloadWeightedPool(
        final List<ShardCandidate> allActive,
        final int softPlayerCap,
        final double msptSoftCeiling
    ) {
        final double safePlayerCap = Math.max(1, softPlayerCap);
        final double safeMsptCeiling = Math.max(1.0D, Double.isFinite(msptSoftCeiling) ? msptSoftCeiling : 40.0D);
        final List<ShardCandidate> adjusted = new ArrayList<>(allActive.size());
        for (final ShardCandidate c : allActive) {
            final double playerOverload = c.activePlayers() / safePlayerCap;
            final double msptOverload = c.msptMean() / safeMsptCeiling;
            final double overloadFactor = Math.max(1.0D, Math.max(playerOverload, msptOverload));
            final int effectiveWeightMilli = clampWeightMilli((int) Math.round(c.capacityWeightMilli() / overloadFactor));
            adjusted.add(new ShardCandidate(
                c.shardId(),
                c.localeGroup(),
                effectiveWeightMilli,
                c.activePlayers(),
                c.msptMean(),
                c.active()
            ));
        }
        return adjusted;
    }

    /**
     * Selects up to {@code replicationFactor - 1} designated RAID-1 backup shards for
     * {@code (worldId, regionX, regionZ)} per {@code goldleaf-ADR-036} §3.4.2, §3.4.3, and §3.5.1:
     * <ol>
     *   <li><b>Offload-as-Replica (§3.4.3):</b> active crowd-offload shards ranked by E-HRW.</li>
     *   <li><b>Overlap-as-Replica (§3.4.2):</b> adjacent border neighbor shards ranked by E-HRW.</li>
     *   <li><b>Declustered RAID-1 Interior (§3.5.1):</b> remaining healthy shards in
     *       {@code S \ {primary}} ranked by E-HRW.</li>
     * </ol>
     */
    public static List<String> selectBackupShards(
        final String worldId,
        final int regionX,
        final int regionZ,
        final @Nullable String primaryShardId,
        final @Nullable Collection<String> adjacentNeighborShardIds,
        final @Nullable Collection<String> activeOffloadShardIds,
        final Collection<ShardCandidate> healthyCandidates,
        final int replicationFactor,
        final boolean overlapAsReplica,
        final boolean offloadAsReplica,
        final PolicyMode policyMode
    ) {
        Objects.requireNonNull(worldId, "worldId");
        if (policyMode == PolicyMode.NONE
            || replicationFactor <= 1
            || primaryShardId == null
            || primaryShardId.isBlank()
            || healthyCandidates == null
            || healthyCandidates.isEmpty()) {
            return List.of();
        }
        final int needed = replicationFactor - 1;
        final Map<String, ShardCandidate> eligibleById = new LinkedHashMap<>();
        for (final ShardCandidate candidate : healthyCandidates) {
            if (candidate != null && candidate.active() && !primaryShardId.equals(candidate.shardId())) {
                eligibleById.put(candidate.shardId(), candidate);
            }
        }
        if (eligibleById.isEmpty()) {
            return List.of();
        }

        final Set<String> selected = new LinkedHashSet<>(needed);

        // 1. Offload-as-Replica (§3.4.3)
        if (offloadAsReplica && activeOffloadShardIds != null && !activeOffloadShardIds.isEmpty()) {
            final List<ShardCandidate> offloadPool = filterByIds(eligibleById, activeOffloadShardIds, selected);
            selected.addAll(rankCandidatesByEhrw(worldId, regionX, regionZ, offloadPool, needed - selected.size()));
        }

        // 2. Overlap-as-Replica (§3.4.2)
        if (selected.size() < needed
            && overlapAsReplica
            && adjacentNeighborShardIds != null
            && !adjacentNeighborShardIds.isEmpty()) {
            final List<ShardCandidate> neighborPool = filterByIds(eligibleById, adjacentNeighborShardIds, selected);
            selected.addAll(rankCandidatesByEhrw(worldId, regionX, regionZ, neighborPool, needed - selected.size()));
        }

        // 3. Declustered RAID-1 Interior E-HRW (§3.5.1)
        if (selected.size() < needed) {
            final List<ShardCandidate> remainingPool = new ArrayList<>();
            for (final ShardCandidate candidate : eligibleById.values()) {
                if (!selected.contains(candidate.shardId())) {
                    remainingPool.add(candidate);
                }
            }
            selected.addAll(rankCandidatesByEhrw(worldId, regionX, regionZ, remainingPool, needed - selected.size()));
        }

        return List.copyOf(selected);
    }

    /**
     * Returns {@code true} iff {@code candidateShardId} is a designated RAID-1 backup mirror for
     * {@code (worldId, regionX, regionZ)}.
     */
    public static boolean isDesignatedBackup(
        final String worldId,
        final int regionX,
        final int regionZ,
        final @Nullable String primaryShardId,
        final @Nullable String candidateShardId,
        final @Nullable Collection<String> adjacentNeighborShardIds,
        final @Nullable Collection<String> activeOffloadShardIds,
        final Collection<ShardCandidate> healthyCandidates,
        final int replicationFactor,
        final boolean overlapAsReplica,
        final boolean offloadAsReplica,
        final PolicyMode policyMode
    ) {
        if (candidateShardId == null || candidateShardId.isBlank() || candidateShardId.equals(primaryShardId)) {
            return false;
        }
        return selectBackupShards(
            worldId,
            regionX,
            regionZ,
            primaryShardId,
            adjacentNeighborShardIds,
            activeOffloadShardIds,
            healthyCandidates,
            replicationFactor,
            overlapAsReplica,
            offloadAsReplica,
            policyMode
        ).contains(candidateShardId);
    }

    private static List<ShardCandidate> filterByIds(
        final Map<String, ShardCandidate> eligibleById,
        final Collection<String> ids,
        final Set<String> exclude
    ) {
        final List<ShardCandidate> out = new ArrayList<>();
        final Set<String> seen = new LinkedHashSet<>();
        for (final String id : ids) {
            if (id != null && !exclude.contains(id) && seen.add(id)) {
                final ShardCandidate candidate = eligibleById.get(id);
                if (candidate != null) {
                    out.add(candidate);
                }
            }
        }
        return out;
    }

    /**
     * Deterministically ranks up to {@code limit} active shards for {@code (worldId, regionX, regionZ)}
     * using {@code goldleaf-ADR-036} A.3.1 Exponential Weighted Rendezvous Hashing (E-HRW).
     * Used by declustered RAID-1 placement and {@code ErasureCodedPeerBlobStore} stripe selection.
     */
    public static List<String> rankCandidatesForRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final @Nullable Collection<ShardCandidate> candidates,
        final int limit
    ) {
        Objects.requireNonNull(worldId, "worldId");
        if (candidates == null || candidates.isEmpty() || limit <= 0) {
            return List.of();
        }
        final Map<String, ShardCandidate> activeById = new LinkedHashMap<>();
        for (final ShardCandidate candidate : candidates) {
            if (candidate != null && candidate.active()) {
                activeById.put(candidate.shardId(), candidate);
            }
        }
        if (activeById.isEmpty()) {
            return List.of();
        }
        return List.copyOf(rankCandidatesByEhrw(worldId, regionX, regionZ, activeById.values(), limit));
    }

    private static List<String> rankCandidatesByEhrw(
        final String worldId,
        final int rx,
        final int rz,
        final Collection<ShardCandidate> pool,
        final int limit
    ) {
        if (pool.isEmpty() || limit <= 0) {
            return List.of();
        }
        final List<RankedCandidate> ranked = new ArrayList<>(pool.size());
        for (final ShardCandidate candidate : pool) {
            final long h64 = computeEhrwHash64(worldId, rx, rz, candidate.shardId());
            final double score = computeEhrwScore(h64, candidate.capacityWeightMilli());
            ranked.add(new RankedCandidate(candidate.shardId(), score, h64));
        }
        ranked.sort(RankedCandidate.ORDER);
        final int count = Math.min(limit, ranked.size());
        final List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(ranked.get(i).shardId());
        }
        return out;
    }

    /**
     * Immutable peer load snapshot used by perimeter-penalized dynamic load rebalancing
     * ({@code goldleaf-ADR-036} §3.1.2).
     */
    public record ShardLoadSnapshot(
        String shardId,
        double msptMean,
        int activePlayers,
        boolean active
    ) {
        public ShardLoadSnapshot {
            Objects.requireNonNull(shardId, "shardId");
            if (shardId.isBlank()) {
                throw new IllegalArgumentException("shardId must not be blank");
            }
            msptMean = Double.isFinite(msptMean) && msptMean >= 0.0D ? msptMean : 0.0D;
            activePlayers = Math.max(0, activePlayers);
        }
    }

    /**
     * Optimal boundary section migration selected by {@link #selectRebalanceCandidate}.
     */
    public record RebalanceCandidate(
        String worldId,
        int sectionX,
        int sectionZ,
        String targetShardId,
        double costReduction
    ) {
        public RebalanceCandidate {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(targetShardId, "targetShardId");
        }
    }

    /**
     * Evaluates {@code Cost = alpha * LoadImbalance + beta * SeamPerimeter} across locally owned
     * boundary sections and selects the migration yielding the largest strictly positive
     * {@code costReduction} ({@code goldleaf-ADR-036} §3.1.2).
     *
     * <p>When an underloaded peer already owns sections in the same world, only boundary sections
     * adjacent to that peer's territory are eligible so contiguous territories grow cleanly without
     * checkerboard fragmentation. When an underloaded peer currently owns zero sections in that
     * world, peripheral edge sections (minimal added perimeter) are eligible to seed it.</p>
     */
    public static Optional<RebalanceCandidate> selectRebalanceCandidate(
        final String localShardId,
        final double localMsptMean,
        final int localActivePlayers,
        final Collection<RegionShardFence.RegionLeaseRecord> clusterLeases,
        final Map<String, ShardLoadSnapshot> peerLoads,
        final double minMsptDelta,
        final double seamPerimeterWeight,
        final @Nullable Set<GoldLeafShardLeaseTable.SectionKey> blockedSections
    ) {
        if (localShardId == null || localShardId.isBlank()
            || clusterLeases == null || clusterLeases.isEmpty()
            || peerLoads == null || peerLoads.isEmpty()
            || !Double.isFinite(localMsptMean)
            || !Double.isFinite(minMsptDelta) || minMsptDelta <= 0.0D
            || !Double.isFinite(seamPerimeterWeight) || seamPerimeterWeight < 0.0D) {
            return Optional.empty();
        }

        final Map<GoldLeafShardLeaseTable.SectionKey, String> ownerBySection = new HashMap<>(clusterLeases.size() * 2);
        final Map<String, Map<String, Integer>> worldLeaseCountByShard = new HashMap<>();
        final List<RegionShardFence.RegionLeaseRecord> localLeases = new ArrayList<>();
        for (final RegionShardFence.RegionLeaseRecord lease : clusterLeases) {
            if (lease == null) {
                continue;
            }
            final GoldLeafShardLeaseTable.SectionKey key =
                new GoldLeafShardLeaseTable.SectionKey(lease.worldName(), lease.sectionX(), lease.sectionZ());
            ownerBySection.put(key, lease.ownerShardId());
            worldLeaseCountByShard
                .computeIfAbsent(lease.ownerShardId(), ignored -> new HashMap<>())
                .merge(lease.worldName(), 1, Integer::sum);
            if (localShardId.equals(lease.ownerShardId())) {
                if (blockedSections == null || !blockedSections.contains(key)) {
                    localLeases.add(lease);
                }
            }
        }
        if (localLeases.isEmpty()) {
            return Optional.empty();
        }

        RebalanceCandidate best = null;
        for (final ShardLoadSnapshot peer : peerLoads.values()) {
            if (peer == null || !peer.active() || localShardId.equals(peer.shardId())) {
                continue;
            }
            final double msptDelta = localMsptMean - peer.msptMean();
            if (msptDelta < minMsptDelta) {
                continue;
            }
            final double loadBenefit = msptDelta + 0.5D * Math.max(0, localActivePlayers - peer.activePlayers());
            final Map<String, Integer> peerWorldCounts =
                worldLeaseCountByShard.getOrDefault(peer.shardId(), Map.of());

            for (final RegionShardFence.RegionLeaseRecord lease : localLeases) {
                final String worldId = lease.worldName();
                final int sx = lease.sectionX();
                final int sz = lease.sectionZ();
                int localNeighbors = 0;
                int targetNeighbors = 0;
                final int[][] dirs = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
                for (final int[] d : dirs) {
                    final String neighborOwner = ownerBySection.get(
                        new GoldLeafShardLeaseTable.SectionKey(worldId, sx + d[0], sz + d[1])
                    );
                    if (localShardId.equals(neighborOwner)) {
                        localNeighbors++;
                    } else if (peer.shardId().equals(neighborOwner)) {
                        targetNeighbors++;
                    }
                }
                final int peerLeasesInWorld = peerWorldCounts.getOrDefault(worldId, 0);
                if (peerLeasesInWorld > 0 && targetNeighbors == 0) {
                    // Require contiguity with the peer's existing territory to prevent checkerboard seams.
                    continue;
                }
                final int deltaPerimeter = localNeighbors - targetNeighbors;
                final double costReduction = loadBenefit - (seamPerimeterWeight * deltaPerimeter);
                if (costReduction <= 0.0D) {
                    continue;
                }
                final RebalanceCandidate candidate = new RebalanceCandidate(
                    worldId, sx, sz, peer.shardId(), costReduction
                );
                if (isBetterRebalanceCandidate(candidate, best)) {
                    best = candidate;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    private static boolean isBetterRebalanceCandidate(
        final RebalanceCandidate candidate,
        final @Nullable RebalanceCandidate currentBest
    ) {
        if (currentBest == null) {
            return true;
        }
        final int cmp = Double.compare(candidate.costReduction(), currentBest.costReduction());
        if (cmp != 0) {
            return cmp > 0;
        }
        final int worldCmp = candidate.worldId().compareTo(currentBest.worldId());
        if (worldCmp != 0) {
            return worldCmp < 0;
        }
        final int xCmp = Integer.compare(candidate.sectionX(), currentBest.sectionX());
        if (xCmp != 0) {
            return xCmp < 0;
        }
        final int zCmp = Integer.compare(candidate.sectionZ(), currentBest.sectionZ());
        if (zCmp != 0) {
            return zCmp < 0;
        }
        return candidate.targetShardId().compareTo(currentBest.targetShardId()) < 0;
    }
}
