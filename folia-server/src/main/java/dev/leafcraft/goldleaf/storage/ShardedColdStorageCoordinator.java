package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.sharding.GoldLeafShardEngine;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTable;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Off-tick background coordinator for disaggregated sharded {@code .lca} storage
 * ({@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Implements the YouTube/Colossus-inspired write-back + LRU local NVMe cache model:
 * <ul>
 *   <li>Tracks dirty locally-owned {@code r.<rx>.<rz>.lca} files written by
 *       {@link LcaRegionStorageProvider} and uploads them atomically to
 *       {@link ColdRegionBlobStore} off-tick.</li>
 *   <li>Hydrates cold regions on local NVMe cache misses (strictly on Moonrise I/O threads).</li>
 *   <li>Evicts cold local {@code .lca} files via LRU when {@code localNvmeCacheMaxBytes > 0},
 *       enforcing three fail-closed safety guards ({@code S-004}): never evict an open file
 *       descriptor, never evict a locally leased region, and never evict a file whose latest
 *       {@code (mtime, size)} has not been confirmed durable in {@link ColdRegionBlobStore}.</li>
 * </ul>
 */
public final class ShardedColdStorageCoordinator implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(ShardedColdStorageCoordinator.class);
    private static volatile @Nullable ShardedColdStorageCoordinator active;

    public record RegionBlobKey(String worldId, String storageCategory, int regionX, int regionZ) {
        public RegionBlobKey {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(storageCategory, "storageCategory");
        }
    }

    private record TrackedLocalRegion(
        RegionBlobKey key,
        Path localPath,
        LcaRegionStorageProvider provider,
        long lastTouchedMs,
        boolean dirty,
        long uploadedMtimeMs,
        long uploadedSizeBytes
    ) {
    }

    @FunctionalInterface
    public interface PeerRegionHydrator {
        /**
         * Attempts peer-first off-tick hydration (e.g., via {@code 0x19}/{@code 0x1A} chunk-hash
         * delta sync) into {@code localPath} before falling back to {@link ColdRegionBlobStore}.
         */
        boolean tryHydrateFromPeer(
            String worldId,
            String storageCategory,
            int regionX,
            int regionZ,
            Path localPath
        ) throws IOException;
    }

    private final ColdRegionBlobStore coldStore;
    private final @Nullable GoldLeafShardLeaseTable leaseTable;
    private final @Nullable GoldLeafShardEngine shardEngine;

    public ColdRegionBlobStore coldStore() {
        return this.coldStore;
    }
    private final long localNvmeCacheMaxBytes;
    private final int syncIntervalSec;
    private final int coldUploadMaxMbps;
    private final int overlapRingRegions;
    private final boolean peerDeltaSyncEnabled;
    private final LongSupplier nanoClock;
    private final Object uploadBucketLock = new Object();
    private final double uploadBytesPerSec;
    private final double uploadBucketBurstBytes;
    private double availableUploadTokensBytes;
    private long lastUploadBucketRefillNanos;
    private volatile @Nullable PeerRegionHydrator peerRegionHydrator;
    private volatile @Nullable StorageDaemonHistoryIpcClient storageDaemonClient;
    private final ConcurrentHashMap<RegionBlobKey, TrackedLocalRegion> tracked = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final @Nullable ScheduledExecutorService scheduler;

    private final LongAdder coldHydrations = new LongAdder();
    private final LongAdder peerHydrations = new LongAdder();
    private final LongAdder daemonPromotions = new LongAdder();
    private final LongAdder daemonDemotions = new LongAdder();
    private final LongAdder coldUploads = new LongAdder();
    private final LongAdder coldUploadsThrottled = new LongAdder();
    private final LongAdder localEvictions = new LongAdder();
    private final LongAdder evictionRefusals = new LongAdder();
    private final LongAdder overlapPinEvictionsSkipped = new LongAdder();

    public ShardedColdStorageCoordinator(
        final ColdRegionBlobStore coldStore,
        final @Nullable GoldLeafShardLeaseTable leaseTable,
        final long localNvmeCacheMaxBytes,
        final int syncIntervalSec,
        final boolean startBackgroundThread
    ) {
        this(
            coldStore,
            leaseTable,
            localNvmeCacheMaxBytes,
            syncIntervalSec,
            startBackgroundThread,
            0,
            1,
            true,
            null,
            System::nanoTime
        );
    }

    public ShardedColdStorageCoordinator(
        final ColdRegionBlobStore coldStore,
        final @Nullable GoldLeafShardLeaseTable leaseTable,
        final long localNvmeCacheMaxBytes,
        final int syncIntervalSec,
        final boolean startBackgroundThread,
        final int coldUploadMaxMbps,
        final int overlapRingRegions,
        final boolean peerDeltaSyncEnabled,
        final @Nullable GoldLeafShardEngine shardEngine,
        final LongSupplier nanoClock
    ) {
        this.coldStore = Objects.requireNonNull(coldStore, "coldStore");
        this.leaseTable = leaseTable;
        this.shardEngine = shardEngine;
        this.localNvmeCacheMaxBytes = Math.max(0L, localNvmeCacheMaxBytes);
        this.syncIntervalSec = Math.max(5, syncIntervalSec);
        this.coldUploadMaxMbps = Math.max(0, coldUploadMaxMbps);
        this.overlapRingRegions = Math.max(0, overlapRingRegions);
        this.peerDeltaSyncEnabled = peerDeltaSyncEnabled;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        if (this.coldUploadMaxMbps > 0) {
            this.uploadBytesPerSec = (this.coldUploadMaxMbps * 1_000_000.0D) / 8.0D;
            this.uploadBucketBurstBytes = this.uploadBytesPerSec;
            this.availableUploadTokensBytes = this.uploadBucketBurstBytes;
            this.lastUploadBucketRefillNanos = this.nanoClock.getAsLong();
        } else {
            this.uploadBytesPerSec = 0.0D;
            this.uploadBucketBurstBytes = 0.0D;
            this.availableUploadTokensBytes = 0.0D;
            this.lastUploadBucketRefillNanos = 0L;
        }
        if (startBackgroundThread) {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                final Thread t = new Thread(r, "GoldLeaf-ColdStorage-Sync");
                t.setDaemon(true);
                return t;
            });
            this.scheduler.scheduleWithFixedDelay(
                this::runMaintenanceCycleSafe,
                this.syncIntervalSec,
                this.syncIntervalSec,
                TimeUnit.SECONDS
            );
        } else {
            this.scheduler = null;
        }
    }

    public void setPeerRegionHydrator(final @Nullable PeerRegionHydrator hydrator) {
        this.peerRegionHydrator = hydrator;
    }

    public static @Nullable ShardedColdStorageCoordinator getActive() {
        return active;
    }

    public static void setActive(final @Nullable ShardedColdStorageCoordinator coordinator) {
        active = coordinator;
    }

    /**
     * Records a local write to {@code (worldId, storageCategory, regionX, regionZ)} so the next
     * background sync uploads the updated {@code .lca} region file to the cold store.
     */
    public void markDirtyRegion(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path localPath,
        final LcaRegionStorageProvider provider
    ) {
        if (this.closed.get() || localPath == null) {
            return;
        }
        final RegionBlobKey key = new RegionBlobKey(worldId, storageCategory, regionX, regionZ);
        final long now = System.currentTimeMillis();
        this.tracked.compute(key, (k, existing) -> new TrackedLocalRegion(
            k,
            localPath,
            provider,
            now,
            true,
            existing != null ? existing.uploadedMtimeMs() : -1L,
            existing != null ? existing.uploadedSizeBytes() : -1L
        ));
    }

    /**
     * Attempts off-tick read-through hydration of {@code r.<rx>.<rz>.lca} from the cold store
     * when the local NVMe file does not yet exist ({@code S-005}).
     */
    public boolean hydrateIfMissingLocally(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path localPath,
        final LcaRegionStorageProvider provider
    ) throws IOException {
        if (this.closed.get() || localPath == null || Files.isRegularFile(localPath)) {
            return false;
        }
        final StorageDaemonHistoryIpcClient daemon = this.storageDaemonClient;
        if (daemon != null) {
            final StorageDaemonHistoryIpcClient.RegionHandoffResult promoted = daemon.promoteRegion(
                java.util.UUID.randomUUID(), worldId, storageCategory, regionX, regionZ, localPath
            );
            if (promoted.success() && Files.isRegularFile(localPath)) {
                this.daemonPromotions.increment();
                final long mtime = Files.getLastModifiedTime(localPath).toMillis();
                final long size = Files.size(localPath);
                final RegionBlobKey key = new RegionBlobKey(worldId, storageCategory, regionX, regionZ);
                this.tracked.put(key, new TrackedLocalRegion(
                    key, localPath, provider, System.currentTimeMillis(), false, mtime, size
                ));
                return true;
            }
        }
        final PeerRegionHydrator peerHydrator = this.peerDeltaSyncEnabled ? this.peerRegionHydrator : null;
        if (peerHydrator != null && peerHydrator.tryHydrateFromPeer(worldId, storageCategory, regionX, regionZ, localPath)) {
            this.peerHydrations.increment();
            if (Files.isRegularFile(localPath)) {
                final long mtime = Files.getLastModifiedTime(localPath).toMillis();
                final long size = Files.size(localPath);
                final RegionBlobKey key = new RegionBlobKey(worldId, storageCategory, regionX, regionZ);
                this.tracked.put(key, new TrackedLocalRegion(
                    key,
                    localPath,
                    provider,
                    System.currentTimeMillis(),
                    false,
                    mtime,
                    size
                ));
            }
            return true;
        }
        final boolean hydrated = this.coldStore.fetchRegionIfPresent(
            worldId,
            storageCategory,
            regionX,
            regionZ,
            localPath
        );
        if (hydrated) {
            this.coldHydrations.increment();
            final long mtime = Files.getLastModifiedTime(localPath).toMillis();
            final long size = Files.size(localPath);
            final RegionBlobKey key = new RegionBlobKey(worldId, storageCategory, regionX, regionZ);
            this.tracked.put(key, new TrackedLocalRegion(
                key,
                localPath,
                provider,
                System.currentTimeMillis(),
                false,
                mtime,
                size
            ));
        }
        return hydrated;
    }

    /**
     * Uploads all dirty tracked regions to {@link ColdRegionBlobStore} atomically.
     *
     * @return number of region files successfully uploaded
     */
    public int flushDirtyRegions() {
        int uploaded = 0;
        for (final var entry : this.tracked.entrySet()) {
            final RegionBlobKey key = entry.getKey();
            final TrackedLocalRegion info = entry.getValue();
            if (!info.dirty()) {
                continue;
            }
            if (!Files.isRegularFile(info.localPath())) {
                this.tracked.remove(key, info);
                continue;
            }
            try {
                final long mtimeBefore = Files.getLastModifiedTime(info.localPath()).toMillis();
                final long sizeBefore = Files.size(info.localPath());
                if (!tryConsumeUploadTokens(sizeBefore)) {
                    this.coldUploadsThrottled.increment();
                    continue;
                }
                this.coldStore.uploadRegionAtomic(
                    key.worldId(),
                    key.storageCategory(),
                    key.regionX(),
                    key.regionZ(),
                    info.localPath()
                );
                this.coldUploads.increment();
                uploaded++;
                this.tracked.computeIfPresent(key, (k, cur) -> {
                    if (cur.lastTouchedMs() > info.lastTouchedMs()) {
                        return new TrackedLocalRegion(
                            k, cur.localPath(), cur.provider(), cur.lastTouchedMs(), true, mtimeBefore, sizeBefore
                        );
                    }
                    return new TrackedLocalRegion(
                        k, cur.localPath(), cur.provider(), cur.lastTouchedMs(), false, mtimeBefore, sizeBefore
                    );
                });
            } catch (final IOException ex) {
                LOGGER.warn(
                    "[GoldLeaf-ColdStore S-004] Failed to upload dirty region {} ({},{}) to cold store",
                    key.worldId(),
                    key.regionX(),
                    key.regionZ(),
                    ex
                );
            }
        }
        return uploaded;
    }

    /**
     * Runs fail-closed LRU eviction of local {@code .lca} files when total tracked local size
     * exceeds {@link #localNvmeCacheMaxBytes}.
     *
     * @return number of local {@code .lca} files evicted
     */
    public int evictColdLocalRegionsIfNeeded() {
        if (this.localNvmeCacheMaxBytes <= 0L) {
            return 0;
        }
        final List<TrackedLocalRegion> snapshot = new ArrayList<>(this.tracked.values());
        long totalBytes = 0L;
        for (final TrackedLocalRegion region : snapshot) {
            try {
                if (Files.isRegularFile(region.localPath())) {
                    totalBytes += Files.size(region.localPath());
                }
            } catch (final IOException ignored) {
            }
        }
        if (totalBytes <= this.localNvmeCacheMaxBytes) {
            return 0;
        }
        snapshot.sort(Comparator.comparingLong(TrackedLocalRegion::lastTouchedMs));
        int evicted = 0;
        for (final TrackedLocalRegion candidate : snapshot) {
            if (totalBytes <= this.localNvmeCacheMaxBytes) {
                break;
            }
            if (!isEligibleForFailClosedEviction(candidate)) {
                this.evictionRefusals.increment();
                continue;
            }
            try {
                final long size = Files.size(candidate.localPath());
                if (Files.deleteIfExists(candidate.localPath())) {
                    this.tracked.remove(candidate.key(), candidate);
                    totalBytes -= size;
                    this.localEvictions.increment();
                    evicted++;
                }
            } catch (final IOException ex) {
                LOGGER.warn(
                    "[GoldLeaf-ColdStore S-004] Failed to evict cold local region {}",
                    candidate.localPath(),
                    ex
                );
            }
        }
        return evicted;
    }

    private boolean isEligibleForFailClosedEviction(final TrackedLocalRegion candidate) {
        if (candidate.dirty() || candidate.uploadedSizeBytes() < 0L) {
            return false;
        }
        if (!Files.isRegularFile(candidate.localPath())) {
            return false;
        }
        // Guard 1: never evict a region while its storage provider still holds open region FDs
        if (!candidate.provider().isClosed() && candidate.provider().delegate().openRegionCount() > 0) {
            return false;
        }
        // Guard 2: never evict a region that currently holds an active local lease
        if (hasActiveLocalLeaseForRegion(candidate.key().worldId(), candidate.key().regionX(), candidate.key().regionZ())) {
            return false;
        }
        // Guard 3 (Overlap Pinning): never evict a region in the configured overlap ring or actively subscribed
        if (isPinnedOverlapRegion(candidate.key().worldId(), candidate.key().regionX(), candidate.key().regionZ())) {
            this.overlapPinEvictionsSkipped.increment();
            return false;
        }
        // Guard 4 (S-004): verify local file has not changed since last verified cold upload AND exists in cold store
        try {
            final long currentMtime = Files.getLastModifiedTime(candidate.localPath()).toMillis();
            final long currentSize = Files.size(candidate.localPath());
            if (currentMtime != candidate.uploadedMtimeMs() || currentSize != candidate.uploadedSizeBytes()) {
                return false;
            }
            return this.coldStore.hasRegion(
                candidate.key().worldId(),
                candidate.key().storageCategory(),
                candidate.key().regionX(),
                candidate.key().regionZ()
            );
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-ColdStore S-004] Skipping eviction after durability check error", ex);
            return false;
        }
    }

    private boolean tryConsumeUploadTokens(final long bytes) {
        if (this.coldUploadMaxMbps <= 0 || bytes <= 0L) {
            return true;
        }
        synchronized (this.uploadBucketLock) {
            final long now = this.nanoClock.getAsLong();
            final long elapsedNanos = Math.max(0L, now - this.lastUploadBucketRefillNanos);
            if (elapsedNanos > 0L) {
                final double refill = (elapsedNanos / 1_000_000_000.0D) * this.uploadBytesPerSec;
                this.availableUploadTokensBytes = Math.min(this.uploadBucketBurstBytes, this.availableUploadTokensBytes + refill);
                this.lastUploadBucketRefillNanos = now;
            }
            if (this.availableUploadTokensBytes <= 0.0D) {
                return false;
            }
            this.availableUploadTokensBytes -= bytes;
            return true;
        }
    }

    /**
     * Returns {@code true} iff {@code (worldId, regionX, regionZ)} is pinned against local NVMe LRU
     * eviction per {@code goldleaf-ADR-036} §3.4.1 (neighbor-scoped pinning):
     * <ol>
     *   <li>Active {@code 0x18} subscription via {@link GoldLeafShardEngine#isSubscribedToRegion};</li>
     *   <li>Remotely leased AND within {@code overlapRingRegions} (Chebyshev distance) of at least
     *       one locally leased region for {@code localNodeId};</li>
     *   <li>Active {@code 0x1E} crowd-offload member via
     *       {@link GoldLeafShardEngine#isActiveOffloadMemberForRegion}; or</li>
     *   <li>Designated RAID-1 backup mirror via
     *       {@link GoldLeafShardEngine#isDesignatedBackupForRegion}.</li>
     * </ol>
     */
    public boolean isPinnedOverlapRegion(final String worldId, final int regionX, final int regionZ) {
        if (this.shardEngine != null) {
            if (this.shardEngine.isSubscribedToRegion(worldId, regionX, regionZ)) {
                return true;
            }
            if (this.shardEngine.isActiveOffloadMemberForRegion(worldId, regionX, regionZ)) {
                return true;
            }
            if (this.leaseTable != null
                && this.shardEngine.isDesignatedBackupForRegion(
                    worldId, regionX, regionZ, this.leaseTable.localNodeId())) {
                return true;
            }
        }
        if (this.overlapRingRegions <= 0 || this.leaseTable == null) {
            return false;
        }
        if (!hasActiveRemoteLeaseForRegion(worldId, regionX, regionZ)) {
            return false;
        }
        for (int dx = -this.overlapRingRegions; dx <= this.overlapRingRegions; dx++) {
            for (int dz = -this.overlapRingRegions; dz <= this.overlapRingRegions; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                if (hasActiveLocalLeaseForRegion(worldId, regionX + dx, regionZ + dz)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasActiveRemoteLeaseForRegion(final String worldId, final int regionX, final int regionZ) {
        if (this.leaseTable == null) {
            return false;
        }
        final int rawShift = TickRegions.getRegionChunkShift();
        final int sectionShift = rawShift >= 31 ? 4 : rawShift;
        final int minChunkX = regionX << 5;
        final int minChunkZ = regionZ << 5;
        final int maxChunkX = minChunkX + 31;
        final int maxChunkZ = minChunkZ + 31;
        final int minSecX = minChunkX >> sectionShift;
        final int maxSecX = maxChunkX >> sectionShift;
        final int minSecZ = minChunkZ >> sectionShift;
        final int maxSecZ = maxChunkZ >> sectionShift;
        for (int sx = minSecX; sx <= maxSecX; sx++) {
            for (int sz = minSecZ; sz <= maxSecZ; sz++) {
                if (this.leaseTable.resolveRemoteShardIdForWorld(worldId, sx, sz) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasActiveLocalLeaseForRegion(final String worldId, final int regionX, final int regionZ) {
        if (this.leaseTable == null) {
            return false;
        }
        final int rawShift = TickRegions.getRegionChunkShift();
        final int sectionShift = rawShift >= 31 ? 4 : rawShift;
        final int minChunkX = regionX << 5;
        final int minChunkZ = regionZ << 5;
        final int maxChunkX = minChunkX + 31;
        final int maxChunkZ = minChunkZ + 31;
        final int minSecX = minChunkX >> sectionShift;
        final int maxSecX = maxChunkX >> sectionShift;
        final int minSecZ = minChunkZ >> sectionShift;
        final int maxSecZ = maxChunkZ >> sectionShift;
        final String localNodeId = this.leaseTable.localNodeId();
        for (int sx = minSecX; sx <= maxSecX; sx++) {
            for (int sz = minSecZ; sz <= maxSecZ; sz++) {
                final RegionShardFence.RegionLeaseRecord lease = this.leaseTable.getActiveLease(worldId, sx, sz);
                if (lease != null && localNodeId.equals(lease.ownerShardId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void runMaintenanceCycleSafe() {
        if (this.closed.get()) {
            return;
        }
        try {
            flushDirtyRegions();
            evictColdLocalRegionsIfNeeded();
        } catch (final Throwable t) {
            LOGGER.warn("[GoldLeaf-ColdStore S-004] Background cold-storage maintenance cycle error", t);
        }
    }

    /**
     * Schedules a non-blocking off-tick flush of dirty regions on the background daemon thread
     * (safe to invoke from Folia region tick threads per {@code S-005}).
     */
    public void requestAsyncFlush() {
        if (this.closed.get() || this.scheduler == null) {
            return;
        }
        try {
            this.scheduler.execute(this::runMaintenanceCycleSafe);
        } catch (final java.util.concurrent.RejectedExecutionException ignored) {
            // Shutdown in progress; close() performs a final synchronous flush off-tick.
        }
    }

    /**
     * Attaches the local {@code :GoldLeaf:storage-daemon} loopback IPC client for lock-fenced
     * wake promotion and hibernate demotion ({@code goldleaf-ADR-043} {@code STORAGE-03}).
     */
    public void setStorageDaemonClient(final @Nullable StorageDaemonHistoryIpcClient daemonClient) {
        this.storageDaemonClient = daemonClient;
    }

    /**
     * Hands off a quiescent local {@code .lca} region file to the local {@code :GoldLeaf:storage-daemon}
     * under {@code .goldleaf-storage.lock} during quiesce/hibernate ({@code goldleaf-ADR-043} §4.1,
     * {@code STORAGE-03}, {@code S-005}).
     */
    public boolean demoteRegionToDaemon(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path quiescentLocalPath
    ) throws IOException {
        final StorageDaemonHistoryIpcClient daemon = this.storageDaemonClient;
        if (this.closed.get() || daemon == null || quiescentLocalPath == null || !Files.isRegularFile(quiescentLocalPath)) {
            return false;
        }
        final StorageDaemonHistoryIpcClient.RegionHandoffResult result = daemon.demoteRegion(
            java.util.UUID.randomUUID(), worldId, storageCategory, regionX, regionZ, quiescentLocalPath
        );
        if (result.success()) {
            this.daemonDemotions.increment();
            final RegionBlobKey key = new RegionBlobKey(worldId, storageCategory, regionX, regionZ);
            this.tracked.remove(key);
        }
        return result.success();
    }

    public long daemonPromotions() {
        return this.daemonPromotions.sum();
    }

    public long daemonDemotions() {
        return this.daemonDemotions.sum();
    }

    public long coldHydrations() {
        return this.coldHydrations.sum();
    }

    public long peerHydrations() {
        return this.peerHydrations.sum();
    }

    public long coldUploads() {
        return this.coldUploads.sum();
    }

    public long coldUploadsThrottled() {
        return this.coldUploadsThrottled.sum();
    }

    public long localEvictions() {
        return this.localEvictions.sum();
    }

    public long evictionRefusals() {
        return this.evictionRefusals.sum();
    }

    public long overlapPinEvictionsSkipped() {
        return this.overlapPinEvictionsSkipped.sum();
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        if (this.scheduler != null) {
            this.scheduler.shutdownNow();
            try {
                this.scheduler.awaitTermination(2L, TimeUnit.SECONDS);
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        flushDirtyRegions();
        try {
            this.coldStore.close();
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-ColdStore S-002] Error closing ColdRegionBlobStore", ex);
        }
        if (active == this) {
            active = null;
        }
    }
}
