package dev.leafcraft.goldleaf.sharding;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient;
import dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.ShardedColdStorageCoordinator;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.DirtyVoxelHaloSink;
import io.papermc.paper.threadedregions.spi.RegionMigrationHook;
import io.papermc.paper.threadedregions.spi.RegionShardArbitrator;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Native Layer 2 GoldLeaf multi-node Folia sharding engine ({@code goldleaf-ADR-001} Stage 4,
 * {@code goldleaf-ADR-002} §2, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Implements {@link RegionMigrationHook}, {@link DirtyVoxelHaloSink},
 * {@link RegionShardArbitrator}, and {@link LshdRemoteShardRpcClient.RemoteShardLocator} directly
 * inside GoldLeaf so a cluster of GoldLeaf servers can fence Folia regions, stream halo voxel
 * deltas, forward cross-seam scheduled ticks, arbitrate combat/containers, trigger player
 * handoffs, and serve multi-world Tier 4 chunk probes without requiring an external sharding
 * plugin.</p>
 */
public final class GoldLeafShardEngine implements
    RegionMigrationHook,
    DirtyVoxelHaloSink,
    RegionShardArbitrator,
    LshdRemoteShardRpcClient.RemoteShardLocator,
    AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafShardEngine.class);
    private static final long PENDING_HANDOFF_TTL_MS = 30_000L;
    private static final long DISCONNECT_SAVE_SUPPRESSION_TTL_MS = 15_000L;
    public static final long DEFAULT_REGION_SUBSCRIPTION_TTL_MS = 60_000L;

    public record RegionCoordKey(String worldId, int regionX, int regionZ) {
    }

    @FunctionalInterface
    public interface BlockActionAuthoritativeExecutor {
        /**
         * Executes an inbound {@code 0x17} block action authoritatively on the lease owner and
         * returns the authoritative runtime block state ID at {@code (x, y, z)} (the mutated state
         * on accept, or the preserved original state on reject/rollback), or {@code -1} to skip
         * emitting a reconcile delta.
         */
        int executeAuthoritative(GoldLeafShardPeerTransport.BlockActionIntent intent);
    }

    @FunctionalInterface
    public interface LcaRegionChunkSource {
        /**
         * Returns a map of {@code chunkIndex (0..1023) -> serialized chunk bytes} for the
         * requested 32x32 {@code .lca} region, executed strictly off-tick ({@code S-005}).
         */
        Map<Integer, byte[]> readRegionChunkPayloads(
            String worldId,
            String storageCategory,
            int regionX,
            int regionZ
        ) throws IOException;
    }

    private record StoredPendingHandoff(RegionMigrationHook.PendingPlayerHandoff target, long expiresAtMs) {
    }

    private record StoredPendingPlayerState(byte[] compressedNbt, long expiresAtMs) {
        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final StoredPendingPlayerState that)) {
                return false;
            }
            return this.expiresAtMs == that.expiresAtMs
                && Arrays.equals(this.compressedNbt, that.compressedNbt);
        }

        @Override
        public int hashCode() {
            return 31 * Long.hashCode(this.expiresAtMs) + Arrays.hashCode(this.compressedNbt);
        }

        @Override
        public String toString() {
            return "StoredPendingPlayerState[compressedNbt=" + Arrays.toString(this.compressedNbt)
                + ", expiresAtMs=" + this.expiresAtMs + "]";
        }
    }

    private static final class FragmentAssembly {
        final byte[][] parts;
        final long expiresAtMs;
        int receivedCount;

        FragmentAssembly(final int totalFragments, final long expiresAtMs) {
            this.parts = new byte[totalFragments][];
            this.expiresAtMs = expiresAtMs;
        }

        synchronized byte @Nullable [] accept(final int index, final byte[] bytes) {
            if (index < 0 || index >= this.parts.length) {
                return null;
            }
            if (this.parts[index] == null) {
                this.parts[index] = bytes;
                this.receivedCount++;
            }
            if (this.receivedCount < this.parts.length) {
                return null;
            }
            int totalLen = 0;
            for (final byte[] p : this.parts) {
                totalLen += p.length;
            }
            final byte[] merged = new byte[totalLen];
            int pos = 0;
            for (final byte[] p : this.parts) {
                System.arraycopy(p, 0, merged, pos, p.length);
                pos += p.length;
            }
            return merged;
        }
    }

    private record OutboundPlayerStateTransfer(
        String targetShardId,
        java.util.List<byte[]> encodedFragments,
        long expiresAtMs
    ) {
    }

    private final GoldLeafConfig.Sharding config;
    private final GoldLeafShardLeaseTable leaseTable;
    private final GoldLeafShardPeerTransport transport;
    private final LcaResidencyManager residencyManager;
    private final LongSupplier clockMs;
    private final ConcurrentHashMap<UUID, Long> inFlightHandoffUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> disconnectSaveSuppressUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, StoredPendingHandoff> pendingInboundHandoffs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, StoredPendingPlayerState> pendingInboundPlayerStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, FragmentAssembly> inboundFragmentAssemblies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, OutboundPlayerStateTransfer> unackedOutboundTransfers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RegionCoordKey, ConcurrentHashMap<String, Long>> regionSubscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RegionCoordKey, String> activeOutboundSubscriptions = new ConcurrentHashMap<>();
    private final AtomicLong transferIdSeq = new AtomicLong(1L);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile @Nullable LshdRemoteShardRpcClient attachedRpcClient;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.HaloVoxelBatch> haloBatchListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.SeamScheduledTick> seamTickListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.CombatArbitration> combatListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.PlayerHandoff> handoffListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.BlockActionIntent> blockActionListener;
    private volatile @Nullable BlockActionAuthoritativeExecutor blockActionExecutor;
    private volatile @Nullable BiConsumer<String, GoldLeafShardPeerTransport.BlockActionIntent> asyncBlockActionExecutor;
    private volatile @Nullable LcaRegionChunkSource lcaRegionChunkSource;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.LcaChunkDelta> lcaChunkDeltaListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.SharedStateSync> sharedStateListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.PlayerKinematicBatch> playerKinematicsListener;
    private volatile @Nullable Executor offTickExecutor;

    private final AtomicLong inboundFramesProcessed = new AtomicLong();
    private final AtomicLong malformedFramesRejected = new AtomicLong();
    private final AtomicLong haloBatchesFlushed = new AtomicLong();
    private final AtomicLong seamTicksForwarded = new AtomicLong();
    private final AtomicLong playerHandoffsEmitted = new AtomicLong();
    private final AtomicLong tier4ProbesServed = new AtomicLong();
    private final LongAdder playerStateSnapshotsEmitted = new LongAdder();
    private final LongAdder playerStateSnapshotsReceived = new LongAdder();
    private final LongAdder playerStateAcksReceived = new LongAdder();
    private final LongAdder oversizedPlayerStateSnapshotsSkipped = new LongAdder();
    private final LongAdder regionSubscriptionsReceived = new LongAdder();
    private final LongAdder haloBatchesDroppedNoSubscribers = new LongAdder();
    private final LongAdder blockActionIntentsForwarded = new LongAdder();
    private final LongAdder blockActionIntentsExecuted = new LongAdder();
    private final LongAdder lcaChunksSkippedIdentical = new LongAdder();
    private final LongAdder lcaChunkDeltasSent = new LongAdder();
    private final LongAdder lcaChunkDeltasReceived = new LongAdder();

    public GoldLeafShardEngine(
        final GoldLeafConfig.Sharding config,
        final GoldLeafShardLeaseTable leaseTable,
        final GoldLeafShardPeerTransport transport,
        final LcaResidencyManager residencyManager,
        final LongSupplier clockMs
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.leaseTable = Objects.requireNonNull(leaseTable, "leaseTable");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.residencyManager = Objects.requireNonNull(residencyManager, "residencyManager");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.leaseTable.setHandoffHysteresisBlocks(this.config.handoffHysteresisBlocks);
        this.transport.setInboundHandler(this::onInboundFrame);
    }

    public String localNodeId() {
        return this.leaseTable.localNodeId();
    }

    public GoldLeafShardLeaseTable leaseTable() {
        return this.leaseTable;
    }

    public GoldLeafShardPeerTransport transport() {
        return this.transport;
    }

    public void attachRpcClient(final @Nullable LshdRemoteShardRpcClient rpcClient) {
        this.attachedRpcClient = rpcClient;
    }

    public void setHaloBatchListener(final @Nullable Consumer<GoldLeafShardPeerTransport.HaloVoxelBatch> listener) {
        this.haloBatchListener = listener;
    }

    public void setSeamTickListener(final @Nullable Consumer<GoldLeafShardPeerTransport.SeamScheduledTick> listener) {
        this.seamTickListener = listener;
    }

    public void setCombatListener(final @Nullable Consumer<GoldLeafShardPeerTransport.CombatArbitration> listener) {
        this.combatListener = listener;
    }

    public void setHandoffListener(final @Nullable Consumer<GoldLeafShardPeerTransport.PlayerHandoff> listener) {
        this.handoffListener = listener;
    }

    public void setBlockActionListener(final @Nullable Consumer<GoldLeafShardPeerTransport.BlockActionIntent> listener) {
        this.blockActionListener = listener;
    }

    public void setBlockActionExecutor(final @Nullable BlockActionAuthoritativeExecutor executor) {
        this.blockActionExecutor = executor;
    }

    /**
     * Registers an asynchronous {@code 0x17} executor invoked with {@code (fromShardId, intent)}
     * so production wiring can schedule authoritative execution onto the owning Folia region
     * thread without blocking the UDP receive loop ({@code S-005}) and then call
     * {@link #emitAuthoritativeBlockReconcile}.
     */
    public void setAsyncBlockActionExecutor(
        final @Nullable BiConsumer<String, GoldLeafShardPeerTransport.BlockActionIntent> executor
    ) {
        this.asyncBlockActionExecutor = executor;
    }

    public void setLcaRegionChunkSource(final @Nullable LcaRegionChunkSource source) {
        this.lcaRegionChunkSource = source;
    }

    public void setLcaChunkDeltaListener(final @Nullable Consumer<GoldLeafShardPeerTransport.LcaChunkDelta> listener) {
        this.lcaChunkDeltaListener = listener;
    }

    public void setSharedStateListener(final @Nullable Consumer<GoldLeafShardPeerTransport.SharedStateSync> listener) {
        this.sharedStateListener = listener;
    }

    /**
     * Broadcasts a replicated {@code 0x1B} shared-server state entry to all configured peer shards.
     *
     * @return number of peer shards the frame was sent to
     */
    public int broadcastSharedStateSync(
        final String namespace,
        final String key,
        final int formatOrdinal,
        final long version,
        final long timestampMs,
        final byte[] payload
    ) {
        if (this.closed.get() || namespace == null || namespace.isBlank()
            || key == null || key.isBlank() || payload == null) {
            return 0;
        }
        try {
            final int crc = GoldLeafShardPeerTransport.computeCrc32c(payload);
            final var sync = new GoldLeafShardPeerTransport.SharedStateSync(
                namespace,
                key,
                formatOrdinal,
                version,
                timestampMs,
                this.leaseTable.localNodeId(),
                crc,
                payload
            );
            final byte[] frame = GoldLeafShardPeerTransport.encodeSharedStateSync(sync);
            return this.transport.broadcastFrame(frame);
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed to encode 0x1B shared state sync for {}:{}: {}",
                namespace,
                key,
                ex.getMessage()
            );
            return 0;
        }
    }

    /**
     * Registers a listener for inbound {@code 0x1C} cross-shard player kinematic batches.
     */
    public void setPlayerKinematicsListener(
        final @Nullable Consumer<GoldLeafShardPeerTransport.PlayerKinematicBatch> listener
    ) {
        this.playerKinematicsListener = listener;
    }

    /**
     * Broadcasts a batched {@code 0x1C} player kinematic frame to all configured peer shards.
     */
    public int broadcastPlayerKinematics(
        final String worldId,
        final java.util.List<GoldLeafShardPeerTransport.PlayerKinematicEntry> entries
    ) {
        if (this.closed.get() || worldId == null || worldId.isBlank() || entries == null || entries.isEmpty()) {
            return 0;
        }
        try {
            final byte[] frame = GoldLeafShardPeerTransport.encodePlayerKinematicBatch(
                new GoldLeafShardPeerTransport.PlayerKinematicBatch(
                    this.leaseTable.localNodeId(),
                    worldId,
                    entries
                )
            );
            return this.transport.broadcastFrame(frame);
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed to encode 0x1C player kinematics batch for {}: {}",
                worldId,
                ex.getMessage()
            );
            return 0;
        }
    }

    /**
     * Registers an off-tick executor used to run {@code 0x19} {@code .lca} region disk reads off
     * the UDP I/O receive thread ({@code S-005}).
     */
    public void setOffTickExecutor(final @Nullable Executor executor) {
        this.offTickExecutor = executor;
    }

    /**
     * Sends a compact {@code 0x19} region chunk-hash manifest to {@code ownerShardId} so the owner
     * only transfers changed chunks via {@code 0x1A} (and {@code 0 B} for identical chunks).
     */
    public boolean requestRegionManifestDeltaSync(
        final String ownerShardId,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Map<Integer, Long> localChunkHashes
    ) throws IOException {
        if (this.closed.get() || ownerShardId == null || ownerShardId.isBlank()
            || this.leaseTable.localNodeId().equals(ownerShardId)) {
            return false;
        }
        final int size = localChunkHashes != null ? localChunkHashes.size() : 0;
        final int[] indices = new int[size];
        final long[] hashes = new long[size];
        if (localChunkHashes != null) {
            int i = 0;
            for (final var entry : localChunkHashes.entrySet()) {
                indices[i] = entry.getKey();
                hashes[i] = entry.getValue();
                i++;
            }
        }
        final byte[] frame = GoldLeafShardPeerTransport.encodeLcaManifestSync(
            new GoldLeafShardPeerTransport.LcaManifestSync(
                worldId,
                storageCategory,
                regionX,
                regionZ,
                this.leaseTable.localNodeId(),
                indices,
                hashes
            )
        );
        return this.transport.sendFrame(ownerShardId, frame);
    }

    /**
     * Acquires a local section lease and broadcasts the epoch-fenced {@code 0x13} lease sync frame
     * to all configured peers.
     */
    public RegionShardFence.@Nullable RegionLeaseRecord claimLocalSectionLease(
        final String worldId,
        final int sectionX,
        final int sectionZ
    ) {
        final RegionShardFence.RegionLeaseRecord lease = this.leaseTable.tryAcquireLease(
            worldId,
            sectionX,
            sectionZ,
            this.leaseTable.localNodeId(),
            0L,
            this.config.leaseTtlMs
        );
        if (lease != null) {
            this.transport.broadcastFrame(GoldLeafShardPeerTransport.encodeLeaseSync(lease));
        }
        return lease;
    }

    public boolean isPlayerInHandoff(final UUID playerId) {
        final Long until = this.inFlightHandoffUntilMs.get(playerId);
        if (until == null) {
            return false;
        }
        if (this.clockMs.getAsLong() >= until) {
            this.inFlightHandoffUntilMs.remove(playerId, until);
            return false;
        }
        return true;
    }

    public void clearPlayerHandoffLock(final UUID playerId) {
        this.inFlightHandoffUntilMs.remove(playerId);
    }

    public void sendPeerFrame(final String targetShardId, final byte[] frameBytes) {
        this.transport.sendFrame(targetShardId, frameBytes);
    }

    /**
     * Subscribes this shard to packed {@code 0x10} region updates from {@code ownerShardId} for
     * the specified 32x32 {@code .lca} region ({@code goldleaf-ADR-034}).
     */
    public boolean subscribeToRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final String ownerShardId,
        final long ttlMs
    ) {
        if (this.closed.get() || worldId == null || worldId.isBlank()
            || ownerShardId == null || ownerShardId.isBlank()
            || this.leaseTable.localNodeId().equals(ownerShardId)) {
            return false;
        }
        final long effectiveTtl = ttlMs > 0L ? ttlMs : DEFAULT_REGION_SUBSCRIPTION_TTL_MS;
        final RegionCoordKey key = new RegionCoordKey(worldId, regionX, regionZ);
        this.activeOutboundSubscriptions.put(key, ownerShardId);
        final byte[] frame = GoldLeafShardPeerTransport.encodeRegionSubscription(
            new GoldLeafShardPeerTransport.RegionSubscription(
                worldId,
                regionX,
                regionZ,
                this.leaseTable.localNodeId(),
                true,
                effectiveTtl
            )
        );
        return this.transport.sendFrame(ownerShardId, frame);
    }

    /**
     * Unsubscribes this shard from packed {@code 0x10} updates for the specified 32x32 region.
     */
    public boolean unsubscribeFromRegion(final String worldId, final int regionX, final int regionZ) {
        if (worldId == null || worldId.isBlank()) {
            return false;
        }
        final RegionCoordKey key = new RegionCoordKey(worldId, regionX, regionZ);
        final String ownerShardId = this.activeOutboundSubscriptions.remove(key);
        if (ownerShardId == null || this.closed.get()) {
            return false;
        }
        return sendUnsubscribeFrame(worldId, regionX, regionZ, ownerShardId);
    }

    /**
     * Unsubscribes this shard from packed {@code 0x10} updates on a specific owner shard.
     */
    public boolean unsubscribeFromRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final String ownerShardId
    ) {
        if (worldId == null || worldId.isBlank() || ownerShardId == null || ownerShardId.isBlank()) {
            return false;
        }
        this.activeOutboundSubscriptions.remove(new RegionCoordKey(worldId, regionX, regionZ), ownerShardId);
        if (this.closed.get()) {
            return false;
        }
        return sendUnsubscribeFrame(worldId, regionX, regionZ, ownerShardId);
    }

    private boolean sendUnsubscribeFrame(
        final String worldId,
        final int regionX,
        final int regionZ,
        final String ownerShardId
    ) {
        final byte[] frame = GoldLeafShardPeerTransport.encodeRegionSubscription(
            new GoldLeafShardPeerTransport.RegionSubscription(
                worldId,
                regionX,
                regionZ,
                this.leaseTable.localNodeId(),
                false,
                0L
            )
        );
        return this.transport.sendFrame(ownerShardId, frame);
    }

    /**
     * Returns the set of currently active (non-expired) subscriber shard IDs for the specified
     * 32x32 region, pruning expired entries lazily ({@code S-002}).
     */
    public Set<String> activeSubscribersForRegion(final String worldId, final int regionX, final int regionZ) {
        if (worldId == null || worldId.isBlank()) {
            return Set.of();
        }
        final RegionCoordKey key = new RegionCoordKey(worldId, regionX, regionZ);
        final ConcurrentHashMap<String, Long> subscribers = this.regionSubscribers.get(key);
        if (subscribers == null || subscribers.isEmpty()) {
            return Set.of();
        }
        final long now = this.clockMs.getAsLong();
        final Set<String> active = new HashSet<>();
        for (final var entry : subscribers.entrySet()) {
            if (now >= entry.getValue()) {
                subscribers.remove(entry.getKey(), entry.getValue());
            } else {
                active.add(entry.getKey());
            }
        }
        if (subscribers.isEmpty()) {
            this.regionSubscribers.remove(key, subscribers);
        }
        return active.isEmpty() ? Set.of() : Collections.unmodifiableSet(active);
    }

    public boolean isSubscribedToRegion(final String worldId, final int regionX, final int regionZ) {
        if (worldId == null || worldId.isBlank()) {
            return false;
        }
        return this.activeOutboundSubscriptions.containsKey(new RegionCoordKey(worldId, regionX, regionZ));
    }

    public Set<RegionCoordKey> activeOutboundSubscriptionKeys() {
        return Collections.unmodifiableSet(new HashSet<>(this.activeOutboundSubscriptions.keySet()));
    }

    /**
     * Refreshes TTL heartbeats for all active outbound {@code 0x18} region subscriptions so
     * owners continue streaming packed {@code 0x10} updates while overlap regions remain loaded.
     *
     * @return number of subscription heartbeats sent
     */
    public int renewActiveRegionSubscriptions() {
        if (this.closed.get() || this.activeOutboundSubscriptions.isEmpty()) {
            return 0;
        }
        int renewed = 0;
        for (final var entry : this.activeOutboundSubscriptions.entrySet()) {
            final RegionCoordKey key = entry.getKey();
            final String ownerShardId = entry.getValue();
            if (ownerShardId == null || ownerShardId.isBlank()
                || this.leaseTable.localNodeId().equals(ownerShardId)) {
                continue;
            }
            final byte[] frame = GoldLeafShardPeerTransport.encodeRegionSubscription(
                new GoldLeafShardPeerTransport.RegionSubscription(
                    key.worldId(),
                    key.regionX(),
                    key.regionZ(),
                    this.leaseTable.localNodeId(),
                    true,
                    DEFAULT_REGION_SUBSCRIPTION_TTL_MS
                )
            );
            if (this.transport.sendFrame(ownerShardId, frame)) {
                renewed++;
            }
        }
        return renewed;
    }

    public int pruneExpiredRegionSubscriptions() {
        final long now = this.clockMs.getAsLong();
        int pruned = 0;
        for (final var regionEntry : this.regionSubscribers.entrySet()) {
            final ConcurrentHashMap<String, Long> subscribers = regionEntry.getValue();
            for (final var subEntry : subscribers.entrySet()) {
                if (now >= subEntry.getValue() && subscribers.remove(subEntry.getKey(), subEntry.getValue())) {
                    pruned++;
                }
            }
            if (subscribers.isEmpty()) {
                this.regionSubscribers.remove(regionEntry.getKey(), subscribers);
            }
        }
        return pruned;
    }

    // =========================================================================
    // Layer 1 SPI: DirtyVoxelHaloSink
    // =========================================================================

    @Override
    public void recordDirtyVoxel(
        final @Nullable ServerLevel world,
        final int chunkX,
        final int chunkZ,
        final int sectionY,
        final int packedCell
    ) {
        // Batched per-tick in RegionizedWorldData and flushed via flushRegionHalo (zero per-voxel I/O).
    }

    @Override
    public void flushRegionHalo(
        final @Nullable ServerLevel world,
        final long regionId,
        final long[] chunkKeys,
        final int[] sectionYs,
        final int[] packedCells,
        final int count
    ) {
        if (this.closed.get() || count <= 0) {
            return;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final int effectiveCount = Math.min(count, chunkKeys.length);
        final Set<String> targetSubscribers = new HashSet<>();
        final Set<Long> checkedRegions = new HashSet<>();
        for (int i = 0; i < effectiveCount; i++) {
            final long chunkKey = chunkKeys[i];
            final int regionX = CoordinateUtils.getChunkX(chunkKey) >> 5;
            final int regionZ = CoordinateUtils.getChunkZ(chunkKey) >> 5;
            final long regionKey = CoordinateUtils.getChunkKey(regionX, regionZ);
            if (checkedRegions.add(regionKey)) {
                targetSubscribers.addAll(activeSubscribersForRegion(worldId, regionX, regionZ));
            }
        }
        if (targetSubscribers.isEmpty()) {
            this.haloBatchesDroppedNoSubscribers.increment();
            return;
        }
        final byte[] frame = GoldLeafShardPeerTransport.encodeHaloVoxelBatch(
            worldId,
            regionId,
            chunkKeys,
            sectionYs,
            packedCells,
            count
        );
        int sent = 0;
        for (final String subscriberId : targetSubscribers) {
            if (this.transport.sendFrame(subscriberId, frame)) {
                sent++;
            }
        }
        if (sent > 0) {
            this.haloBatchesFlushed.incrementAndGet();
        }
    }

    // =========================================================================
    // Layer 1 SPI: RegionMigrationHook
    // =========================================================================

    @Override
    public void onProxyPlayerSwitchRequest(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final String targetShardId,
        final int targetChunkX,
        final int targetChunkZ
    ) {
        if (this.closed.get() || playerId == null || targetShardId == null || targetShardId.isBlank()) {
            return;
        }
        if (this.leaseTable.localNodeId().equals(targetShardId)) {
            return;
        }
        final long now = this.clockMs.getAsLong();
        final Long existingUntil = this.inFlightHandoffUntilMs.get(playerId);
        if (existingUntil != null && now < existingUntil) {
            return;
        }
        this.inFlightHandoffUntilMs.put(playerId, now + this.config.handoffCooldownMs);
        this.disconnectSaveSuppressUntilMs.put(playerId, now + DISCONNECT_SAVE_SUPPRESSION_TTL_MS);
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final GoldLeafShardPeerTransport.PlayerHandoff handoff = new GoldLeafShardPeerTransport.PlayerHandoff(
            worldId,
            playerId,
            this.leaseTable.localNodeId(),
            targetShardId,
            targetChunkX,
            targetChunkZ
        );
        this.transport.broadcastFrame(GoldLeafShardPeerTransport.encodePlayerHandoff(handoff));
        this.playerHandoffsEmitted.incrementAndGet();
    }

    @Override
    public void onRegionInactive(final @Nullable ServerLevel world, final long regionId) {
        final ShardedColdStorageCoordinator coordinator = ShardedColdStorageCoordinator.getActive();
        if (coordinator != null) {
            coordinator.requestAsyncFlush();
        }
    }

    @Override
    public void onRegionDestroy(final @Nullable ServerLevel world, final long regionId) {
        final ShardedColdStorageCoordinator coordinator = ShardedColdStorageCoordinator.getActive();
        if (coordinator != null) {
            coordinator.requestAsyncFlush();
        }
    }

    @Override
    public RegionMigrationHook.@Nullable PendingPlayerHandoff consumePendingPlayerHandoff(final UUID playerId) {
        if (this.closed.get() || playerId == null) {
            return null;
        }
        final StoredPendingHandoff entry = this.pendingInboundHandoffs.remove(playerId);
        if (entry == null || this.clockMs.getAsLong() >= entry.expiresAtMs()) {
            return null;
        }
        return entry.target();
    }

    @Override
    public boolean shouldSuppressDisconnectSave(final UUID playerId) {
        if (this.closed.get() || playerId == null) {
            return false;
        }
        final Long until = this.disconnectSaveSuppressUntilMs.get(playerId);
        if (until == null) {
            return false;
        }
        if (this.clockMs.getAsLong() >= until) {
            this.disconnectSaveSuppressUntilMs.remove(playerId, until);
            return false;
        }
        return true;
    }

    @Override
    public boolean wantsInlinePlayerStateSnapshot(final UUID playerId) {
        if (this.closed.get() || playerId == null || this.config.storage == null
            || !this.config.storage.inlinePlayerStateHandoff) {
            return false;
        }
        return !this.isPlayerInHandoff(playerId);
    }

    @Override
    public void onPlayerStateSnapshotReady(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final String targetShardId,
        final byte[] compressedNbt
    ) {
        if (this.closed.get() || playerId == null || targetShardId == null || targetShardId.isBlank()
            || compressedNbt == null || compressedNbt.length == 0) {
            return;
        }
        if (this.leaseTable.localNodeId().equals(targetShardId)) {
            return;
        }
        if (compressedNbt.length > GoldLeafShardPeerTransport.MAX_PLAYER_STATE_SNAPSHOT_BYTES) {
            this.oversizedPlayerStateSnapshotsSkipped.increment();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Skipping inline 0x15 player-state snapshot for {} -> {} ({} bytes exceeds {} byte reliable-UDP cap; configure sharding.storage.shared-playerdata-dir for oversized inventories)",
                playerId,
                targetShardId,
                compressedNbt.length,
                GoldLeafShardPeerTransport.MAX_PLAYER_STATE_SNAPSHOT_BYTES
            );
            return;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final int mtu = GoldLeafShardPeerTransport.PLAYER_STATE_FRAGMENT_MTU_BYTES;
        final int totalFragments = (compressedNbt.length + mtu - 1) / mtu;
        final long transferId = this.transferIdSeq.getAndIncrement();
        final java.util.List<byte[]> encodedFragments = new java.util.ArrayList<>(totalFragments);
        try {
            for (int idx = 0; idx < totalFragments; idx++) {
                final int start = idx * mtu;
                final int len = Math.min(mtu, compressedNbt.length - start);
                final byte[] slice = java.util.Arrays.copyOfRange(compressedNbt, start, start + len);
                final int crc = GoldLeafShardPeerTransport.computeCrc32c(slice);
                final var fragment = new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment(
                    worldId,
                    playerId,
                    this.leaseTable.localNodeId(),
                    targetShardId,
                    transferId,
                    idx,
                    totalFragments,
                    crc,
                    slice
                );
                encodedFragments.add(GoldLeafShardPeerTransport.encodePlayerStateFragment(fragment));
            }
            final long now = this.clockMs.getAsLong();
            if (this.unackedOutboundTransfers.size() >= 64) {
                this.unackedOutboundTransfers.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs());
            }
            this.unackedOutboundTransfers.put(
                transferId,
                new OutboundPlayerStateTransfer(targetShardId, encodedFragments, now + PENDING_HANDOFF_TTL_MS)
            );
            boolean allSent = true;
            for (final byte[] frame : encodedFragments) {
                if (!this.transport.sendFrame(targetShardId, frame)) {
                    allSent = false;
                }
            }
            if (allSent) {
                this.playerStateSnapshotsEmitted.increment();
            }
        } catch (final IOException ex) {
            this.unackedOutboundTransfers.remove(transferId);
            this.oversizedPlayerStateSnapshotsSkipped.increment();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed to encode inline 0x15 player-state snapshot for {} -> {}",
                playerId,
                targetShardId,
                ex
            );
        }
    }

    /**
     * Retransmits any unacknowledged outbound {@code 0x15} player-state transfers (ARQ retry
     * helper for UDP packet-loss recovery).
     */
    public int retransmitUnackedPlayerStates() {
        final long now = this.clockMs.getAsLong();
        int retried = 0;
        for (final var entry : this.unackedOutboundTransfers.entrySet()) {
            final OutboundPlayerStateTransfer transfer = entry.getValue();
            if (now >= transfer.expiresAtMs()) {
                this.unackedOutboundTransfers.remove(entry.getKey(), transfer);
                continue;
            }
            for (final byte[] frame : transfer.encodedFragments()) {
                this.transport.sendFrame(transfer.targetShardId(), frame);
            }
            retried++;
        }
        return retried;
    }

    @Override
    public byte @Nullable [] consumePendingPlayerState(final UUID playerId) {
        if (this.closed.get() || playerId == null) {
            return null;
        }
        final StoredPendingPlayerState entry = this.pendingInboundPlayerStates.remove(playerId);
        if (entry == null || this.clockMs.getAsLong() >= entry.expiresAtMs()) {
            return null;
        }
        return entry.compressedNbt();
    }

    // =========================================================================
    // Layer 1 SPI: RegionShardArbitrator
    // =========================================================================

    @Override
    public boolean onCrossSeamScheduledTick(
        final @Nullable ServerLevel world,
        final boolean isBlock,
        final BlockPos pos,
        final long triggerTick,
        final int priority,
        final Object tickType
    ) {
        if (this.closed.get() || !this.config.forwardCrossSeamTicks || pos == null) {
            return false;
        }
        final int shift = resolveRegionShift();
        final int sectionX = (pos.getX() >> 4) >> shift;
        final int sectionZ = (pos.getZ() >> 4) >> shift;
        final String targetShard = this.leaseTable.resolveRemoteShardId(world, sectionX, sectionZ);
        if (targetShard == null) {
            return false;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final GoldLeafShardPeerTransport.SeamScheduledTick msg = new GoldLeafShardPeerTransport.SeamScheduledTick(
            worldId,
            isBlock,
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            triggerTick,
            priority,
            String.valueOf(tickType)
        );
        final boolean sent = this.transport.sendFrame(targetShard, GoldLeafShardPeerTransport.encodeSeamScheduledTick(msg));
        if (sent) {
            this.seamTicksForwarded.incrementAndGet();
        }
        return sent;
    }

    @Override
    public boolean allowDamage(
        final @Nullable ServerLevel world,
        final UUID victimId,
        final @Nullable UUID attackerId,
        final float damage,
        final String damageType
    ) {
        if (this.closed.get() || !this.config.arbitrateCrossSeamCombat || victimId == null) {
            return true;
        }
        if (this.isPlayerInHandoff(victimId)) {
            final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
            final GoldLeafShardPeerTransport.CombatArbitration intent =
                new GoldLeafShardPeerTransport.CombatArbitration(
                    worldId,
                    victimId,
                    attackerId,
                    damage,
                    damageType != null ? damageType : "generic",
                    false,
                    false
                );
            this.transport.broadcastFrame(GoldLeafShardPeerTransport.encodeCombatArbitration(intent));
            return false;
        }
        return true;
    }

    @Override
    public boolean allowContainerOpen(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final @Nullable BlockPos containerPos
    ) {
        if (this.closed.get() || !this.config.enforceSingleOwnerContainers || playerId == null) {
            return true;
        }
        if (this.isPlayerInHandoff(playerId)) {
            return false;
        }
        if (containerPos != null) {
            final int shift = resolveRegionShift();
            final int sectionX = (containerPos.getX() >> 4) >> shift;
            final int sectionZ = (containerPos.getZ() >> 4) >> shift;
            if (this.leaseTable.isRemoteLeasedSection(world, sectionX, sectionZ)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean onOptimisticBlockAction(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final BlockPos pos,
        final int faceOrdinal,
        final boolean isPlace,
        final String itemOrBlockId
    ) {
        if (this.closed.get() || playerId == null || pos == null) {
            return false;
        }
        final int shift = resolveRegionShift();
        final int chunkX = pos.getX() >> 4;
        final int chunkZ = pos.getZ() >> 4;
        final int sectionX = chunkX >> shift;
        final int sectionZ = chunkZ >> shift;
        final String targetShard = this.leaseTable.resolveRemoteShardId(world, sectionX, sectionZ);
        if (targetShard == null) {
            return false;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final int regionX = chunkX >> 5;
        final int regionZ = chunkZ >> 5;
        if (!isSubscribedToRegion(worldId, regionX, regionZ)) {
            subscribeToRegion(worldId, regionX, regionZ, targetShard, DEFAULT_REGION_SUBSCRIPTION_TTL_MS);
        }
        final int safeFace = (faceOrdinal >= 0 && faceOrdinal <= 5) ? faceOrdinal : 0;
        final GoldLeafShardPeerTransport.BlockActionIntent intent = new GoldLeafShardPeerTransport.BlockActionIntent(
            worldId,
            playerId,
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            safeFace,
            isPlace,
            itemOrBlockId != null ? itemOrBlockId : ""
        );
        final boolean sent = this.transport.sendFrame(
            targetShard,
            GoldLeafShardPeerTransport.encodeBlockActionIntent(intent)
        );
        if (sent) {
            this.blockActionIntentsForwarded.increment();
        }
        return sent;
    }

    // =========================================================================
    // Layer 2: Multi-World Tier 4 RemoteShardLocator
    // =========================================================================

    @Override
    public @Nullable String resolveRemoteShardId(final long chunkKey, final int chunkX, final int chunkZ) {
        return this.resolveRemoteShardId(LcaResidencyManager.DEFAULT_WORLD_ID, chunkKey, chunkX, chunkZ);
    }

    @Override
    public @Nullable String resolveRemoteShardId(
        final @Nullable String worldId,
        final long chunkKey,
        final int chunkX,
        final int chunkZ
    ) {
        final int shift = resolveRegionShift();
        return this.leaseTable.resolveRemoteShardIdForWorld(worldId, chunkX >> shift, chunkZ >> shift);
    }

    // =========================================================================
    // Inbound LSHD Peer Frame Dispatcher (off-tick, non-blocking, fail-closed)
    // =========================================================================

    public void onInboundFrame(final String fromShardId, final byte[] frameBytes) {
        if (this.closed.get() || frameBytes == null || frameBytes.length == 0) {
            return;
        }
        try {
            final byte frameType = GoldLeafShardPeerTransport.peekFrameType(frameBytes);
            switch (frameType) {
                case LshdRemoteShardRpcClient.FRAME_TIER4_CHUNK_PROBE_REQ -> handleTier4ProbeRequest(fromShardId, frameBytes);
                case LshdRemoteShardRpcClient.FRAME_TIER4_CHUNK_PROBE_RESP -> {
                    final LshdRemoteShardRpcClient rpc = this.attachedRpcClient;
                    if (rpc != null) {
                        rpc.onResponseFrameReceived(frameBytes);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_HALO_VOXEL_BATCH -> {
                    final var batch = GoldLeafShardPeerTransport.decodeHaloVoxelBatch(frameBytes);
                    final var listener = this.haloBatchListener;
                    if (listener != null) {
                        listener.accept(batch);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_SEAM_SCHEDULED_TICK -> {
                    final var tick = GoldLeafShardPeerTransport.decodeSeamScheduledTick(frameBytes);
                    final var listener = this.seamTickListener;
                    if (listener != null) {
                        listener.accept(tick);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_COMBAT_ARBITRATION -> {
                    final var combat = GoldLeafShardPeerTransport.decodeCombatArbitration(frameBytes);
                    final var listener = this.combatListener;
                    if (listener != null) {
                        listener.accept(combat);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_LEASE_SYNC -> {
                    final var sync = GoldLeafShardPeerTransport.decodeLeaseSync(frameBytes);
                    this.leaseTable.applyRemoteLease(sync.lease());
                }
                case GoldLeafShardPeerTransport.FRAME_PLAYER_HANDOFF -> {
                    final var handoff = GoldLeafShardPeerTransport.decodePlayerHandoff(frameBytes);
                    if (this.leaseTable.localNodeId().equals(handoff.targetShardId())) {
                        final long now = this.clockMs.getAsLong();
                        if (this.pendingInboundHandoffs.size() >= 64) {
                            this.pendingInboundHandoffs.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs());
                        }
                        this.pendingInboundHandoffs.put(
                            handoff.playerId(),
                            new StoredPendingHandoff(
                                new RegionMigrationHook.PendingPlayerHandoff(
                                    handoff.worldId(),
                                    handoff.targetChunkX(),
                                    handoff.targetChunkZ()
                                ),
                                now + PENDING_HANDOFF_TTL_MS
                            )
                        );
                    }
                    final var listener = this.handoffListener;
                    if (listener != null) {
                        listener.accept(handoff);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_PLAYER_STATE_SNAPSHOT -> {
                    final var fragment = GoldLeafShardPeerTransport.decodePlayerStateFragment(frameBytes);
                    if (this.leaseTable.localNodeId().equals(fragment.targetShardId())) {
                        final long now = this.clockMs.getAsLong();
                        final byte[] completePayload;
                        if (fragment.totalFragments() == 1) {
                            completePayload = fragment.fragmentBytes();
                        } else {
                            if (this.inboundFragmentAssemblies.size() >= 64) {
                                this.inboundFragmentAssemblies.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs);
                            }
                            final FragmentAssembly assembly = this.inboundFragmentAssemblies.computeIfAbsent(
                                fragment.transferId(),
                                ignored -> new FragmentAssembly(fragment.totalFragments(), now + PENDING_HANDOFF_TTL_MS)
                            );
                            completePayload = assembly.accept(fragment.fragmentIndex(), fragment.fragmentBytes());
                            if (completePayload != null) {
                                this.inboundFragmentAssemblies.remove(fragment.transferId(), assembly);
                            }
                        }
                        if (completePayload != null) {
                            if (this.pendingInboundPlayerStates.size() >= 64) {
                                this.pendingInboundPlayerStates.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs());
                            }
                            this.pendingInboundPlayerStates.put(
                                fragment.playerId(),
                                new StoredPendingPlayerState(completePayload, now + PENDING_HANDOFF_TTL_MS)
                            );
                            this.playerStateSnapshotsReceived.increment();
                            final var ack = new GoldLeafShardPeerTransport.PlayerStateAck(
                                fragment.playerId(),
                                this.leaseTable.localNodeId(),
                                fragment.transferId()
                            );
                            this.transport.sendFrame(
                                fragment.sourceShardId(),
                                GoldLeafShardPeerTransport.encodePlayerStateAck(ack)
                            );
                        }
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_PLAYER_STATE_ACK -> {
                    final var ack = GoldLeafShardPeerTransport.decodePlayerStateAck(frameBytes);
                    if (this.unackedOutboundTransfers.remove(ack.transferId()) != null) {
                        this.playerStateAcksReceived.increment();
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_BLOCK_ACTION_INTENT -> {
                    final var intent = GoldLeafShardPeerTransport.decodeBlockActionIntent(frameBytes);
                    final var listener = this.blockActionListener;
                    if (listener != null) {
                        listener.accept(intent);
                    }
                    final int chunkX = intent.x() >> 4;
                    final int chunkZ = intent.z() >> 4;
                    final int shift = resolveRegionShift();
                    if (this.leaseTable.resolveRemoteShardIdForWorld(intent.worldId(), chunkX >> shift, chunkZ >> shift) == null) {
                        final BiConsumer<String, GoldLeafShardPeerTransport.BlockActionIntent> asyncExec =
                            this.asyncBlockActionExecutor;
                        if (asyncExec != null) {
                            this.blockActionIntentsExecuted.increment();
                            asyncExec.accept(fromShardId, intent);
                        } else {
                            final BlockActionAuthoritativeExecutor executor = this.blockActionExecutor;
                            if (executor != null) {
                                final int authoritativeStateId = executor.executeAuthoritative(intent);
                                this.blockActionIntentsExecuted.increment();
                                if (authoritativeStateId >= 0) {
                                    emitAuthoritativeBlockReconcile(intent, fromShardId, authoritativeStateId);
                                }
                            }
                        }
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_REGION_SUBSCRIPTION -> {
                    final var sub = GoldLeafShardPeerTransport.decodeRegionSubscription(frameBytes);
                    if (!this.leaseTable.localNodeId().equals(sub.subscriberShardId())) {
                        final RegionCoordKey key = new RegionCoordKey(sub.worldId(), sub.regionX(), sub.regionZ());
                        if (sub.subscribe()) {
                            final long ttl = sub.ttlMs() > 0L ? sub.ttlMs() : DEFAULT_REGION_SUBSCRIPTION_TTL_MS;
                            final long expiresAt = this.clockMs.getAsLong() + ttl;
                            this.regionSubscribers
                                .computeIfAbsent(key, ignored -> new ConcurrentHashMap<>())
                                .put(sub.subscriberShardId(), expiresAt);
                            this.regionSubscriptionsReceived.increment();
                        } else {
                            final ConcurrentHashMap<String, Long> subscribers = this.regionSubscribers.get(key);
                            if (subscribers != null) {
                                subscribers.remove(sub.subscriberShardId());
                                if (subscribers.isEmpty()) {
                                    this.regionSubscribers.remove(key, subscribers);
                                }
                            }
                        }
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_LCA_MANIFEST_SYNC -> {
                    final var manifest = GoldLeafShardPeerTransport.decodeLcaManifestSync(frameBytes);
                    final Executor offTick = this.offTickExecutor;
                    if (offTick != null) {
                        offTick.execute(() -> {
                            try {
                                handleLcaManifestSyncRequest(manifest);
                            } catch (final IOException ex) {
                                LOGGER.warn(
                                    "[GoldLeaf-Shard S-004] Failed off-tick 0x19 manifest sync for {}:{}:({},{}): {}",
                                    manifest.worldId(),
                                    manifest.storageCategory(),
                                    manifest.regionX(),
                                    manifest.regionZ(),
                                    ex.getMessage()
                                );
                            }
                        });
                    } else {
                        handleLcaManifestSyncRequest(manifest);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_LCA_CHUNK_DELTA -> {
                    final var delta = GoldLeafShardPeerTransport.decodeLcaChunkDelta(frameBytes);
                    this.lcaChunkDeltasReceived.increment();
                    final var listener = this.lcaChunkDeltaListener;
                    if (listener != null) {
                        listener.accept(delta);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_SHARED_STATE_SYNC -> {
                    final var sync = GoldLeafShardPeerTransport.decodeSharedStateSync(frameBytes);
                    if (!this.leaseTable.localNodeId().equals(sync.originShardId())) {
                        final var listener = this.sharedStateListener;
                        if (listener != null) {
                            listener.accept(sync);
                        }
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_PLAYER_KINEMATICS -> {
                    final var batch = GoldLeafShardPeerTransport.decodePlayerKinematicBatch(frameBytes);
                    if (!this.leaseTable.localNodeId().equals(batch.originShardId())) {
                        final var listener = this.playerKinematicsListener;
                        if (listener != null) {
                            listener.accept(batch);
                        }
                    }
                }
                default -> {
                    this.malformedFramesRejected.incrementAndGet();
                    LOGGER.warn(
                        "[GoldLeaf-Shard S-004] Unknown LSHD frame type 0x{} from shard '{}'",
                        Integer.toHexString(frameType & 0xFF),
                        fromShardId
                    );
                    return;
                }
            }
            this.inboundFramesProcessed.incrementAndGet();
        } catch (final IOException ex) {
            this.malformedFramesRejected.incrementAndGet();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected malformed LSHD frame ({} bytes) from shard '{}': {}",
                frameBytes.length,
                fromShardId,
                ex.getMessage()
            );
        }
    }

    public void emitAuthoritativeBlockReconcile(
        final GoldLeafShardPeerTransport.BlockActionIntent intent,
        final String originatingShardId,
        final int authoritativeStateId
    ) {
        final int chunkX = intent.x() >> 4;
        final int chunkZ = intent.z() >> 4;
        final int sectionY = intent.y() >> 4;
        final int localIdx = ((intent.y() & 15) << 8) | ((intent.z() & 15) << 4) | (intent.x() & 15);
        final int packedCell = DirtyVoxelHaloSink.packDirtyVoxel(localIdx, authoritativeStateId);
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final int regionX = chunkX >> 5;
        final int regionZ = chunkZ >> 5;
        final Set<String> targets = new HashSet<>(activeSubscribersForRegion(intent.worldId(), regionX, regionZ));
        if (originatingShardId != null && !originatingShardId.isBlank()
            && !this.leaseTable.localNodeId().equals(originatingShardId)) {
            targets.add(originatingShardId);
        }
        if (targets.isEmpty()) {
            return;
        }
        final byte[] frame = GoldLeafShardPeerTransport.encodeHaloVoxelBatch(
            intent.worldId(),
            CoordinateUtils.getChunkKey(regionX, regionZ),
            new long[]{chunkKey},
            new int[]{sectionY},
            new int[]{packedCell},
            1
        );
        int sent = 0;
        for (final String target : targets) {
            if (this.transport.sendFrame(target, frame)) {
                sent++;
            }
        }
        if (sent > 0) {
            this.haloBatchesFlushed.incrementAndGet();
        }
    }

    private void handleLcaManifestSyncRequest(
        final GoldLeafShardPeerTransport.LcaManifestSync manifest
    ) throws IOException {
        final LcaRegionChunkSource source = this.lcaRegionChunkSource;
        if (source == null || this.leaseTable.localNodeId().equals(manifest.requesterShardId())) {
            return;
        }
        final Map<Integer, byte[]> localChunks = source.readRegionChunkPayloads(
            manifest.worldId(),
            manifest.storageCategory(),
            manifest.regionX(),
            manifest.regionZ()
        );
        if (localChunks == null || localChunks.isEmpty()) {
            return;
        }
        final Map<Integer, Long> requesterHashes = new HashMap<>(manifest.chunkIndices().length * 2 + 1);
        for (int i = 0; i < manifest.chunkIndices().length; i++) {
            requesterHashes.put(manifest.chunkIndices()[i], manifest.contentHashes()[i]);
        }
        for (final var entry : localChunks.entrySet()) {
            final int chunkIndex = entry.getKey();
            final byte[] payload = entry.getValue();
            if (payload == null || payload.length == 0 || payload.length > GoldLeafShardPeerTransport.MAX_LCA_CHUNK_DELTA_BYTES) {
                continue;
            }
            final long hash = GoldLeafShardPeerTransport.computeContentHash64(payload);
            final Long requesterHash = requesterHashes.get(chunkIndex);
            if (requesterHash != null && requesterHash == hash) {
                this.lcaChunksSkippedIdentical.increment();
                continue;
            }
            final int crc = GoldLeafShardPeerTransport.computeCrc32c(payload);
            final byte[] deltaFrame = GoldLeafShardPeerTransport.encodeLcaChunkDelta(
                new GoldLeafShardPeerTransport.LcaChunkDelta(
                    manifest.worldId(),
                    manifest.storageCategory(),
                    manifest.regionX(),
                    manifest.regionZ(),
                    chunkIndex,
                    hash,
                    crc,
                    payload
                )
            );
            if (this.transport.sendFrame(manifest.requesterShardId(), deltaFrame)) {
                this.lcaChunkDeltasSent.increment();
            }
        }
    }

    private void handleTier4ProbeRequest(final String fromShardId, final byte[] frameBytes) throws IOException {
        final LshdRemoteShardRpcClient.ProbeRequest req = LshdRemoteShardRpcClient.decodeProbeRequest(frameBytes);
        final LcaChunkResidencyCache cache = this.residencyManager.getCacheIfPresent(req.worldId());
        final LcaChunkResidencyCache.FrozenReadSnapshot frozen = cache != null
            ? cache.getReadSnapshot(CoordinateUtils.getChunkKey(req.chunkX(), req.chunkZ()))
            : null;
        final RawChunkFrameSnapshot baseFrame = frozen != null ? frozen.baseFrame() : null;
        final byte[] response = baseFrame != null
            ? LshdRemoteShardRpcClient.encodeProbeResponseOk(req.requestId(), baseFrame)
            : LshdRemoteShardRpcClient.encodeProbeResponseNotFound(req.requestId());
        this.transport.sendFrame(fromShardId, response);
        this.tier4ProbesServed.incrementAndGet();
    }

    private static int resolveRegionShift() {
        final int rawShift = TickRegions.getRegionChunkShift();
        return rawShift >= 31 ? 4 : rawShift;
    }

    public long inboundFramesProcessed() {
        return this.inboundFramesProcessed.get();
    }

    public long malformedFramesRejected() {
        return this.malformedFramesRejected.get();
    }

    public long haloBatchesFlushed() {
        return this.haloBatchesFlushed.get();
    }

    public long seamTicksForwarded() {
        return this.seamTicksForwarded.get();
    }

    public long playerHandoffsEmitted() {
        return this.playerHandoffsEmitted.get();
    }

    public long tier4ProbesServed() {
        return this.tier4ProbesServed.get();
    }

    public long playerStateSnapshotsEmitted() {
        return this.playerStateSnapshotsEmitted.sum();
    }

    public long playerStateSnapshotsReceived() {
        return this.playerStateSnapshotsReceived.sum();
    }

    public long playerStateAcksReceived() {
        return this.playerStateAcksReceived.sum();
    }

    public long oversizedPlayerStateSnapshotsSkipped() {
        return this.oversizedPlayerStateSnapshotsSkipped.sum();
    }

    public long regionSubscriptionsReceived() {
        return this.regionSubscriptionsReceived.sum();
    }

    public long haloBatchesDroppedNoSubscribers() {
        return this.haloBatchesDroppedNoSubscribers.sum();
    }

    public long blockActionIntentsForwarded() {
        return this.blockActionIntentsForwarded.sum();
    }

    public long blockActionIntentsExecuted() {
        return this.blockActionIntentsExecuted.sum();
    }

    public long lcaChunksSkippedIdentical() {
        return this.lcaChunksSkippedIdentical.sum();
    }

    public long lcaChunkDeltasSent() {
        return this.lcaChunkDeltasSent.sum();
    }

    public long lcaChunkDeltasReceived() {
        return this.lcaChunkDeltasReceived.sum();
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        for (final var entry : this.activeOutboundSubscriptions.entrySet()) {
            final RegionCoordKey key = entry.getKey();
            sendUnsubscribeFrame(key.worldId(), key.regionX(), key.regionZ(), entry.getValue());
        }
        this.activeOutboundSubscriptions.clear();
        this.regionSubscribers.clear();
        this.inFlightHandoffUntilMs.clear();
        this.pendingInboundHandoffs.clear();
        this.transport.close();
    }
}
