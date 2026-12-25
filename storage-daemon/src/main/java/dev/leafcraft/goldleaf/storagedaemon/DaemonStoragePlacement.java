package dev.leafcraft.goldleaf.storagedaemon;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Pure-Java Exponential Weighted Rendezvous Hashing ({@code E-HRW}, {@code GL-HRW-v1}) over the
 * independent {@code S_storage} membership plane ({@code goldleaf-ADR-036} A.3.1,
 * {@code goldleaf-ADR-043} {@code STORAGE-02}, {@code S-004}).
 *
 * <p>Matches {@code ShardPlacementPolicy#computeEhrwHash64} and {@code computeEhrwScore}
 * bit-for-bit while hashing strictly over {@code S_storage} members ({@code STORAGE_ONLINE}) so
 * {@code S_compute} hibernation or wake produces {@code 0 B} of RAID-1 or EC remapping.</p>
 *
 * @governedBy goldleaf-ADR-036, goldleaf-ADR-043
 * @trace REQ-GL-SHARD-003, REQ-GL-SHARD-008, S-004
 */
public final class DaemonStoragePlacement {

    public static final int STORAGE_STATE_ONLINE = 1;
    public static final int STORAGE_STATE_DEGRADED = 2;
    public static final int STORAGE_STATE_OFFLINE = 3;

    public static final int MIN_CAPACITY_WEIGHT_MILLI = 250;
    public static final int MAX_CAPACITY_WEIGHT_MILLI = 16_000;
    public static final int DEFAULT_CAPACITY_WEIGHT_MILLI = 1_000;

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

    private DaemonStoragePlacement() {
    }

    /** Immutable {@code S_storage} placement candidate decoupled from compute JVM state. */
    public record StorageMember(
        String storageNodeId,
        String localeGroup,
        int capacityWeightMilli,
        int storageState
    ) {
        public StorageMember {
            Objects.requireNonNull(storageNodeId, "storageNodeId");
            if (storageNodeId.isBlank()) {
                throw new IllegalArgumentException("storageNodeId must not be blank");
            }
            localeGroup = localeGroup == null || localeGroup.isBlank() ? "default" : localeGroup.trim();
            capacityWeightMilli = clampWeightMilli(capacityWeightMilli);
            if (storageState < STORAGE_STATE_ONLINE || storageState > STORAGE_STATE_OFFLINE) {
                throw new IllegalArgumentException("storageState must be 1..3, got: " + storageState);
            }
        }

        public boolean isOnline() {
            return this.storageState == STORAGE_STATE_ONLINE;
        }
    }

    private record ScoredMember(String nodeId, double score) {
    }

    public static int clampWeightMilli(final int weightMilli) {
        return Math.max(MIN_CAPACITY_WEIGHT_MILLI, Math.min(MAX_CAPACITY_WEIGHT_MILLI, weightMilli));
    }

    /**
     * Computes the deterministic 64-bit unsigned E-HRW hash matching
     * {@code ShardPlacementPolicy#computeEhrwHash64} bit-for-bit.
     */
    public static long computeEhrwHash64(
        final String worldId,
        final int rx,
        final int rz,
        final String storageNodeId
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(storageNodeId, "storageNodeId");
        final byte[] worldBytes = worldId.getBytes(StandardCharsets.UTF_8);
        final byte[] nodeBytes = storageNodeId.getBytes(StandardCharsets.UTF_8);
        final ByteBuffer input = ByteBuffer.allocate(
            EHRW_DOMAIN_PREFIX.length + worldBytes.length + 1 + 8 + 1 + nodeBytes.length
        );
        input.put(EHRW_DOMAIN_PREFIX);
        input.put(worldBytes);
        input.put((byte) 0);
        input.putInt(rx);
        input.putInt(rz);
        input.put((byte) 0);
        input.put(nodeBytes);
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

    /** Computes the exact E-HRW score {@code -w_s / ln(u)} matching {@code ShardPlacementPolicy}. */
    public static double computeEhrwScore(final long hash64, final int capacityWeightMilli) {
        final double weight = clampWeightMilli(capacityWeightMilli) / 1_000.0D;
        final double rawU = ((double) (hash64 >>> 11) + 1.0D) / TWO_POW_53;
        final double u = Math.min(rawU, MAX_STRICT_UNIT);
        return -weight / Math.log(u);
    }

    /**
     * Ranks up to {@code limit} {@code STORAGE_ONLINE} members for region
     * {@code (worldId, regionX, regionZ)} in descending E-HRW score order with lexicographical
     * tie-breaking.
     */
    public static List<String> rankOnlineStorageNodes(
        final String worldId,
        final int regionX,
        final int regionZ,
        final Collection<StorageMember> members,
        final int limit
    ) {
        Objects.requireNonNull(worldId, "worldId");
        if (members == null || members.isEmpty() || limit <= 0) {
            return List.of();
        }
        final Map<String, StorageMember> dedup = new LinkedHashMap<>();
        for (final StorageMember member : members) {
            if (member != null && member.isOnline()) {
                dedup.put(member.storageNodeId(), member);
            }
        }
        if (dedup.isEmpty()) {
            return List.of();
        }
        final List<ScoredMember> scored = new ArrayList<>(dedup.size());
        for (final StorageMember member : dedup.values()) {
            final long h = computeEhrwHash64(worldId, regionX, regionZ, member.storageNodeId());
            scored.add(new ScoredMember(member.storageNodeId(), computeEhrwScore(h, member.capacityWeightMilli())));
        }
        scored.sort(
            Comparator.comparingDouble(ScoredMember::score).reversed()
                .thenComparing(ScoredMember::nodeId)
        );
        final int count = Math.min(limit, scored.size());
        final List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(scored.get(i).nodeId());
        }
        return List.copyOf(out);
    }

    /**
     * Selects up to {@code replicationFactor - 1} designated RAID-1 backup {@code S_storage}
     * daemons for {@code (worldId, regionX, regionZ)}, excluding {@code primaryStorageNodeId}
     * ({@code STORAGE-02}).
     */
    public static List<String> selectBackupStorageNodes(
        final String worldId,
        final int regionX,
        final int regionZ,
        final @Nullable String primaryStorageNodeId,
        final Collection<StorageMember> storageMembers,
        final int replicationFactor
    ) {
        Objects.requireNonNull(worldId, "worldId");
        if (replicationFactor <= 1 || storageMembers == null || storageMembers.isEmpty()) {
            return List.of();
        }
        final List<StorageMember> eligible = new ArrayList<>(storageMembers.size());
        for (final StorageMember member : storageMembers) {
            if (member != null && member.isOnline()
                && (primaryStorageNodeId == null || !primaryStorageNodeId.equals(member.storageNodeId()))) {
                eligible.add(member);
            }
        }
        return rankOnlineStorageNodes(worldId, regionX, regionZ, eligible, replicationFactor - 1);
    }

    /**
     * Selects up to {@code dataShards + parityShards} distinct {@code STORAGE_ONLINE} peers for a
     * Reed-Solomon erasure stripe ({@code STORAGE-02}).
     */
    public static List<String> selectEcStripeNodes(
        final String worldId,
        final int regionX,
        final int regionZ,
        final Collection<StorageMember> storageMembers,
        final int dataShards,
        final int parityShards
    ) {
        DaemonReedSolomonCodec.validateParams(dataShards, parityShards);
        return rankOnlineStorageNodes(worldId, regionX, regionZ, storageMembers, dataShards + parityShards);
    }

    /**
     * Selects the deterministic lowest-ID {@code STORAGE_ONLINE} daemon authorized to execute
     * grace-gated offline RAID/EC healing ({@code goldleaf-ADR-043} §4.2, {@code STORAGE-06}).
     */
    public static @Nullable String selectHealerCoordinator(final Collection<StorageMember> storageMembers) {
        if (storageMembers == null || storageMembers.isEmpty()) {
            return null;
        }
        String lowest = null;
        for (final StorageMember member : storageMembers) {
            if (member != null && member.isOnline()) {
                if (lowest == null || member.storageNodeId().compareTo(lowest) < 0) {
                    lowest = member.storageNodeId();
                }
            }
        }
        return lowest;
    }

    /** Baseline NVMe volume size ({@code 50 GiB} = {@code 51,200 MiB}) corresponding to {@code W_stor = 1.0}. */
    public static final double STORAGE_BASELINE_MB = 51_200.0D;

    /** Minimum free-space ratio ({@code 5%}) required for new storage admission ({@code BAL-01}, {@code S-004}). */
    public static final double MIN_ADMISSION_FREE_RATIO = 0.05D;

    /** Free-space ratio ({@code 15%}) above which headroom damping is {@code 1.0} ({@code BAL-01}). */
    public static final double FULL_HEADROOM_FREE_RATIO = 0.15D;

    /** Default WAL backlog soft cap ({@code 256 MiB}) used in {@link #computeHealScore}. */
    public static final long DEFAULT_WAL_SOFT_CAP_BYTES = 256L * 1024L * 1024L;

    /** Candidate snapshot for headroom-ranked RAID-5/6 heal replacement ({@code goldleaf-ADR-059} {@code BAL-07}). */
    public record StorageHealCandidate(
        String storageNodeId,
        String localeGroup,
        int storageState,
        long nvmeFreeMb,
        long nvmeTotalMb,
        int ecFragmentCount,
        long walBacklogBytes,
        int storageWeightMilli
    ) {
        public boolean isOnline() {
            return this.storageState == STORAGE_STATE_ONLINE;
        }
    }

    /**
     * Computes {@code freeHeadroomDamping(nvmeFreeMb, nvmeTotalMb)} per {@code goldleaf-ADR-059} §2.1:
     * {@code 1.0} for {@code freeRatio >= 0.15}, linear ramp down to {@code 0.25} at {@code 0.05},
     * and {@code 0.0} (admission-ineligible, fail-closed {@code S-004}) below {@code 0.05}.
     */
    public static double freeHeadroomDamping(final long nvmeFreeMb, final long nvmeTotalMb) {
        if (nvmeTotalMb <= 0L) {
            return nvmeFreeMb > 0L ? 1.0D : 0.0D;
        }
        final double freeRatio = Math.max(0.0D, Math.min(1.0D, (double) nvmeFreeMb / (double) nvmeTotalMb));
        if (freeRatio < MIN_ADMISSION_FREE_RATIO) {
            return 0.0D;
        }
        if (freeRatio >= FULL_HEADROOM_FREE_RATIO) {
            return 1.0D;
        }
        return 0.25D + 0.75D * ((freeRatio - MIN_ADMISSION_FREE_RATIO) / (FULL_HEADROOM_FREE_RATIO - MIN_ADMISSION_FREE_RATIO));
    }

    public static boolean isStorageAdmissionEligible(final long nvmeFreeMb, final long nvmeTotalMb) {
        return freeHeadroomDamping(nvmeFreeMb, nvmeTotalMb) > 0.0D;
    }

    /**
     * Computes {@code storageWeightMilli in [250, 16000]} from usable/total NVMe capacity
     * ({@code goldleaf-ADR-059} §2.1, {@code BAL-01}, {@code BAL-07}).
     */
    public static int computeStorageWeightMilli(final long nvmeFreeMb, final long nvmeTotalMb) {
        final long basisMb = nvmeTotalMb > 0L ? nvmeTotalMb : Math.max(0L, nvmeFreeMb);
        if (basisMb <= 0L) {
            return DEFAULT_CAPACITY_WEIGHT_MILLI;
        }
        final double wStor = Math.max(0.25D, Math.min(16.0D, basisMb / STORAGE_BASELINE_MB));
        final double damping = nvmeTotalMb > 0L ? freeHeadroomDamping(nvmeFreeMb, nvmeTotalMb) : 1.0D;
        if (damping <= 0.0D) {
            return MIN_CAPACITY_WEIGHT_MILLI;
        }
        return clampWeightMilli((int) Math.round(wStor * damping * 1_000.0D));
    }

    /**
     * Computes {@code HealScore(s)} per {@code goldleaf-ADR-059} §2.4 ({@code BAL-07}).
     */
    public static double computeHealScore(
        final StorageHealCandidate candidate,
        final double avgEcFragments,
        final long walSoftCapBytes
    ) {
        Objects.requireNonNull(candidate, "candidate");
        final double freeRatio = candidate.nvmeTotalMb() > 0L
            ? Math.max(0.0D, Math.min(1.0D, (double) candidate.nvmeFreeMb() / (double) candidate.nvmeTotalMb()))
            : (candidate.nvmeFreeMb() > 0L ? 1.0D : 0.0D);
        final double wStor = Math.max(0.25D, candidate.storageWeightMilli() / 1_000.0D);
        final double denom = Math.max(1.0D, wStor * Math.max(1.0D, avgEcFragments));
        final double fragLoad = Math.min(1.0D, Math.max(0, candidate.ecFragmentCount()) / denom);
        final double walCap = Math.max(1.0D, walSoftCapBytes > 0L ? walSoftCapBytes : DEFAULT_WAL_SOFT_CAP_BYTES);
        final double walLoad = Math.min(1.0D, Math.max(0L, candidate.walBacklogBytes()) / walCap);
        return 0.50D * freeRatio + 0.35D * (1.0D - fragLoad) + 0.15D * (1.0D - walLoad);
    }

    /**
     * Selects up to {@code neededCount} replacement {@code STORAGE_ONLINE} peers not already in
     * {@code excludedNodeIds} ranked descending by {@link #computeHealScore} with E-HRW hash order
     * as the deterministic tie-breaker ({@code goldleaf-ADR-059} {@code BAL-07}).
     */
    public static List<String> selectHeadroomRankedHealTargets(
        final String worldId,
        final int regionX,
        final int regionZ,
        final Collection<StorageHealCandidate> candidates,
        final Collection<String> excludedNodeIds,
        final int neededCount,
        final long walSoftCapBytes
    ) {
        Objects.requireNonNull(worldId, "worldId");
        if (neededCount <= 0 || candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        final java.util.Set<String> excluded = excludedNodeIds == null
            ? java.util.Set.of()
            : new java.util.HashSet<>(excludedNodeIds);
        final List<StorageHealCandidate> eligible = new ArrayList<>(candidates.size());
        long totalFrags = 0L;
        for (final StorageHealCandidate c : candidates) {
            if (c == null || !c.isOnline() || excluded.contains(c.storageNodeId())) {
                continue;
            }
            if (!isStorageAdmissionEligible(c.nvmeFreeMb(), c.nvmeTotalMb())) {
                continue;
            }
            eligible.add(c);
            totalFrags += Math.max(0, c.ecFragmentCount());
        }
        if (eligible.isEmpty()) {
            return List.of();
        }
        final double avgFrags = Math.max(1.0D, (double) totalFrags / (double) eligible.size());
        final List<ScoredHealCandidate> scored = new ArrayList<>(eligible.size());
        for (final StorageHealCandidate c : eligible) {
            final double healScore = computeHealScore(c, avgFrags, walSoftCapBytes);
            final double ehrwTieBreak = computeEhrwScore(
                computeEhrwHash64(worldId, regionX, regionZ, c.storageNodeId()),
                c.storageWeightMilli()
            );
            scored.add(new ScoredHealCandidate(c.storageNodeId(), healScore, ehrwTieBreak));
        }
        scored.sort((a, b) -> {
            final int cmpHeal = Double.compare(b.healScore(), a.healScore());
            if (cmpHeal != 0) {
                return cmpHeal;
            }
            final int cmpEhrw = Double.compare(b.ehrwTieBreak(), a.ehrwTieBreak());
            if (cmpEhrw != 0) {
                return cmpEhrw;
            }
            return a.nodeId().compareTo(b.nodeId());
        });
        final int limit = Math.min(neededCount, scored.size());
        final List<String> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            out.add(scored.get(i).nodeId());
        }
        return List.copyOf(out);
    }

    private record ScoredHealCandidate(String nodeId, double healScore, double ehrwTieBreak) {
    }
}
