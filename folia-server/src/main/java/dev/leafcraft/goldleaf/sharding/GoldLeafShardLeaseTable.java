package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Lock-free, epoch-fenced region-section lease table implementing the Layer 1
 * {@link RegionShardFence} SPI ({@code goldleaf-ADR-001} Stage 4, {@code S-004}, {@code S-005}).
 *
 * <p>Tracks active {@link RegionLeaseRecord} ownership per {@code (worldId, sectionX, sectionZ)}
 * so Folia's {@code ThreadedRegionizer} never merges local sections across remote-leased shard
 * boundaries, and Layer 2 Tier 4 RPC / arbitration can resolve remote owners in O(1) without
 * blocking any tick thread.</p>
 */
public final class GoldLeafShardLeaseTable implements RegionShardFence {

    public record SectionKey(String worldId, int sectionX, int sectionZ) {
        public SectionKey {
            Objects.requireNonNull(worldId, "worldId");
        }
    }

    @FunctionalInterface
    public interface CrowdOffloadMembershipCheck {
        boolean isLocalActiveOffloadMember(String worldId, int sectionX, int sectionZ);
    }

    private final String localNodeId;
    private final LongSupplier clockMs;
    private final long initialEpochFloor;
    private final AtomicLong expiredEpochWatermark = new AtomicLong(0L);
    private final ConcurrentHashMap<SectionKey, RegionLeaseRecord> leases = new ConcurrentHashMap<>();
    private volatile int handoffHysteresisBlocks = 0;
    private volatile @Nullable CrowdOffloadMembershipCheck crowdOffloadMembershipCheck;

    public GoldLeafShardLeaseTable(final String localNodeId) {
        this(localNodeId, System::currentTimeMillis, computeWallClockEpochFloor(System::currentTimeMillis));
    }

    public GoldLeafShardLeaseTable(final String localNodeId, final LongSupplier clockMs) {
        this(localNodeId, clockMs, 0L);
    }

    public GoldLeafShardLeaseTable(
        final String localNodeId,
        final LongSupplier clockMs,
        final long initialEpochFloor
    ) {
        Objects.requireNonNull(localNodeId, "localNodeId");
        if (localNodeId.isBlank()) {
            throw new IllegalArgumentException("localNodeId must not be blank");
        }
        this.localNodeId = localNodeId;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.initialEpochFloor = Math.max(0L, initialEpochFloor);
        this.expiredEpochWatermark.set(this.initialEpochFloor);
    }

    public static long computeWallClockEpochFloor(final LongSupplier clockMs) {
        Objects.requireNonNull(clockMs, "clockMs");
        final long nowMs = Math.max(0L, clockMs.getAsLong());
        return nowMs > (Long.MAX_VALUE / 1_000L) ? (Long.MAX_VALUE / 2L) : nowMs * 1_000L;
    }

    public long initialEpochFloor() {
        return this.initialEpochFloor;
    }

    public long expiredEpochWatermark() {
        return this.expiredEpochWatermark.get();
    }

    public String localNodeId() {
        return this.localNodeId;
    }

    public int handoffHysteresisBlocks() {
        return this.handoffHysteresisBlocks;
    }

    public void setHandoffHysteresisBlocks(final int blocks) {
        this.handoffHysteresisBlocks = Math.max(0, Math.min(128, blocks));
    }

    public void setCrowdOffloadMembershipCheck(final @Nullable CrowdOffloadMembershipCheck check) {
        this.crowdOffloadMembershipCheck = check;
    }

    /**
     * Atomically acquires or renews a lease for {@code (worldId, sectionX, sectionZ)} if the
     * section is unleased, expired, already owned by {@code ownerShardId}, or matches
     * {@code expectedEpoch}.
     */
    public @Nullable RegionLeaseRecord tryAcquireLease(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final String ownerShardId,
        final long expectedEpoch,
        final long ttlMs
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(ownerShardId, "ownerShardId");
        if (ownerShardId.isBlank()) {
            throw new IllegalArgumentException("ownerShardId must not be blank");
        }
        final long now = this.clockMs.getAsLong();
        final long expiresAt = ttlMs > 0L ? now + ttlMs : 0L;
        final SectionKey key = new SectionKey(worldId, sectionX, sectionZ);
        final AtomicBoolean granted = new AtomicBoolean(false);
        final RegionLeaseRecord result = this.leases.compute(key, (k, existing) -> {
            if (existing == null || existing.isExpiredAt(now)) {
                final long prevEpoch = existing == null ? expectedEpoch : existing.leaseEpoch();
                final long floor = existing != null
                    ? this.expiredEpochWatermark.accumulateAndGet(existing.leaseEpoch(), Math::max)
                    : this.expiredEpochWatermark.get();
                final long baseEpoch = Math.max(prevEpoch, floor);
                final long nextEpoch = Math.max(1L, baseEpoch + 1L);
                granted.set(true);
                return new RegionLeaseRecord(worldId, sectionX, sectionZ, ownerShardId, nextEpoch, expiresAt);
            }
            if (existing.ownerShardId().equals(ownerShardId) || existing.leaseEpoch() == expectedEpoch) {
                granted.set(true);
                final long nextEpoch = Math.max(existing.leaseEpoch(), this.initialEpochFloor) + 1L;
                return new RegionLeaseRecord(
                    worldId,
                    sectionX,
                    sectionZ,
                    ownerShardId,
                    nextEpoch,
                    expiresAt
                );
            }
            return existing;
        });
        return granted.get() ? result : null;
    }

    /**
     * Applies an inbound peer lease announcement iff no active lease exists, the inbound
     * {@code leaseEpoch} strictly dominates the local record, or on equal epoch the inbound
     * {@code ownerShardId} wins deterministic lexicographic tie-breaking (rejecting already-expired
     * remote records over active local leases per {@code S-004}).
     */
    public boolean applyRemoteLease(final RegionLeaseRecord record) {
        Objects.requireNonNull(record, "record");
        final long now = this.clockMs.getAsLong();
        final boolean remoteExpired = record.isExpiredAt(now);
        final SectionKey key = new SectionKey(record.worldName(), record.sectionX(), record.sectionZ());
        final AtomicBoolean applied = new AtomicBoolean(false);
        this.leases.compute(key, (k, existing) -> {
            if (existing == null || existing.isExpiredAt(now)) {
                if (existing != null) {
                    this.expiredEpochWatermark.accumulateAndGet(existing.leaseEpoch(), Math::max);
                }
                if (remoteExpired) {
                    this.expiredEpochWatermark.accumulateAndGet(record.leaseEpoch(), Math::max);
                    return null;
                }
                applied.set(true);
                return record;
            }
            if (remoteExpired) {
                return existing;
            }
            if (record.leaseEpoch() > existing.leaseEpoch()) {
                applied.set(true);
                return record;
            }
            if (record.leaseEpoch() == existing.leaseEpoch()) {
                final int ownerCmp = record.ownerShardId().compareTo(existing.ownerShardId());
                if (ownerCmp < 0) {
                    applied.set(true);
                    return record;
                }
                if (ownerCmp == 0 && record.expiresAtMillis() > existing.expiresAtMillis()) {
                    applied.set(true);
                    return record;
                }
            }
            return existing;
        });
        return applied.get();
    }

    /**
     * Releases a lease if currently held by {@code ownerShardId}.
     */
    public boolean releaseLease(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final String ownerShardId
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(ownerShardId, "ownerShardId");
        final SectionKey key = new SectionKey(worldId, sectionX, sectionZ);
        final AtomicBoolean removed = new AtomicBoolean(false);
        this.leases.computeIfPresent(key, (k, existing) -> {
            if (existing.ownerShardId().equals(ownerShardId)) {
                removed.set(true);
                return null;
            }
            return existing;
        });
        return removed.get();
    }

    public @Nullable RegionLeaseRecord getActiveLease(final String worldId, final int sectionX, final int sectionZ) {
        final RegionLeaseRecord record = this.leases.get(new SectionKey(worldId, sectionX, sectionZ));
        if (record == null) {
            return null;
        }
        if (record.isExpiredAt(this.clockMs.getAsLong())) {
            this.expiredEpochWatermark.accumulateAndGet(record.leaseEpoch(), Math::max);
            this.leases.remove(new SectionKey(worldId, sectionX, sectionZ), record);
            return null;
        }
        return record;
    }

    public @Nullable String resolveRemoteShardIdForWorld(
        final @Nullable String worldId,
        final int sectionX,
        final int sectionZ
    ) {
        final String resolvedWorld = (worldId == null || worldId.isEmpty())
            ? LcaResidencyManager.DEFAULT_WORLD_ID
            : worldId;
        final RegionLeaseRecord lease = this.getActiveLease(resolvedWorld, sectionX, sectionZ);
        if (lease == null || this.localNodeId.equals(lease.ownerShardId())) {
            return null;
        }
        return lease.ownerShardId();
    }

    @Override
    public boolean isMergeFenced(
        final @Nullable ServerLevel world,
        final int sectionX,
        final int sectionZ,
        final int neighbourX,
        final int neighbourZ
    ) {
        final String worldId = resolveWorldId(world);
        final String ownerA = effectiveOwner(worldId, sectionX, sectionZ);
        final String ownerB = effectiveOwner(worldId, neighbourX, neighbourZ);
        return !ownerA.equals(ownerB);
    }

    @Override
    public boolean isRemoteLeasedSection(
        final @Nullable ServerLevel world,
        final int sectionX,
        final int sectionZ
    ) {
        return this.resolveRemoteShardId(world, sectionX, sectionZ) != null;
    }

    @Override
    public @Nullable String resolveRemoteShardId(
        final @Nullable ServerLevel world,
        final int sectionX,
        final int sectionZ
    ) {
        return this.resolveRemoteShardIdForWorld(resolveWorldId(world), sectionX, sectionZ);
    }

    @Override
    public boolean shouldTriggerHandoff(
        final @Nullable ServerLevel world,
        final int sectionX,
        final int sectionZ,
        final double blockX,
        final double blockZ,
        final int regionShift
    ) {
        return this.shouldTriggerHandoffForWorld(
            resolveWorldId(world),
            sectionX,
            sectionZ,
            blockX,
            blockZ,
            regionShift
        );
    }

    /**
     * World-ID variant of {@link #shouldTriggerHandoff} for unit tests and non-NMS callers.
     * Holds handoff while {@code (blockX, blockZ)} remains within {@link #handoffHysteresisBlocks()}
     * blocks of any cardinal seam edge bordering a section not owned by the same remote shard.
     */
    public boolean shouldTriggerHandoffForWorld(
        final @Nullable String worldId,
        final int sectionX,
        final int sectionZ,
        final double blockX,
        final double blockZ,
        final int regionShift
    ) {
        final String targetShard = this.resolveRemoteShardIdForWorld(worldId, sectionX, sectionZ);
        if (targetShard == null) {
            return false;
        }
        final CrowdOffloadMembershipCheck offloadCheck = this.crowdOffloadMembershipCheck;
        if (offloadCheck != null
            && worldId != null
            && offloadCheck.isLocalActiveOffloadMember(worldId, sectionX, sectionZ)) {
            return false;
        }
        final int configuredHysteresis = this.handoffHysteresisBlocks;
        if (configuredHysteresis <= 0) {
            return true;
        }
        final int safeShift = Math.max(0, Math.min(8, regionShift));
        final double sectionBlocks = (double) (16 << safeShift);
        final double hysteresis = Math.min((double) configuredHysteresis, sectionBlocks * 0.5D);
        final double minX = sectionX * sectionBlocks;
        final double maxX = minX + sectionBlocks;
        final double minZ = sectionZ * sectionBlocks;
        final double maxZ = minZ + sectionBlocks;

        if (!targetShard.equals(this.resolveRemoteShardIdForWorld(worldId, sectionX - 1, sectionZ))
            && (blockX - minX) < hysteresis) {
            return false;
        }
        if (!targetShard.equals(this.resolveRemoteShardIdForWorld(worldId, sectionX + 1, sectionZ))
            && (maxX - blockX) < hysteresis) {
            return false;
        }
        if (!targetShard.equals(this.resolveRemoteShardIdForWorld(worldId, sectionX, sectionZ - 1))
            && (blockZ - minZ) < hysteresis) {
            return false;
        }
        if (!targetShard.equals(this.resolveRemoteShardIdForWorld(worldId, sectionX, sectionZ + 1))
            && (maxZ - blockZ) < hysteresis) {
            return false;
        }
        return true;
    }

    private String effectiveOwner(final String worldId, final int sectionX, final int sectionZ) {
        final RegionLeaseRecord lease = this.getActiveLease(worldId, sectionX, sectionZ);
        return lease != null ? lease.ownerShardId() : this.localNodeId;
    }

    public int activeLeaseCount() {
        final long now = this.clockMs.getAsLong();
        this.leases.values().removeIf(r -> r.isExpiredAt(now));
        return this.leases.size();
    }

    /**
     * Returns an immutable non-blocking snapshot of all unexpired leases currently owned by
     * {@link #localNodeId()} for warm-reboot drain choreography ({@code goldleaf-ADR-036} §3.2,
     * {@code S-005}).
     */
    public List<RegionLeaseRecord> listLocalLeases() {
        final long now = this.clockMs.getAsLong();
        final List<RegionLeaseRecord> owned = new ArrayList<>();
        for (final RegionLeaseRecord record : this.leases.values()) {
            if (!record.isExpiredAt(now) && this.localNodeId.equals(record.ownerShardId())) {
                owned.add(record);
            }
        }
        return List.copyOf(owned);
    }

    /**
     * Returns an immutable non-blocking snapshot of all unexpired leases across all owners for
     * {@link ShardPlacementPolicy} neighbor discovery and RAID-1 mirror sync ({@code goldleaf-ADR-036}
     * §3.4–§3.5, {@code S-005}).
     */
    public List<RegionLeaseRecord> listActiveLeases() {
        final long now = this.clockMs.getAsLong();
        final List<RegionLeaseRecord> active = new ArrayList<>();
        for (final RegionLeaseRecord record : this.leases.values()) {
            if (!record.isExpiredAt(now)) {
                active.add(record);
            }
        }
        return List.copyOf(active);
    }

    /**
     * Returns an immutable non-blocking snapshot of expired leases previously owned by
     * {@code ownerShardId} so designated RAID-1 backups can perform {@code epoch + 1} crash
     * takeover ({@code goldleaf-ADR-036} §3.6, {@code S-005}).
     */
    public List<RegionLeaseRecord> listExpiredLeasesForOwner(final String ownerShardId) {
        if (ownerShardId == null || ownerShardId.isBlank()) {
            return List.of();
        }
        final long now = this.clockMs.getAsLong();
        final List<RegionLeaseRecord> expired = new ArrayList<>();
        for (final RegionLeaseRecord record : this.leases.values()) {
            if (ownerShardId.equals(record.ownerShardId()) && record.isExpiredAt(now)) {
                expired.add(record);
            }
        }
        return List.copyOf(expired);
    }

    public void clear() {
        this.leases.clear();
    }

    public static String resolveWorldId(final @Nullable ServerLevel world) {
        if (world != null && world.dimension() != null && world.dimension().identifier() != null) {
            return world.dimension().identifier().toString();
        }
        return LcaResidencyManager.DEFAULT_WORLD_ID;
    }
}
