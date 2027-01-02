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
import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
    private static final long HANDOFF_ACK_WAIT_TIMEOUT_MS = 150L;
    private static final long DISCONNECT_SAVE_SUPPRESSION_TTL_MS = 15_000L;
    public static final long DEFAULT_REGION_SUBSCRIPTION_TTL_MS = 60_000L;
    /** Maximum buffered mutations per section during {@code QUIESCE} before fail-closed rejection ({@code goldleaf-ADR-036} A.1.5, {@code S-004}). */
    public static final int MAX_QUIESCE_BUFFERED_MUTATIONS = 256;

    public enum LeaseTransferPhase {
        PRE_WARM,
        QUIESCE,
        EPOCH_CUTOVER,
        HANDOFF_DRAIN,
        COMPLETED,
        ABORTED
    }

    public enum LocaleMigrationStatus {
        DISABLED,
        NO_ACTIVE_LEASE_OR_PLAYERS,
        SUPPRESSED_PINNED_STATIC,
        SUPPRESSED_COMBAT_FREEZE,
        BELOW_MAJORITY_THRESHOLD,
        COOLDOWN_PENDING,
        NO_TARGET_SHARD_FOR_LOCALE,
        TRANSFER_INITIATED
    }

    public record LocaleLeaseMigrationDecision(
        LocaleMigrationStatus status,
        String worldId,
        int sectionX,
        int sectionZ,
        @Nullable String currentOwnerShardId,
        @Nullable String targetShardId,
        String dominantLocaleGroup,
        @Nullable UUID transferId
    ) {
    }

    public record PlayerProxyBinding(
        @Nullable String proxyId,
        String localeGroup,
        int clientProtocolVersion,
        int clientFlags
    ) {
        public PlayerProxyBinding(final @Nullable String proxyId, final String localeGroup) {
            this(proxyId, localeGroup, GoldLeafProxyTagCodec.UNKNOWN_CLIENT_PROTOCOL, 0);
        }
    }

    private record DominantLocaleWindow(
        String localeGroup,
        long sinceMillis
    ) {
    }

    public record PeerShardHealth(
        GoldLeafShardPeerTransport.ShardHeartbeatLoad heartbeat,
        long receivedAtMs
    ) {
    }

    public record ResidentPlayerDrainSnapshot(
        UUID playerId,
        String worldId,
        int chunkX,
        int chunkZ,
        byte @Nullable [] compressedNbt
    ) {
        public ResidentPlayerDrainSnapshot {
            Objects.requireNonNull(playerId, "playerId");
            Objects.requireNonNull(worldId, "worldId");
        }

        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final ResidentPlayerDrainSnapshot that)) {
                return false;
            }
            return this.chunkX == that.chunkX
                && this.chunkZ == that.chunkZ
                && this.playerId.equals(that.playerId)
                && this.worldId.equals(that.worldId)
                && Arrays.equals(this.compressedNbt, that.compressedNbt);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.playerId, this.worldId, this.chunkX, this.chunkZ);
            return 31 * result + Arrays.hashCode(this.compressedNbt);
        }

        @Override
        public String toString() {
            return "ResidentPlayerDrainSnapshot[playerId=" + this.playerId
                + ", worldId=" + this.worldId
                + ", chunkX=" + this.chunkX
                + ", chunkZ=" + this.chunkZ
                + ", compressedNbt=" + Arrays.toString(this.compressedNbt)
                + "]";
        }
    }

    @FunctionalInterface
    public interface ResidentPlayersProvider {
        List<ResidentPlayerDrainSnapshot> capturePlayersInSection(String worldId, int sectionX, int sectionZ);
    }

    public record LeaseTransferStatus(
        UUID transferId,
        String worldId,
        int sectionX,
        int sectionZ,
        String sourceShardId,
        String targetShardId,
        long sourceLeaseEpoch,
        LeaseTransferPhase phase,
        @Nullable String abortReason,
        int playersMigrated
    ) {
    }

    public record WarmRebootDrainReport(
        String sourceShardId,
        @Nullable String targetShardId,
        int totalOwnedLeases,
        int transferredLeases,
        int failedLeases,
        int playersHandoffEmitted,
        List<LeaseTransferStatus> transfers,
        @Nullable String failureReason
    ) {
    }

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

    private record StoredPendingClientEntityId(int entityId, long expiresAtMs) {
    }

    private record StoredPendingPlayerState(
        String sourceShardId,
        long transferId,
        byte[] compressedNbt,
        long expiresAtMs
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final StoredPendingPlayerState that)) {
                return false;
            }
            return this.transferId == that.transferId
                && this.expiresAtMs == that.expiresAtMs
                && Objects.equals(this.sourceShardId, that.sourceShardId)
                && Arrays.equals(this.compressedNbt, that.compressedNbt);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.sourceShardId, this.transferId, this.expiresAtMs);
            return 31 * result + Arrays.hashCode(this.compressedNbt);
        }

        @Override
        public String toString() {
            return "StoredPendingPlayerState[sourceShardId=" + this.sourceShardId
                + ", transferId=" + this.transferId
                + ", compressedNbt=" + Arrays.toString(this.compressedNbt)
                + ", expiresAtMs=" + this.expiresAtMs + "]";
        }
    }

    private record OutboundTransferRef(String targetShardId, long transferId) {
    }

    private record DeferredPlayerHandoff(
        UUID playerId,
        String targetShardId,
        byte[] frame,
        long deadlineMs
    ) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof DeferredPlayerHandoff that)) {
                return false;
            }
            return this.deadlineMs == that.deadlineMs
                && Objects.equals(this.playerId, that.playerId)
                && Objects.equals(this.targetShardId, that.targetShardId)
                && Arrays.equals(this.frame, that.frame);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.playerId, this.targetShardId, this.deadlineMs);
            return 31 * result + Arrays.hashCode(this.frame);
        }

        @Override
        public String toString() {
            return "DeferredPlayerHandoff[playerId=" + this.playerId
                + ", targetShardId=" + this.targetShardId
                + ", frame=" + Arrays.toString(this.frame)
                + ", deadlineMs=" + this.deadlineMs + "]";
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

    private static final class ActiveOutboundTransfer {
        final UUID transferId;
        final String worldId;
        final int sectionX;
        final int sectionZ;
        final String sourceShardId;
        final String targetShardId;
        final long sourceLeaseEpoch;
        final long preWarmDeadlineMs;
        final @Nullable ResidentPlayersProvider playersProvider;
        volatile LeaseTransferPhase phase = LeaseTransferPhase.PRE_WARM;
        volatile long quiesceDeadlineMs;
        volatile @Nullable String abortReason;
        volatile int playersMigrated;
        volatile List<ResidentPlayerDrainSnapshot> capturedPlayers = List.of();
        final ArrayDeque<Runnable> bufferedMutations = new ArrayDeque<>();

        ActiveOutboundTransfer(
            final UUID transferId,
            final String worldId,
            final int sectionX,
            final int sectionZ,
            final String sourceShardId,
            final String targetShardId,
            final long sourceLeaseEpoch,
            final long preWarmDeadlineMs,
            final @Nullable ResidentPlayersProvider playersProvider
        ) {
            this.transferId = transferId;
            this.worldId = worldId;
            this.sectionX = sectionX;
            this.sectionZ = sectionZ;
            this.sourceShardId = sourceShardId;
            this.targetShardId = targetShardId;
            this.sourceLeaseEpoch = sourceLeaseEpoch;
            this.preWarmDeadlineMs = preWarmDeadlineMs;
            this.playersProvider = playersProvider;
        }

        LeaseTransferStatus snapshot() {
            return new LeaseTransferStatus(
                this.transferId,
                this.worldId,
                this.sectionX,
                this.sectionZ,
                this.sourceShardId,
                this.targetShardId,
                this.sourceLeaseEpoch,
                this.phase,
                this.abortReason,
                this.playersMigrated
            );
        }
    }

    private static final class ActiveInboundTransfer {
        final UUID transferId;
        final String worldId;
        final int sectionX;
        final int sectionZ;
        final int regionX;
        final int regionZ;
        final String sourceShardId;
        final long currentLeaseEpoch;
        final long expiresAtMs;
        final boolean subscribedForTransfer;
        volatile boolean quiesceFlushReceived;
        volatile long finalVoxelSeq;
        volatile int expectedPlayerCount;
        final AtomicInteger observedPlayerSnapshots = new AtomicInteger();
        volatile boolean quiesceAckSent;

        ActiveInboundTransfer(
            final UUID transferId,
            final String worldId,
            final int sectionX,
            final int sectionZ,
            final int regionX,
            final int regionZ,
            final String sourceShardId,
            final long currentLeaseEpoch,
            final long expiresAtMs,
            final boolean subscribedForTransfer
        ) {
            this.transferId = transferId;
            this.worldId = worldId;
            this.sectionX = sectionX;
            this.sectionZ = sectionZ;
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.sourceShardId = sourceShardId;
            this.currentLeaseEpoch = currentLeaseEpoch;
            this.expiresAtMs = expiresAtMs;
            this.subscribedForTransfer = subscribedForTransfer;
        }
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
    private final ConcurrentHashMap<UUID, StoredPendingClientEntityId> pendingProxyTagEntityIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, FragmentAssembly> inboundFragmentAssemblies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, OutboundPlayerStateTransfer> unackedOutboundTransfers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, OutboundTransferRef> latestOutboundTransferByPlayer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, DeferredPlayerHandoff> deferredHandoffsByTransferId = new ConcurrentHashMap<>();
    private volatile java.util.function.@Nullable Consumer<GoldLeafShardPeerTransport.WorldClockSync> worldClockSyncListener;
    private volatile @Nullable String activeClockAuthorityNodeId;
    private volatile long lastClockAuthorityTimestampMs;
    private final ConcurrentHashMap<RegionCoordKey, ConcurrentHashMap<String, Long>> regionSubscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RegionCoordKey, String> activeOutboundSubscriptions = new ConcurrentHashMap<>();
    private final AtomicLong transferIdSeq = new AtomicLong(1L);
    private final AtomicLong heartbeatFrameSeq = new AtomicLong(1L);
    private final AtomicLong localVoxelMutationSeq = new AtomicLong(0L);
    private final AtomicLong membershipEpoch = new AtomicLong(0L);
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, PeerShardHealth> peerHeartbeats = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastHeartbeatSeqByOrigin = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, GoldLeafShardPeerTransport.ShardMemberRecord> knownShardMembers =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, GoldLeafShardPeerTransport.ProxyMemberRecord> knownProxyMembers =
        new ConcurrentHashMap<>();
    private final Set<String> knownProxyIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Long> lastMembershipSeqByProxy = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, PlayerProxyBinding> playerProxyBindings = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<GoldLeafShardLeaseTable.SectionKey, ConcurrentHashMap<UUID, String>> sectionPlayerLocales =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<GoldLeafShardLeaseTable.SectionKey, Long> sectionLastCombatMs =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<GoldLeafShardLeaseTable.SectionKey, DominantLocaleWindow> sectionDominantLocaleWindows =
        new ConcurrentHashMap<>();
    private final Set<GoldLeafShardLeaseTable.SectionKey> staticallyPinnedSections = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Long> rebalanceImbalanceSinceMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<GoldLeafShardLeaseTable.SectionKey, Long> sectionLastRebalanceMs =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<GoldLeafShardLeaseTable.SectionKey, Long> sectionLastHandoffMs =
        new ConcurrentHashMap<>();
    private final LongAdder loadRebalancesInitiated = new LongAdder();
    private volatile double lastLocalMsptMean = 0.0D;
    private volatile int lastLocalActivePlayers = 0;
    private volatile long lastLocalNvmeFreeMb = 0L;
    private final LongAdder membershipSyncsReceived = new LongAdder();
    private final ConcurrentHashMap<UUID, ActiveOutboundTransfer> outboundTransfers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, LeaseTransferStatus> completedTransferStatuses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<GoldLeafShardLeaseTable.SectionKey, ActiveOutboundTransfer> quiescedSections =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ActiveInboundTransfer> inboundTransfers = new ConcurrentHashMap<>();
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
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.HaloVoxelBatchV11> haloBatchV11Listener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.QuantizedKinematicBatchV11> quantizedKinematicsListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.CrowdOffloadSync> crowdOffloadListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.EcBlobOp> ecBlobOpListener;
    private volatile @Nullable BiConsumer<String, byte[]> historyQueryRpcListener;
    private volatile @Nullable BiConsumer<String, byte[]> historyApplyRpcListener;
    private volatile @Nullable Executor offTickExecutor;
    private final CrowdOffloadCoordinator crowdOffloadCoordinator = new CrowdOffloadCoordinator();
    private final ConcurrentHashMap<String, AtomicInteger> pendingOutboundHandoffsSinceHeartbeat =
        new ConcurrentHashMap<>();
    private final LongAdder crowdOffloadSyncsReceived = new LongAdder();
    private final LongAdder crowdOffloadSyncsRejected = new LongAdder();
    private final LongAdder starAggregatedKinematicsRelayed = new LongAdder();
    private final ConcurrentHashMap<UUID, ReplicatedPlayerDataRecord> playerDataBackups = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, java.util.concurrent.CompletableFuture<ReplicatedPlayerDataRecord>> pendingPlayerDataFetches = new ConcurrentHashMap<>();
    private volatile java.nio.file.@Nullable Path playerDataReplicaDir;

    public record ReplicatedPlayerDataRecord(UUID playerId, long savedAtMillis, byte[] compressedNbt) {
        public ReplicatedPlayerDataRecord {
            compressedNbt = compressedNbt == null ? new byte[0] : compressedNbt.clone();
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ReplicatedPlayerDataRecord that)) {
                return false;
            }
            return this.savedAtMillis == that.savedAtMillis
                && Objects.equals(this.playerId, that.playerId)
                && Arrays.equals(this.compressedNbt, that.compressedNbt);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.playerId, this.savedAtMillis);
            return 31 * result + Arrays.hashCode(this.compressedNbt);
        }

        @Override
        public String toString() {
            return "ReplicatedPlayerDataRecord[playerId=" + this.playerId
                + ", savedAtMillis=" + this.savedAtMillis
                + ", compressedNbt=" + Arrays.toString(this.compressedNbt) + "]";
        }
    }

    private final AtomicLong inboundFramesProcessed = new AtomicLong();
    private final AtomicLong malformedFramesRejected = new AtomicLong();
    private final AtomicLong haloBatchesFlushed = new AtomicLong();
    private final AtomicLong seamTicksForwarded = new AtomicLong();
    private final AtomicLong playerHandoffsEmitted = new AtomicLong();
    private final AtomicLong playerHandoffsUnicast = new AtomicLong();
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
    private final LongAdder heartbeatsBroadcast = new LongAdder();
    private final LongAdder heartbeatsReceived = new LongAdder();
    private final LongAdder leaseTransfersCompleted = new LongAdder();
    private final LongAdder leaseTransfersAborted = new LongAdder();
    private final LongAdder backupRegionsSynced = new LongAdder();
    private final LongAdder crashFailoverPromotions = new LongAdder();
    private volatile int cachedAutoCapacityWeightMilli = ShardPlacementPolicy.DEFAULT_CAPACITY_WEIGHT_MILLI;
    private volatile long lastAutoWeightComputeMs = Long.MIN_VALUE;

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
        this.leaseTable.setCrowdOffloadMembershipCheck((worldId, sectionX, sectionZ) -> {
            final var roster = this.crowdOffloadCoordinator.getActiveRoster(
                worldId,
                sectionX,
                sectionZ,
                this.clockMs.getAsLong()
            );
            return roster != null && roster.offloadShardIds().contains(this.leaseTable.localNodeId());
        });
        final boolean hasSecret = this.config.clusterSecret != null && !this.config.clusterSecret.isBlank();
        this.transport.configurePeerAuthentication(hasSecret ? this.config.clusterSecret : "", this::isProxyPeerId);
        final boolean hasJoinSeeds = this.config.join != null && !this.config.join.isEmpty();
        if (!hasSecret && !hasJoinSeeds) {
            this.transport.setRejectUnknownSources(true);
        }
        this.transport.setInboundHandler(this::onInboundFrame);
    }

    private boolean isProxyPeerId(final @Nullable String peerId) {
        if (peerId == null || peerId.isBlank()) {
            return false;
        }
        if (this.knownProxyMembers.containsKey(peerId) || this.knownProxyIds.contains(peerId)) {
            return true;
        }
        final String lower = peerId.toLowerCase(Locale.ROOT);
        return lower.startsWith("proxy:")
            || lower.startsWith("proxy-")
            || lower.equals("quicksilver")
            || lower.startsWith("quicksilver-");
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

    public CrowdOffloadCoordinator crowdOffloadCoordinator() {
        return this.crowdOffloadCoordinator;
    }

    public void setHaloBatchV11Listener(
        final @Nullable Consumer<GoldLeafShardPeerTransport.HaloVoxelBatchV11> listener
    ) {
        this.haloBatchV11Listener = listener;
    }

    public void setQuantizedKinematicsListener(
        final @Nullable Consumer<GoldLeafShardPeerTransport.QuantizedKinematicBatchV11> listener
    ) {
        this.quantizedKinematicsListener = listener;
    }

    public void setCrowdOffloadListener(
        final @Nullable Consumer<GoldLeafShardPeerTransport.CrowdOffloadSync> listener
    ) {
        this.crowdOffloadListener = listener;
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
     * Registers the inbound {@code 0x21} ({@link GoldLeafShardPeerTransport#FRAME_EC_BLOB_OP})
     * handler used by {@code ErasureCodedPeerBlobStore} ({@code goldleaf-ADR-036} §3.7).
     */
    public void setEcBlobOpListener(final @Nullable Consumer<GoldLeafShardPeerTransport.EcBlobOp> listener) {
        this.ecBlobOpListener = listener;
    }

    /** Registers the inbound {@code 0x27} ({@link GoldLeafShardPeerTransport#FRAME_HISTORY_QUERY_RPC}) handler. */
    public void setHistoryQueryRpcListener(final @Nullable BiConsumer<String, byte[]> listener) {
        this.historyQueryRpcListener = listener;
    }

    /** Registers the inbound {@code 0x28} ({@link GoldLeafShardPeerTransport#FRAME_HISTORY_APPLY_RPC}) handler. */
    public void setHistoryApplyRpcListener(final @Nullable BiConsumer<String, byte[]> listener) {
        this.historyApplyRpcListener = listener;
    }

    /** Transmits an authenticated {@code 0x27}/{@code 0x28} history RPC frame to {@code targetShardId}. */
    public boolean sendHistoryRpcFrame(final String targetShardId, final byte[] frameBytes) throws IOException {
        Objects.requireNonNull(targetShardId, "targetShardId");
        Objects.requireNonNull(frameBytes, "frameBytes");
        return this.transport.sendFrame(targetShardId, frameBytes);
    }

    /** Returns the configured cluster authentication secret for authenticated RPC codecs. */
    public String clusterSecret() {
        return this.config.clusterSecret != null ? this.config.clusterSecret : "";
    }

    public long currentTimeMillis() {
        return this.clockMs.getAsLong();
    }

    /**
     * Encodes and transmits an authenticated {@code 0x21} erasure-coded cold-blob RPC frame
     * to {@code targetShardId} ({@code S-004}, {@code S-005}).
     */
    public boolean sendEcBlobOp(
        final String targetShardId,
        final GoldLeafShardPeerTransport.EcBlobOp op
    ) throws IOException {
        Objects.requireNonNull(targetShardId, "targetShardId");
        Objects.requireNonNull(op, "op");
        final byte[] encoded = GoldLeafShardPeerTransport.encodeEcBlobOp(op, this.config.clusterSecret);
        return this.transport.sendFrame(targetShardId, encoded);
    }

    /**
     * Configures an optional local disk directory for persisting peer-replicated
     * {@code playerdata/<uuid>.dat} backups in NAS-less clusters ({@code goldleaf-ADR-036} §3.7).
     */
    public void setPlayerDataReplicaDir(final java.nio.file.@Nullable Path dir) {
        this.playerDataReplicaDir = dir;
    }

    /**
     * Dispatches NAS-less {@code 0x22} playerdata replication strictly off-tick ({@code S-005}).
     */
    public void replicatePlayerDataBackupAsync(final UUID playerId, final byte[] compressedNbt) {
        if (this.closed.get() || playerId == null || compressedNbt == null || compressedNbt.length == 0) {
            return;
        }
        final byte[] copy = compressedNbt.clone();
        final Executor offTick = this.offTickExecutor;
        if (offTick != null) {
            offTick.execute(() -> replicatePlayerDataBackup(playerId, copy));
        } else {
            replicatePlayerDataBackup(playerId, copy);
        }
    }

    /**
     * Replicates a player's compressed {@code .dat} NBT to up to {@code max(1, replicationFactor - 1)}
     * healthy cluster peers via authenticated {@code 0x22} {@code OP_PUT} ({@code S-004}).
     *
     * @return number of peers to which the backup frame was sent
     */
    public int replicatePlayerDataBackup(final UUID playerId, final byte[] compressedNbt) {
        if (this.closed.get() || playerId == null || compressedNbt == null || compressedNbt.length == 0) {
            return 0;
        }
        if (compressedNbt.length > GoldLeafShardPeerTransport.MAX_PLAYER_DATA_BACKUP_BYTES) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Skipping 0x22 playerdata backup for {} ({} bytes exceeds {} byte UDP cap; configure sharding.storage.shared-playerdata-dir)",
                playerId,
                compressedNbt.length,
                GoldLeafShardPeerTransport.MAX_PLAYER_DATA_BACKUP_BYTES
            );
            return 0;
        }
        final long now = this.clockMs.getAsLong();
        storeLocalPlayerDataBackup(new ReplicatedPlayerDataRecord(playerId, now, compressedNbt));
        final List<String> targets = selectPlayerDataBackupPeers(playerId);
        if (targets.isEmpty()) {
            return 0;
        }
        final var op = new GoldLeafShardPeerTransport.PlayerDataBackupOp(
            GoldLeafShardPeerTransport.PLAYER_DATA_OP_PUT,
            UUID.randomUUID(),
            this.leaseTable.localNodeId(),
            playerId,
            now,
            true,
            now,
            compressedNbt
        );
        try {
            final byte[] encoded = GoldLeafShardPeerTransport.encodePlayerDataBackupOp(op, this.config.clusterSecret);
            int sent = 0;
            for (final String target : targets) {
                if (this.transport.sendFrame(target, encoded)) {
                    sent++;
                }
            }
            return sent;
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed encoding 0x22 playerdata backup for {}: {}", playerId, ex.getMessage());
            return 0;
        }
    }

    /**
     * Fetches the newest replicated {@code playerdata/<uuid>.dat} backup from local replica cache
     * or healthy peers via authenticated {@code 0x22} {@code OP_GET} ({@code goldleaf-ADR-036} §3.7).
     */
    public byte @Nullable [] fetchPlayerDataBackupFromPeers(final UUID playerId, final long timeoutMs) {
        if (this.closed.get() || playerId == null) {
            return null;
        }
        final ReplicatedPlayerDataRecord local = readLocalPlayerDataBackup(playerId);
        final List<String> peers = collectAllHealthyPeerIds();
        if (peers.isEmpty()) {
            return local != null ? local.compressedNbt() : null;
        }
        final long now = this.clockMs.getAsLong();
        final List<Map.Entry<UUID, java.util.concurrent.CompletableFuture<ReplicatedPlayerDataRecord>>> dispatched =
            new ArrayList<>(peers.size());
        for (final String peer : peers) {
            final UUID reqId = UUID.randomUUID();
            final var future = new java.util.concurrent.CompletableFuture<ReplicatedPlayerDataRecord>();
            this.pendingPlayerDataFetches.put(reqId, future);
            final var op = new GoldLeafShardPeerTransport.PlayerDataBackupOp(
                GoldLeafShardPeerTransport.PLAYER_DATA_OP_GET,
                reqId,
                this.leaseTable.localNodeId(),
                playerId,
                0L,
                false,
                now,
                new byte[0]
            );
            try {
                final byte[] encoded = GoldLeafShardPeerTransport.encodePlayerDataBackupOp(op, this.config.clusterSecret);
                if (this.transport.sendFrame(peer, encoded)) {
                    dispatched.add(Map.entry(reqId, future));
                } else {
                    this.pendingPlayerDataFetches.remove(reqId, future);
                }
            } catch (final IOException ex) {
                this.pendingPlayerDataFetches.remove(reqId, future);
            }
        }
        ReplicatedPlayerDataRecord best = local;
        final long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(50L, timeoutMs));
        try {
            for (final var entry : dispatched) {
                final var future = entry.getValue();
                final long remNanos = deadlineNanos - System.nanoTime();
                try {
                    final ReplicatedPlayerDataRecord candidate;
                    if (remNanos <= 0L) {
                        candidate = future.getNow(null);
                    } else {
                        final long remMs = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remNanos));
                        candidate = future.get(remMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                    if (candidate != null && candidate.compressedNbt().length > 0
                        && (best == null || candidate.savedAtMillis() > best.savedAtMillis())) {
                        best = candidate;
                    }
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (final Exception ignored) {
                    // Peer unreachable or timed out; continue checking remaining peers.
                }
            }
        } finally {
            for (final var entry : dispatched) {
                this.pendingPlayerDataFetches.remove(entry.getKey(), entry.getValue());
            }
        }
        if (best != null && (local == null || best.savedAtMillis() > local.savedAtMillis())) {
            storeLocalPlayerDataBackup(best);
        }
        return best != null ? best.compressedNbt() : null;
    }

    public int pendingPlayerDataFetchCount() {
        return this.pendingPlayerDataFetches.size();
    }

    /**
     * Re-replicates locally cached playerdata backups to current healthy peers after a node loss
     * or cluster scale-up ({@code goldleaf-ADR-036} §3.7).
     */
    public int healPlayerDataReplicas() {
        if (this.closed.get()) {
            return 0;
        }
        int replicated = 0;
        for (final ReplicatedPlayerDataRecord rec : this.playerDataBackups.values()) {
            if (replicatePlayerDataBackup(rec.playerId(), rec.compressedNbt()) > 0) {
                replicated++;
            }
        }
        return replicated;
    }

    public @Nullable ReplicatedPlayerDataRecord getLocalPlayerDataBackup(final UUID playerId) {
        return readLocalPlayerDataBackup(playerId);
    }

    private void handleInboundPlayerDataBackupOp(final GoldLeafShardPeerTransport.PlayerDataBackupOp op) {
        if (this.closed.get()) {
            return;
        }
        switch (op.op()) {
            case GoldLeafShardPeerTransport.PLAYER_DATA_OP_PUT -> {
                if (op.payload().length > 0) {
                    storeLocalPlayerDataBackup(new ReplicatedPlayerDataRecord(
                        op.playerId(),
                        op.savedAtMillis(),
                        op.payload()
                    ));
                }
            }
            case GoldLeafShardPeerTransport.PLAYER_DATA_OP_GET -> {
                final ReplicatedPlayerDataRecord local = readLocalPlayerDataBackup(op.playerId());
                final var resp = new GoldLeafShardPeerTransport.PlayerDataBackupOp(
                    GoldLeafShardPeerTransport.PLAYER_DATA_OP_GET_RESP,
                    op.requestId(),
                    this.leaseTable.localNodeId(),
                    op.playerId(),
                    local != null ? local.savedAtMillis() : 0L,
                    local != null,
                    this.clockMs.getAsLong(),
                    local != null ? local.compressedNbt() : new byte[0]
                );
                try {
                    final byte[] encoded = GoldLeafShardPeerTransport.encodePlayerDataBackupOp(resp, this.config.clusterSecret);
                    this.transport.sendFrame(op.originShardId(), encoded);
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-Shard S-004] Failed sending 0x22 GET_RESP to '{}': {}", op.originShardId(), ex.getMessage());
                }
            }
            case GoldLeafShardPeerTransport.PLAYER_DATA_OP_GET_RESP -> {
                final var pending = this.pendingPlayerDataFetches.remove(op.requestId());
                if (pending != null) {
                    pending.complete(op.found() && op.payload().length > 0
                        ? new ReplicatedPlayerDataRecord(op.playerId(), op.savedAtMillis(), op.payload())
                        : null);
                }
            }
            default -> {
            }
        }
    }

    private void storeLocalPlayerDataBackup(final ReplicatedPlayerDataRecord incoming) {
        this.playerDataBackups.compute(incoming.playerId(), (id, existing) -> {
            if (existing != null && existing.savedAtMillis() > incoming.savedAtMillis()) {
                return existing;
            }
            return incoming;
        });
        final java.nio.file.Path dir = this.playerDataReplicaDir;
        if (dir != null) {
            try {
                java.nio.file.Files.createDirectories(dir);
                final java.nio.file.Path target = dir.resolve(incoming.playerId() + ".dat");
                final java.nio.file.Path tmp = dir.resolve(incoming.playerId() + ".dat.tmp");
                java.nio.file.Files.write(tmp, incoming.compressedNbt());
                java.nio.file.Files.move(
                    tmp,
                    target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                );
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-Shard S-004] Failed persisting local playerdata replica for {}: {}", incoming.playerId(), ex.getMessage());
            }
        }
    }

    private @Nullable ReplicatedPlayerDataRecord readLocalPlayerDataBackup(final UUID playerId) {
        final ReplicatedPlayerDataRecord mem = this.playerDataBackups.get(playerId);
        if (mem != null) {
            return mem;
        }
        final java.nio.file.Path dir = this.playerDataReplicaDir;
        if (dir != null) {
            final java.nio.file.Path file = dir.resolve(playerId + ".dat");
            if (java.nio.file.Files.isRegularFile(file)) {
                try {
                    final byte[] bytes = java.nio.file.Files.readAllBytes(file);
                    final long mtime = java.nio.file.Files.getLastModifiedTime(file).toMillis();
                    final var rec = new ReplicatedPlayerDataRecord(playerId, mtime, bytes);
                    this.playerDataBackups.putIfAbsent(playerId, rec);
                    return rec;
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-Shard S-004] Failed reading local playerdata replica for {}: {}", playerId, ex.getMessage());
                }
            }
        }
        return null;
    }

    private List<String> selectPlayerDataBackupPeers(final UUID playerId) {
        final String localId = this.leaseTable.localNodeId();
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final int needed = Math.max(1, placement.replicationFactor - 1);
        final List<ShardPlacementPolicy.ShardCandidate> healthy = collectHealthyPlacementCandidates();
        final List<String> ranked = ShardPlacementPolicy.rankCandidatesForRegion(
            "__playerdata__",
            (int) (playerId.getMostSignificantBits() ^ (playerId.getMostSignificantBits() >>> 32)),
            (int) (playerId.getLeastSignificantBits() ^ (playerId.getLeastSignificantBits() >>> 32)),
            healthy,
            needed + 1
        );
        final List<String> out = new ArrayList<>(needed);
        for (final String candidate : ranked) {
            if (!localId.equals(candidate) && out.size() < needed) {
                out.add(candidate);
            }
        }
        if (out.isEmpty()) {
            for (final String peer : collectAllHealthyPeerIds()) {
                out.add(peer);
                if (out.size() >= needed) {
                    break;
                }
            }
        }
        return out;
    }

    private List<String> collectAllHealthyPeerIds() {
        final String localId = this.leaseTable.localNodeId();
        final Set<String> peers = new java.util.LinkedHashSet<>();
        for (final ShardPlacementPolicy.ShardCandidate sc : collectHealthyPlacementCandidates()) {
            if (!localId.equals(sc.shardId())) {
                peers.add(sc.shardId());
            }
        }
        for (final String peerId : this.transport.peerIds()) {
            if (!localId.equals(peerId) && !this.knownProxyMembers.containsKey(peerId)) {
                peers.add(peerId);
            }
        }
        return new ArrayList<>(peers);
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
     * to all configured peers and join-seed proxies.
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
            final byte[] frame = GoldLeafShardPeerTransport.encodeLeaseSync(lease);
            this.transport.broadcastFrame(frame);
            if (this.config.join != null && !this.config.join.isEmpty()) {
                final java.util.Set<java.net.InetSocketAddress> sentSeeds = new java.util.HashSet<>();
                for (final String seed : this.config.join) {
                    final java.net.InetSocketAddress seedAddr = parseHostPortSilent(seed);
                    if (seedAddr != null
                        && !this.transport.hasPeerAddress(seedAddr)
                        && sentSeeds.add(seedAddr)) {
                        this.transport.sendFrameToAddress(seedAddr, frame);
                    }
                }
            }
        }
        return lease;
    }

    /**
     * Returns a sorted, non-blocking snapshot of known remote peer shard IDs (excluding this
     * shard and proxy endpoints) for diagnostics and command tab-completion ({@code S-005}).
     */
    public List<String> knownPeerShardIds() {
        final String localId = this.leaseTable.localNodeId();
        final java.util.TreeSet<String> peers = new java.util.TreeSet<>();
        for (final String id : this.peerHeartbeats.keySet()) {
            if (id != null && !id.isBlank() && !localId.equals(id)) {
                peers.add(id);
            }
        }
        for (final String id : this.knownShardMembers.keySet()) {
            if (id != null && !id.isBlank() && !localId.equals(id)) {
                peers.add(id);
            }
        }
        for (final String id : this.transport.peerIds()) {
            if (id != null && !id.isBlank() && !localId.equals(id)
                && !id.startsWith("proxy:")
                && !this.knownProxyMembers.containsKey(id)) {
                peers.add(id);
            }
        }
        return List.copyOf(peers);
    }

    /**
     * Automatically claims unleased sections and renews expiring local leases for active resident
     * player sections, locally assigned {@code static-territories}, and already-owned local
     * leases ({@code goldleaf-ADR-036} §3.2/§3.6, {@code S-004}, {@code S-005}).
     *
     * <p>Never claims or renews while {@link #isDraining()} is {@code true}, and never steals a
     * section that currently has an active remote lease.</p>
     *
     * @param residentSections currently occupied local player sections (may be null or empty)
     * @return number of leases newly claimed or renewed
     */
    public int ensureAndRenewLocalLeases(
        final java.util.@Nullable Collection<GoldLeafShardLeaseTable.SectionKey> residentSections
    ) {
        if (this.closed.get() || this.draining.get()) {
            return 0;
        }
        final String localId = this.leaseTable.localNodeId();
        final long now = this.clockMs.getAsLong();
        final long renewThresholdMs = Math.max(1_000L, this.config.leaseTtlMs / 2L);
        final java.util.LinkedHashSet<GoldLeafShardLeaseTable.SectionKey> targets = new java.util.LinkedHashSet<>();

        if (residentSections != null) {
            for (final GoldLeafShardLeaseTable.SectionKey key : residentSections) {
                if (key != null && !key.worldId().isBlank()) {
                    targets.add(key);
                }
            }
        }

        // Expand locally assigned static-territories (32x32 regions -> 2x2 16-chunk sections).
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        if (placement.staticTerritories != null) {
            for (final GoldLeafConfig.Sharding.Placement.StaticTerritory territory : placement.staticTerritories) {
                if (territory == null || !localId.equals(territory.primaryShard)
                    || territory.world == null || territory.world.isBlank()) {
                    continue;
                }
                final int minRx = Math.min(territory.minRegionX, territory.maxRegionX);
                final int maxRx = Math.max(territory.minRegionX, territory.maxRegionX);
                final int minRz = Math.min(territory.minRegionZ, territory.maxRegionZ);
                final int maxRz = Math.max(territory.minRegionZ, territory.maxRegionZ);
                // Guard against accidentally huge ranges on off-tick sweep (max 64 regions per territory).
                final long area = (long) (maxRx - minRx + 1) * (long) (maxRz - minRz + 1);
                if (area <= 0L || area > 64L) {
                    continue;
                }
                for (int rx = minRx; rx <= maxRx; rx++) {
                    for (int rz = minRz; rz <= maxRz; rz++) {
                        final int baseSx = rx << 1;
                        final int baseSz = rz << 1;
                        targets.add(new GoldLeafShardLeaseTable.SectionKey(territory.world, baseSx, baseSz));
                        targets.add(new GoldLeafShardLeaseTable.SectionKey(territory.world, baseSx + 1, baseSz));
                        targets.add(new GoldLeafShardLeaseTable.SectionKey(territory.world, baseSx, baseSz + 1));
                        targets.add(new GoldLeafShardLeaseTable.SectionKey(territory.world, baseSx + 1, baseSz + 1));
                    }
                }
            }
        }

        // Also keep already-owned local leases (e.g. received via 0x20 cutover or failover) renewed.
        for (final RegionShardFence.RegionLeaseRecord owned : this.leaseTable.listLocalLeases()) {
            targets.add(new GoldLeafShardLeaseTable.SectionKey(owned.worldName(), owned.sectionX(), owned.sectionZ()));
        }

        int claimedOrRenewed = 0;
        for (final GoldLeafShardLeaseTable.SectionKey target : targets) {
            final RegionShardFence.RegionLeaseRecord active = this.leaseTable.getActiveLease(
                target.worldId(), target.sectionX(), target.sectionZ()
            );
            if (active != null && !localId.equals(active.ownerShardId())) {
                // Active remote lease: never steal (S-004).
                continue;
            }
            if (active == null || (active.expiresAtMillis() > 0L && (active.expiresAtMillis() - now) <= renewThresholdMs)) {
                if (claimLocalSectionLease(target.worldId(), target.sectionX(), target.sectionZ()) != null) {
                    claimedOrRenewed++;
                }
            }
        }
        return claimedOrRenewed;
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
        this.localVoxelMutationSeq.incrementAndGet();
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
        this.pendingOutboundHandoffsSinceHeartbeat
            .computeIfAbsent(targetShardId, ignored -> new AtomicInteger())
            .incrementAndGet();
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final int shift = effectiveRegionChunkShift();
        this.sectionLastHandoffMs.put(
            new GoldLeafShardLeaseTable.SectionKey(worldId, targetChunkX >> shift, targetChunkZ >> shift),
            now
        );
        final GoldLeafShardPeerTransport.PlayerHandoff handoff = new GoldLeafShardPeerTransport.PlayerHandoff(
            worldId,
            playerId,
            this.leaseTable.localNodeId(),
            targetShardId,
            targetChunkX,
            targetChunkZ
        );
        dispatchOrDeferPlayerHandoffFrame(
            playerId,
            targetShardId,
            GoldLeafShardPeerTransport.encodePlayerHandoff(handoff),
            now
        );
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
    public RegionMigrationHook.TeleportRouteOverride resolveCrowdOffloadTeleportTarget(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final int destChunkX,
        final int destChunkZ
    ) {
        if (this.closed.get() || playerId == null) {
            return RegionMigrationHook.TeleportRouteOverride.NONE;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final int shift = effectiveRegionChunkShift();
        final int sectionX = destChunkX >> shift;
        final int sectionZ = destChunkZ >> shift;
        final long now = this.clockMs.getAsLong();
        final GoldLeafShardPeerTransport.CrowdOffloadSync roster =
            this.crowdOffloadCoordinator.getActiveRoster(worldId, sectionX, sectionZ, now);
        if (roster == null || roster.offloadShardIds().isEmpty()) {
            return RegionMigrationHook.TeleportRouteOverride.NONE;
        }
        final GoldLeafShardLeaseTable.RegionLeaseRecord activeLease =
            this.leaseTable.getActiveLease(worldId, sectionX, sectionZ);
        if (activeLease == null
            || !activeLease.ownerShardId().equals(roster.primaryShardId())
            || activeLease.leaseEpoch() != roster.leaseEpoch()) {
            return RegionMigrationHook.TeleportRouteOverride.NONE;
        }

        final String localId = this.leaseTable.localNodeId();
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final int softPlayerCap = Math.max(1, placement.softPlayerCap);
        final double msptSoftCeiling = placement.msptSoftCeiling > 0.0D ? placement.msptSoftCeiling : 40.0D;
        final long maxHeartbeatAgeMs =
            Math.max(1L, placement.heartbeatIntervalMs) * Math.max(1, placement.heartbeatMissThreshold);
        final PlayerProxyBinding binding = this.playerProxyBindings.get(playerId);
        final String preferredLocale = normalizeLocaleGroup(
            binding != null ? binding.localeGroup() : this.config.localeGroup
        );
        final int maxPlayersPerOffload = Math.max(1, roster.maxPlayersPerOffload());
        final String primaryId = roster.primaryShardId();

        // Case 1: Local shard is an active 0x1E offload member for this section.
        // Keep teleports local while healthy & unsaturated instead of bouncing back to the primary.
        if (!localId.equals(primaryId) && roster.offloadShardIds().contains(localId)) {
            final boolean localUnsaturated = !this.draining.get()
                && this.lastLocalActivePlayers < maxPlayersPerOffload
                && this.lastLocalMsptMean < msptSoftCeiling;
            if (localUnsaturated) {
                return RegionMigrationHook.TeleportRouteOverride.KEEP_LOCAL;
            }
            final List<String> spillCandidates = new ArrayList<>(roster.offloadShardIds().size() + 1);
            spillCandidates.add(primaryId);
            for (final String offloadId : roster.offloadShardIds()) {
                if (!localId.equals(offloadId) && !primaryId.equals(offloadId)) {
                    spillCandidates.add(offloadId);
                }
            }
            final String spillTarget = this.selectBestCrowdOffloadPeer(
                spillCandidates,
                localId,
                preferredLocale,
                maxPlayersPerOffload,
                false,
                Integer.MAX_VALUE,
                now,
                maxHeartbeatAgeMs
            );
            return spillTarget != null
                ? RegionMigrationHook.TeleportRouteOverride.routeRemote(spillTarget)
                : RegionMigrationHook.TeleportRouteOverride.KEEP_LOCAL;
        }

        // Case 2: Local shard is the primary lease owner with an active 0x1E offload roster.
        if (localId.equals(primaryId)) {
            final boolean primaryHealthyAndUnsaturated = !this.draining.get()
                && this.lastLocalActivePlayers < softPlayerCap
                && this.lastLocalMsptMean < msptSoftCeiling;
            final String offloadTarget = this.selectBestCrowdOffloadPeer(
                roster.offloadShardIds(),
                localId,
                preferredLocale,
                maxPlayersPerOffload,
                primaryHealthyAndUnsaturated,
                Math.max(0, this.lastLocalActivePlayers),
                now,
                maxHeartbeatAgeMs
            );
            return offloadTarget != null
                ? RegionMigrationHook.TeleportRouteOverride.routeRemote(offloadTarget)
                : RegionMigrationHook.TeleportRouteOverride.KEEP_LOCAL;
        }

        // Case 3: Local shard is neither primary nor an offload member (e.g., wilderness -> /spawn).
        final PeerShardHealth primaryHealth = this.peerHeartbeats.get(primaryId);
        final int primaryEffectivePlayers = this.effectivePeerPlayerCount(primaryId, primaryHealth);
        final double primaryMspt = primaryHealth != null
            ? primaryHealth.heartbeat().msptMeanMicros() / 1_000.0D
            : 0.0D;
        final boolean primaryHealthyAndUnsaturated = !this.isCrowdOffloadPeerUnavailable(primaryId, now, maxHeartbeatAgeMs)
            && primaryEffectivePlayers < softPlayerCap
            && primaryMspt < msptSoftCeiling;
        final String offloadTarget = this.selectBestCrowdOffloadPeer(
            roster.offloadShardIds(),
            localId,
            preferredLocale,
            maxPlayersPerOffload,
            primaryHealthyAndUnsaturated,
            primaryEffectivePlayers,
            now,
            maxHeartbeatAgeMs
        );
        return offloadTarget != null
            ? RegionMigrationHook.TeleportRouteOverride.routeRemote(offloadTarget)
            : RegionMigrationHook.TeleportRouteOverride.NONE;
    }

    private boolean isCrowdOffloadPeerUnavailable(
        final String peerId,
        final long now,
        final long maxHeartbeatAgeMs
    ) {
        if (peerId == null || peerId.isBlank() || this.isProxyPeerId(peerId)) {
            return true;
        }
        final GoldLeafShardPeerTransport.ShardMemberRecord member = this.knownShardMembers.get(peerId);
        if (member != null && member.state() != GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE) {
            return true;
        }
        final PeerShardHealth health = this.peerHeartbeats.get(peerId);
        return health != null
            && (health.heartbeat().isDraining() || (now - health.receivedAtMs()) > maxHeartbeatAgeMs);
    }

    private int effectivePeerPlayerCount(
        final String peerId,
        final @Nullable PeerShardHealth health
    ) {
        final int hbPlayers = health != null ? Math.max(0, health.heartbeat().activePlayers()) : 0;
        final AtomicInteger pending = this.pendingOutboundHandoffsSinceHeartbeat.get(peerId);
        final int pendingCount = pending != null ? Math.max(0, pending.get()) : 0;
        return hbPlayers + pendingCount;
    }

    private @Nullable String selectBestCrowdOffloadPeer(
        final List<String> candidateShardIds,
        final String localId,
        final String preferredLocale,
        final int maxPlayersPerOffload,
        final boolean ownerHealthyAndUnsaturated,
        final int ownerEffectivePlayers,
        final long now,
        final long maxHeartbeatAgeMs
    ) {
        final boolean hasLocalePref = !"global".equals(preferredLocale);
        String bestSamePop = null;
        double bestSamePopHeadroom = Double.NEGATIVE_INFINITY;
        int bestSamePopPlayers = Integer.MAX_VALUE;
        String bestGlobal = null;
        double bestGlobalHeadroom = Double.NEGATIVE_INFINITY;
        int bestGlobalPlayers = Integer.MAX_VALUE;

        for (final String shardId : candidateShardIds) {
            if (shardId == null || shardId.isBlank() || localId.equals(shardId)) {
                continue;
            }
            if (this.isCrowdOffloadPeerUnavailable(shardId, now, maxHeartbeatAgeMs)) {
                continue;
            }
            final PeerShardHealth health = this.peerHeartbeats.get(shardId);
            final int players = this.effectivePeerPlayerCount(shardId, health);
            if (players >= maxPlayersPerOffload) {
                continue;
            }
            if (ownerHealthyAndUnsaturated && players >= ownerEffectivePlayers) {
                continue;
            }
            final double mspt = health != null ? health.heartbeat().msptMeanMicros() / 1_000.0D : 0.0D;
            final int weightMilli = health != null
                ? Math.max(1, health.heartbeat().capacityWeightMilli())
                : ShardPlacementPolicy.DEFAULT_CAPACITY_WEIGHT_MILLI;
            final double headroom = ((maxPlayersPerOffload - players) * (weightMilli / 1_000.0D))
                - (mspt * 0.25D);
            final String shardLocale = health != null
                ? normalizeLocaleGroup(health.heartbeat().localeGroup())
                : "global";
            if (hasLocalePref && preferredLocale.equals(shardLocale) && headroom > bestSamePopHeadroom) {
                bestSamePopHeadroom = headroom;
                bestSamePop = shardId;
                bestSamePopPlayers = players;
            }
            if (headroom > bestGlobalHeadroom) {
                bestGlobalHeadroom = headroom;
                bestGlobal = shardId;
                bestGlobalPlayers = players;
            }
        }
        if (bestSamePop != null && bestGlobal != null && !bestSamePop.equals(bestGlobal)) {
            final int halfCap = Math.max(1, maxPlayersPerOffload / 2);
            if (bestSamePopPlayers >= halfCap && (bestSamePopPlayers - bestGlobalPlayers) >= 24) {
                return bestGlobal;
            }
        }
        return bestSamePop != null ? bestSamePop : bestGlobal;
    }

    @Override
    public @Nullable String resolvePreRoutedRemoteShard(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final int destChunkX,
        final int destChunkZ
    ) {
        if (this.closed.get() || playerId == null) {
            return null;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final int shift = effectiveRegionChunkShift();
        final int sectionX = destChunkX >> shift;
        final int sectionZ = destChunkZ >> shift;
        // Only pre-route genuinely unleased sections (existing remote leases are handled by RegionShardFence).
        if (this.leaseTable.getActiveLease(worldId, sectionX, sectionZ) != null) {
            return null;
        }
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final ShardPlacementPolicy.PolicyMode mode = ShardPlacementPolicy.PolicyMode.parse(placement.policy);
        if (mode == ShardPlacementPolicy.PolicyMode.NONE) {
            return null;
        }
        final int regionX = destChunkX >> 5;
        final int regionZ = destChunkZ >> 5;
        // Preserve 32x32 .lca region affinity when another section of the same region is already leased.
        if (resolveActivePrimaryOwnerForRegion(worldId, regionX, regionZ) != null) {
            return null;
        }
        final String localId = this.leaseTable.localNodeId();
        final List<ShardPlacementPolicy.StaticTerritory> territories = toPolicyStaticTerritories(placement);
        final List<ShardPlacementPolicy.ShardCandidate> allHealthy = this.collectHealthyPlacementCandidates();
        final Set<String> healthyIds = new HashSet<>(allHealthy.size() * 2);
        for (final ShardPlacementPolicy.ShardCandidate candidate : allHealthy) {
            if (candidate.active()) {
                healthyIds.add(candidate.shardId());
            }
        }
        for (final ShardPlacementPolicy.StaticTerritory territory : territories) {
            if (territory.matches(worldId, regionX, regionZ)) {
                final String target = territory.primaryShardId();
                if (localId.equals(target)) {
                    return null;
                }
                if (healthyIds.contains(target)) {
                    return target;
                }
                if (mode == ShardPlacementPolicy.PolicyMode.STATIC) {
                    return null;
                }
                break;
            }
        }
        if (mode == ShardPlacementPolicy.PolicyMode.STATIC) {
            return null;
        }
        // For E-HRW pre-routing, restrict remote candidates to confirmed shard peers (0x1D heartbeat
        // or 0x1F shard membership) so static proxy/controller entries in sharding.peers are never targeted.
        final List<ShardPlacementPolicy.ShardCandidate> verifiedShards = new ArrayList<>(allHealthy.size());
        for (final ShardPlacementPolicy.ShardCandidate candidate : allHealthy) {
            final String id = candidate.shardId();
            if (localId.equals(id)
                || this.peerHeartbeats.containsKey(id)
                || this.knownShardMembers.containsKey(id)) {
                verifiedShards.add(candidate);
            }
        }
        if (verifiedShards.size() <= 1) {
            return null;
        }
        final PlayerProxyBinding binding = this.playerProxyBindings.get(playerId);
        final String requestingLocale = binding != null ? binding.localeGroup() : this.config.localeGroup;
        final String selected = ShardPlacementPolicy.selectPrimaryForRegion(
            worldId,
            regionX,
            regionZ,
            requestingLocale,
            null,
            verifiedShards,
            List.of(),
            Math.max(1, placement.softPlayerCap),
            placement.msptSoftCeiling > 0.0D ? placement.msptSoftCeiling : 40.0D
        );
        return (selected == null || selected.isBlank() || localId.equals(selected)) ? null : selected;
    }

    @Override
    public boolean isPlayerHandoffInFlight(final UUID playerId) {
        return this.isPlayerInHandoff(playerId);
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
        if (this.isPlayerInHandoff(playerId)) {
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
            this.latestOutboundTransferByPlayer.put(playerId, new OutboundTransferRef(targetShardId, transferId));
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
            this.latestOutboundTransferByPlayer.remove(playerId, new OutboundTransferRef(targetShardId, transferId));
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
        for (final var entry : this.deferredHandoffsByTransferId.entrySet()) {
            final DeferredPlayerHandoff deferred = entry.getValue();
            if (now >= deferred.deadlineMs()
                && this.deferredHandoffsByTransferId.remove(entry.getKey(), deferred)) {
                this.latestOutboundTransferByPlayer.remove(
                    deferred.playerId(),
                    new OutboundTransferRef(deferred.targetShardId(), entry.getKey())
                );
                deliverPlayerHandoffFrame(deferred.playerId(), deferred.targetShardId(), deferred.frame());
                this.playerHandoffsEmitted.incrementAndGet();
            }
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

    /**
     * Non-destructive check indicating whether an unexpired inbound {@code 0x15} player-state
     * snapshot is already buffered for {@code playerId} (used to avoid redundant {@code 0x22}
     * pre-login peer fetches during seamless handoffs).
     */
    public boolean hasPendingPlayerState(final UUID playerId) {
        if (this.closed.get() || playerId == null) {
            return false;
        }
        final StoredPendingPlayerState entry = this.pendingInboundPlayerStates.get(playerId);
        return entry != null && this.clockMs.getAsLong() < entry.expiresAtMs();
    }

    @Override
    public int consumePendingClientEntityId(final UUID playerId) {
        if (this.closed.get() || playerId == null) {
            return GoldLeafProxyTagCodec.NO_ORIGIN_ENTITY_ID;
        }
        final StoredPendingClientEntityId entry = this.pendingProxyTagEntityIds.remove(playerId);
        if (entry == null || this.clockMs.getAsLong() >= entry.expiresAtMs() || entry.entityId() <= 0) {
            return GoldLeafProxyTagCodec.NO_ORIGIN_ENTITY_ID;
        }
        return entry.entityId();
    }

    @Override
    public boolean hasPendingCrossShardHandoff(final UUID playerId) {
        if (this.closed.get() || playerId == null) {
            return false;
        }
        final long now = this.clockMs.getAsLong();
        final StoredPendingHandoff handoff = this.pendingInboundHandoffs.get(playerId);
        if (handoff != null && now < handoff.expiresAtMs()) {
            return true;
        }
        final StoredPendingPlayerState state = this.pendingInboundPlayerStates.get(playerId);
        if (state != null && now < state.expiresAtMs()) {
            return true;
        }
        final StoredPendingClientEntityId proxyEntity = this.pendingProxyTagEntityIds.get(playerId);
        return proxyEntity != null && now < proxyEntity.expiresAtMs() && proxyEntity.entityId() > 0;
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
            final boolean authRequired = this.config.clusterSecret != null && !this.config.clusterSecret.isBlank();
            byte[] effectiveFrame = frameBytes;
            byte frameType = GoldLeafShardPeerTransport.peekFrameType(effectiveFrame);
            if (frameType == GoldLeafShardPeerTransport.FRAME_AUTHENTICATED_ENVELOPE) {
                effectiveFrame = GoldLeafShardPeerTransport.unwrapPeerFrame(effectiveFrame, this.config.clusterSecret);
                frameType = GoldLeafShardPeerTransport.peekFrameType(effectiveFrame);
            } else if (authRequired && GoldLeafShardPeerTransport.requiresOuterAuthEnvelope(frameType)) {
                this.malformedFramesRejected.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] Rejected unauthenticated LSHD frame 0x{} from '{}' while cluster-secret is configured",
                    Integer.toHexString(frameType & 0xFF),
                    fromShardId
                );
                return;
            }
            if (!dispatchVerifiedInboundFrame(fromShardId, frameType, effectiveFrame)) {
                return;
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

    private boolean dispatchVerifiedInboundFrame(
        final String fromShardId,
        final byte frameType,
        final byte[] frameBytes
    ) throws IOException {
        switch (frameType) {
                case LshdRemoteShardRpcClient.FRAME_TIER4_CHUNK_PROBE_REQ -> handleTier4ProbeRequest(fromShardId, frameBytes);
                case LshdRemoteShardRpcClient.FRAME_TIER4_CHUNK_PROBE_RESP -> {
                    final LshdRemoteShardRpcClient rpc = this.attachedRpcClient;
                    if (rpc != null) {
                        rpc.onResponseFrameReceived(frameBytes);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_HALO_VOXEL_BATCH -> {
                    if (GoldLeafShardPeerTransport.isHaloVoxelBatchV11(frameBytes)) {
                        final var batchV11 = GoldLeafShardPeerTransport.decodeHaloVoxelBatchV11(frameBytes);
                        final var listenerV11 = this.haloBatchV11Listener;
                        if (listenerV11 != null) {
                            listenerV11.accept(batchV11);
                        }
                    } else {
                        final var batch = GoldLeafShardPeerTransport.decodeHaloVoxelBatch(frameBytes);
                        final var listener = this.haloBatchListener;
                        if (listener != null) {
                            listener.accept(batch);
                        }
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
                            this.pendingInboundPlayerStates.compute(fragment.playerId(), (ignored, existing) -> {
                                if (existing != null
                                    && now < existing.expiresAtMs()
                                    && existing.sourceShardId().equals(fragment.sourceShardId())
                                    && fragment.transferId() <= existing.transferId()) {
                                    return existing;
                                }
                                return new StoredPendingPlayerState(
                                    fragment.sourceShardId(),
                                    fragment.transferId(),
                                    completePayload,
                                    now + PENDING_HANDOFF_TTL_MS
                                );
                            });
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
                            this.notifyInboundTransferPlayerSnapshotReceived(fragment.sourceShardId());
                        }
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_PLAYER_STATE_ACK -> {
                    final var ack = GoldLeafShardPeerTransport.decodePlayerStateAck(frameBytes);
                    if (this.unackedOutboundTransfers.remove(ack.transferId()) != null) {
                        this.playerStateAcksReceived.increment();
                    }
                    final DeferredPlayerHandoff deferred = this.deferredHandoffsByTransferId.remove(ack.transferId());
                    if (deferred != null) {
                        this.latestOutboundTransferByPlayer.remove(
                            deferred.playerId(),
                            new OutboundTransferRef(deferred.targetShardId(), ack.transferId())
                        );
                        deliverPlayerHandoffFrame(deferred.playerId(), deferred.targetShardId(), deferred.frame());
                        this.playerHandoffsEmitted.incrementAndGet();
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
                    if (GoldLeafShardPeerTransport.isPlayerKinematicBatchV11(frameBytes)) {
                        final var batchV11 = GoldLeafShardPeerTransport.decodeQuantizedKinematicBatchV11(frameBytes);
                        if (!this.leaseTable.localNodeId().equals(batchV11.originShardId())) {
                            handleInboundQuantizedKinematicsV11(batchV11);
                        }
                    } else {
                        final var batch = GoldLeafShardPeerTransport.decodePlayerKinematicBatch(frameBytes);
                        if (!this.leaseTable.localNodeId().equals(batch.originShardId())) {
                            final var listener = this.playerKinematicsListener;
                            if (listener != null) {
                                listener.accept(batch);
                            }
                        }
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_SHARD_HEARTBEAT_LOAD -> {
                    final var hb = GoldLeafShardPeerTransport.decodeShardHeartbeatLoad(
                        frameBytes,
                        this.config.clusterSecret
                    );
                    handleInboundShardHeartbeat(hb);
                }
                case GoldLeafShardPeerTransport.FRAME_CROWD_OFFLOAD_SYNC -> {
                    final var sync = GoldLeafShardPeerTransport.decodeCrowdOffloadSync(
                        frameBytes,
                        this.config.clusterSecret
                    );
                    handleInboundCrowdOffloadSync(sync);
                }
                case GoldLeafShardPeerTransport.FRAME_CLUSTER_MEMBERSHIP_SYNC -> {
                    final var sync = GoldLeafShardPeerTransport.decodeClusterMembershipSync(
                        frameBytes,
                        this.config.clusterSecret
                    );
                    handleInboundClusterMembershipSync(sync);
                }
                case GoldLeafShardPeerTransport.FRAME_LEASE_TRANSFER_CTRL -> {
                    final var ctrl = GoldLeafShardPeerTransport.decodeLeaseTransferCtrl(
                        frameBytes,
                        this.config.clusterSecret
                    );
                    handleInboundLeaseTransferCtrl(ctrl);
                }
                case GoldLeafShardPeerTransport.FRAME_EC_BLOB_OP -> {
                    final var ecOp = GoldLeafShardPeerTransport.decodeEcBlobOp(
                        frameBytes,
                        this.config.clusterSecret
                    );
                    final long skewMs = Math.abs(this.clockMs.getAsLong() - ecOp.timestampMillis());
                    if (skewMs > Math.max(1_000L, this.config.clockSkewMaxMs)) {
                        this.malformedFramesRejected.incrementAndGet();
                        LOGGER.warn(
                            "[GoldLeaf-Shard S-004] Rejected 0x21 EC blob op from '{}' due to clock skew {} ms",
                            ecOp.originShardId(),
                            skewMs
                        );
                        return false;
                    }
                    final var listener = this.ecBlobOpListener;
                    if (listener != null) {
                        final Executor offTick = this.offTickExecutor;
                        if (offTick != null) {
                            offTick.execute(() -> listener.accept(ecOp));
                        } else {
                            listener.accept(ecOp);
                        }
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_PLAYER_DATA_BACKUP -> {
                    final var pdOp = GoldLeafShardPeerTransport.decodePlayerDataBackupOp(
                        frameBytes,
                        this.config.clusterSecret
                    );
                    final long skewMs = Math.abs(this.clockMs.getAsLong() - pdOp.timestampMillis());
                    if (skewMs > Math.max(1_000L, this.config.clockSkewMaxMs)) {
                        this.malformedFramesRejected.incrementAndGet();
                        LOGGER.warn(
                            "[GoldLeaf-Shard S-004] Rejected 0x22 playerdata backup op from '{}' due to clock skew {} ms",
                            pdOp.originShardId(),
                            skewMs
                        );
                        return false;
                    }
                    final Executor offTick = this.offTickExecutor;
                    if (offTick != null) {
                        offTick.execute(() -> handleInboundPlayerDataBackupOp(pdOp));
                    } else {
                        handleInboundPlayerDataBackupOp(pdOp);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_WORLD_CLOCK_SYNC -> {
                    final var clockSync = GoldLeafShardPeerTransport.decodeWorldClockSync(
                        frameBytes,
                        this.config.clusterSecret
                    );
                    final long skewMs = Math.abs(this.clockMs.getAsLong() - clockSync.timestampMillis());
                    if (skewMs > Math.max(1_000L, this.config.clockSkewMaxMs)) {
                        this.malformedFramesRejected.incrementAndGet();
                        LOGGER.warn(
                            "[GoldLeaf-Shard S-004] Rejected 0x23 world clock sync from '{}' due to clock skew {} ms",
                            clockSync.leaderNodeId(),
                            skewMs
                        );
                        return false;
                    }
                    final String localGroup = (this.config.serverGroup != null && !this.config.serverGroup.isBlank())
                        ? this.config.serverGroup.trim().toLowerCase(java.util.Locale.ROOT)
                        : "default";
                    if (this.leaseTable.localNodeId().equals(clockSync.leaderNodeId())
                        || !localGroup.equals(clockSync.serverGroup())) {
                        return false;
                    }
                    final var listener = this.worldClockSyncListener;
                    if (listener != null) {
                        listener.accept(clockSync);
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC -> {
                    final var listener = this.historyQueryRpcListener;
                    if (listener != null) {
                        final byte[] copy = frameBytes.clone();
                        final Executor offTick = this.offTickExecutor;
                        if (offTick != null) {
                            offTick.execute(() -> listener.accept(fromShardId, copy));
                        } else {
                            listener.accept(fromShardId, copy);
                        }
                    }
                }
                case GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC -> {
                    final var listener = this.historyApplyRpcListener;
                    if (listener != null) {
                        final byte[] copy = frameBytes.clone();
                        final Executor offTick = this.offTickExecutor;
                        if (offTick != null) {
                            offTick.execute(() -> listener.accept(fromShardId, copy));
                        } else {
                            listener.accept(fromShardId, copy);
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
                    return false;
                }
            }
            return true;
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

    public long playerHandoffsUnicast() {
        return this.playerHandoffsUnicast.get();
    }

    GoldLeafConfig.Sharding shardingConfig() {
        return this.config;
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

    public long heartbeatsBroadcast() {
        return this.heartbeatsBroadcast.sum();
    }

    public long heartbeatsReceived() {
        return this.heartbeatsReceived.sum();
    }

    public long leaseTransfersCompleted() {
        return this.leaseTransfersCompleted.sum();
    }

    public long leaseTransfersAborted() {
        return this.leaseTransfersAborted.sum();
    }

    // =========================================================================
    // Warm Reboot: 0x1D Heartbeats, 0x20 Pre-Warm Atomic Cutover & Drain (ADR-036)
    // =========================================================================

    public boolean isDraining() {
        return this.draining.get();
    }

    /**
     * Updates this shard's {@code DRAINING} flag and immediately broadcasts an authenticated
     * {@code 0x1D} heartbeat so peers and {@code QuicksilverShardRouter} stop routing new logins
     * or handoffs to this shard ({@code goldleaf-ADR-036} §3.8.2).
     */
    public void setDraining(final boolean draining) {
        final boolean changed = this.draining.getAndSet(draining) != draining;
        if (changed && !this.closed.get()) {
            this.broadcastHeartbeat(0, 0, 0, 0L);
        }
    }

    /**
     * Broadcasts an authenticated {@code 0x1D} ({@code FRAME_SHARD_HEARTBEAT_LOAD}) frame off-tick
     * to all configured peers and proxies ({@code goldleaf-ADR-036} §3.1.3, A.1.2, {@code S-005}).
     */
    public int broadcastHeartbeat(
        final int msptMeanMicros,
        final int msptP95Micros,
        final int activePlayers,
        final long nvmeFreeMb
    ) {
        if (this.closed.get()) {
            return 0;
        }
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        this.lastLocalMsptMean = Math.max(0, msptMeanMicros) / 1_000.0D;
        this.lastLocalActivePlayers = Math.max(0, activePlayers);
        this.lastLocalNvmeFreeMb = Math.max(0L, nvmeFreeMb);
        final String mcHost = (this.config.mcAdvertiseHost != null && !this.config.mcAdvertiseHost.isBlank())
            ? this.config.mcAdvertiseHost
            : this.config.bindHost;
        final int mcPort;
        if (this.config.mcAdvertisePort > 0) {
            mcPort = this.config.mcAdvertisePort;
        } else {
            final net.minecraft.server.MinecraftServer liveServer = net.minecraft.server.MinecraftServer.getServer();
            if (liveServer != null) {
                final int livePort = liveServer.getPort();
                if (livePort <= 0) {
                    return 0;
                }
                mcPort = livePort;
            } else {
                mcPort = 25_565;
            }
        }
        final String lshdHost = (this.config.lshdAdvertiseHost != null && !this.config.lshdAdvertiseHost.isBlank())
            ? this.config.lshdAdvertiseHost
            : this.config.bindHost;
        try {
            final int boundPort = this.transport.boundPort();
            final int lshdPort = this.config.lshdAdvertisePort > 0
                ? this.config.lshdAdvertisePort
                : (boundPort > 0 ? boundPort : Math.max(1, this.config.bindPort));
            final int nodeFlags = this.draining.get() ? GoldLeafShardPeerTransport.NODE_FLAG_DRAINING : 0;
            final long nowMs = this.clockMs.getAsLong();
            final long frameSeq = this.heartbeatFrameSeq.updateAndGet(prev -> Math.max(prev + 1L, nowMs));
            final var hb = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                this.leaseTable.localNodeId(),
                this.config.localeGroup != null && !this.config.localeGroup.isBlank()
                    ? this.config.localeGroup.toLowerCase(Locale.ROOT)
                    : "global",
                mcHost,
                mcPort,
                lshdHost,
                lshdPort,
                this.membershipEpoch.get(),
                frameSeq,
                Math.max(0, msptMeanMicros),
                Math.max(0, msptP95Micros),
                Math.max(0, activePlayers),
                this.leaseTable.listLocalLeases().size(),
                Math.max(0L, nvmeFreeMb),
                this.resolveLocalCapacityWeightMilli(Math.max(0L, nvmeFreeMb)),
                Math.max(1, placement.softPlayerCap),
                Math.max(1, (int) Math.round(placement.msptSoftCeiling * 1_000.0D)),
                nodeFlags,
                nowMs,
                this.config.serverGroup != null && !this.config.serverGroup.isBlank()
                    ? this.config.serverGroup.trim().toLowerCase(Locale.ROOT)
                    : "default"
            );
            final byte[] frame = GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hb, this.config.clusterSecret);
            int sent = this.transport.broadcastFrame(frame);
            if (this.config.join != null && !this.config.join.isEmpty()) {
                final java.util.Set<java.net.InetSocketAddress> sentSeeds = new java.util.HashSet<>();
                for (final String seed : this.config.join) {
                    final java.net.InetSocketAddress seedAddr = parseHostPortSilent(seed);
                    if (seedAddr != null
                        && !this.transport.hasPeerAddress(seedAddr)
                        && sentSeeds.add(seedAddr)
                        && this.transport.sendFrameToAddress(seedAddr, frame)) {
                        sent++;
                    }
                }
            }
            if (sent > 0) {
                this.heartbeatsBroadcast.increment();
            }
            return sent;
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to encode 0x1D shard heartbeat: {}", ex.getMessage());
            return 0;
        }
    }

    public @Nullable PeerShardHealth getPeerHeartbeat(final String peerShardId) {
        if (peerShardId == null || peerShardId.isBlank()) {
            return null;
        }
        return this.peerHeartbeats.get(peerShardId);
    }

    /**
     * Selects the healthiest non-draining peer shard for warm-reboot drain. If
     * {@code preferredTargetShardId} is specified, validates that it is non-local and not marked
     * {@code DRAINING} or expired.
     */
    public @Nullable String selectHealthiestDrainTarget(final @Nullable String preferredTargetShardId) {
        final long now = this.clockMs.getAsLong();
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final long maxAgeMs = Math.max(1L, placement.heartbeatIntervalMs) * Math.max(1, placement.heartbeatMissThreshold);
        final String localId = this.leaseTable.localNodeId();

        if (preferredTargetShardId != null && !preferredTargetShardId.isBlank()) {
            if (localId.equals(preferredTargetShardId)) {
                return null;
            }
            final PeerShardHealth health = this.peerHeartbeats.get(preferredTargetShardId);
            if (health != null) {
                if (health.heartbeat().isDraining() || (now - health.receivedAtMs()) > maxAgeMs) {
                    return null;
                }
                return preferredTargetShardId;
            }
            return this.transport.peerIds().contains(preferredTargetShardId) ? preferredTargetShardId : null;
        }

        final String localLocale = this.config.localeGroup != null
            ? this.config.localeGroup.toLowerCase(Locale.ROOT)
            : "global";
        String bestId = null;
        boolean bestSameLocale = false;
        double bestScore = Double.POSITIVE_INFINITY;

        for (final var entry : this.peerHeartbeats.entrySet()) {
            final String peerId = entry.getKey();
            if (localId.equals(peerId)) {
                continue;
            }
            final PeerShardHealth health = entry.getValue();
            if ((now - health.receivedAtMs()) > maxAgeMs || health.heartbeat().isDraining()) {
                continue;
            }
            final boolean sameLocale = localLocale.equalsIgnoreCase(health.heartbeat().localeGroup());
            final double score = health.heartbeat().computeLoadScore();
            if (bestId == null
                || (sameLocale && !bestSameLocale)
                || (sameLocale == bestSameLocale && (score < bestScore
                    || (Double.compare(score, bestScore) == 0 && peerId.compareTo(bestId) < 0)))) {
                bestId = peerId;
                bestSameLocale = sameLocale;
                bestScore = score;
            }
        }
        if (bestId != null) {
            return bestId;
        }
        for (final String peerId : this.transport.peerIds()) {
            if (!localId.equals(peerId)) {
                final PeerShardHealth health = this.peerHeartbeats.get(peerId);
                if (health == null || (!health.heartbeat().isDraining() && (now - health.receivedAtMs()) <= maxAgeMs)) {
                    return peerId;
                }
            }
        }
        return null;
    }

    public boolean isSectionQuiesced(final String worldId, final int sectionX, final int sectionZ) {
        if (worldId == null || worldId.isBlank()) {
            return false;
        }
        return this.quiescedSections.containsKey(new GoldLeafShardLeaseTable.SectionKey(worldId, sectionX, sectionZ));
    }

    /**
     * Buffers an inbound player block/entity mutation while {@code (worldId, sectionX, sectionZ)}
     * is in {@code QUIESCE} ({@code goldleaf-ADR-036} A.1.5). Returns {@code false} if the section
     * is not quiesced (execute normally), {@code true} if buffered, or throws
     * {@link IllegalStateException} fail-closed if the bounded {@code 256}-event buffer is full
     * ({@code S-004}).
     */
    public boolean bufferMutationIfQuiesced(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final Runnable mutation
    ) {
        Objects.requireNonNull(mutation, "mutation");
        if (worldId == null || worldId.isBlank()) {
            return false;
        }
        final ActiveOutboundTransfer transfer =
            this.quiescedSections.get(new GoldLeafShardLeaseTable.SectionKey(worldId, sectionX, sectionZ));
        if (transfer == null) {
            return false;
        }
        synchronized (transfer.bufferedMutations) {
            if (transfer.phase != LeaseTransferPhase.QUIESCE) {
                return false;
            }
            if (transfer.bufferedMutations.size() >= MAX_QUIESCE_BUFFERED_MUTATIONS) {
                throw new IllegalStateException(
                    "QUIESCE mutation buffer full (" + MAX_QUIESCE_BUFFERED_MUTATIONS + ") for "
                        + worldId + "(" + sectionX + "," + sectionZ + ")"
                );
            }
            transfer.bufferedMutations.addLast(mutation);
            return true;
        }
    }

    public @Nullable LeaseTransferStatus getLeaseTransferStatus(final UUID transferId) {
        if (transferId == null) {
            return null;
        }
        final ActiveOutboundTransfer active = this.outboundTransfers.get(transferId);
        if (active != null) {
            return active.snapshot();
        }
        return this.completedTransferStatuses.get(transferId);
    }

    /**
     * Initiates a 4-state {@code 0x20} Pre-Warm Atomic Cutover ({@code PRE_WARM -> QUIESCE ->
     * EPOCH_CUTOVER -> HANDOFF_DRAIN}) for a locally owned section lease ({@code goldleaf-ADR-036} §3.2).
     *
     * @return transfer UUID if initiated, or {@code null} if rejected fail-closed
     */
    public @Nullable UUID startPreWarmLeaseTransfer(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final String targetShardId,
        final @Nullable ResidentPlayersProvider playersProvider
    ) {
        if (this.closed.get() || worldId == null || worldId.isBlank()
            || targetShardId == null || targetShardId.isBlank()
            || this.leaseTable.localNodeId().equals(targetShardId)) {
            return null;
        }
        final RegionShardFence.RegionLeaseRecord lease = this.leaseTable.getActiveLease(worldId, sectionX, sectionZ);
        if (lease == null || !this.leaseTable.localNodeId().equals(lease.ownerShardId())) {
            return null;
        }
        final PeerShardHealth targetHealth = this.peerHeartbeats.get(targetShardId);
        if (targetHealth != null && targetHealth.heartbeat().isDraining()) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Refusing 0x20 lease transfer for {}({},{}) to draining target '{}'",
                worldId,
                sectionX,
                sectionZ,
                targetShardId
            );
            return null;
        }
        for (final ActiveOutboundTransfer existing : this.outboundTransfers.values()) {
            if (existing.worldId.equals(worldId) && existing.sectionX == sectionX && existing.sectionZ == sectionZ) {
                return null;
            }
        }
        final long now = this.clockMs.getAsLong();
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final UUID transferId = UUID.randomUUID();
        final ActiveOutboundTransfer transfer = new ActiveOutboundTransfer(
            transferId,
            worldId,
            sectionX,
            sectionZ,
            this.leaseTable.localNodeId(),
            targetShardId,
            lease.leaseEpoch(),
            now + Math.max(200L, placement.leaseTransferPrewarmTimeoutMs),
            playersProvider
        );
        this.outboundTransfers.put(transferId, transfer);
        final boolean sent = sendLeaseTransferCtrl(
            targetShardId,
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(
                transferId,
                worldId,
                sectionX,
                sectionZ,
                this.leaseTable.localNodeId(),
                targetShardId,
                lease.leaseEpoch(),
                GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ,
                0L,
                0,
                "",
                now
            )
        );
        if (!sent) {
            this.outboundTransfers.remove(transferId, transfer);
            transfer.phase = LeaseTransferPhase.ABORTED;
            transfer.abortReason = "Failed to send PRE_WARM_REQ to target shard '" + targetShardId + "'";
            this.completedTransferStatuses.put(transferId, transfer.snapshot());
            this.leaseTransfersAborted.increment();
            return null;
        }
        return transferId;
    }

    /**
     * Orchestrates a warm-reboot drain: marks this shard {@code DRAINING}, broadcasts {@code 0x1D},
     * selects a healthy non-draining target shard, and initiates {@code 0x20} Pre-Warm Atomic
     * Cutover for every locally owned section lease ({@code goldleaf-ADR-036} §3.2, §3.8.2).
     */
    public WarmRebootDrainReport drainShardForWarmReboot(
        final @Nullable String preferredTargetShardId,
        final @Nullable ResidentPlayersProvider playersProvider
    ) {
        final String localId = this.leaseTable.localNodeId();
        if (this.closed.get()) {
            return new WarmRebootDrainReport(localId, null, 0, 0, 0, 0, List.of(), "Shard engine is closed");
        }
        this.draining.set(true);
        this.broadcastHeartbeat(0, 0, 0, 0L);

        final List<RegionShardFence.RegionLeaseRecord> ownedLeases = this.leaseTable.listLocalLeases();
        if (ownedLeases.isEmpty()) {
            return new WarmRebootDrainReport(localId, preferredTargetShardId, 0, 0, 0, 0, List.of(), null);
        }
        final String targetShardId = selectHealthiestDrainTarget(preferredTargetShardId);
        if (targetShardId == null) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Warm-reboot drain aborted: no healthy non-draining target shard available (ownedLeases={})",
                ownedLeases.size()
            );
            return new WarmRebootDrainReport(
                localId,
                null,
                ownedLeases.size(),
                0,
                ownedLeases.size(),
                0,
                List.of(),
                "No healthy non-draining target shard available"
            );
        }

        final List<LeaseTransferStatus> statuses = new ArrayList<>(ownedLeases.size());
        int transferred = 0;
        int failed = 0;
        int totalPlayersMigrated = 0;
        for (final RegionShardFence.RegionLeaseRecord lease : ownedLeases) {
            final UUID transferId = startPreWarmLeaseTransfer(
                lease.worldName(),
                lease.sectionX(),
                lease.sectionZ(),
                targetShardId,
                playersProvider
            );
            if (transferId == null) {
                failed++;
                statuses.add(new LeaseTransferStatus(
                    new UUID(0L, 0L),
                    lease.worldName(),
                    lease.sectionX(),
                    lease.sectionZ(),
                    localId,
                    targetShardId,
                    lease.leaseEpoch(),
                    LeaseTransferPhase.ABORTED,
                    "Failed to initiate PRE_WARM_REQ",
                    0
                ));
                continue;
            }
            final LeaseTransferStatus status = getLeaseTransferStatus(transferId);
            if (status != null) {
                statuses.add(status);
                if (status.phase() == LeaseTransferPhase.COMPLETED) {
                    transferred++;
                    totalPlayersMigrated += status.playersMigrated();
                } else if (status.phase() == LeaseTransferPhase.ABORTED) {
                    failed++;
                }
            }
        }
        return new WarmRebootDrainReport(
            localId,
            targetShardId,
            ownedLeases.size(),
            transferred,
            failed,
            totalPlayersMigrated,
            List.copyOf(statuses),
            failed > 0 ? "One or more lease transfers failed or aborted" : null
        );
    }

    /**
     * Sweeps expired {@code PRE_WARM} / {@code QUIESCE} transfers and aborts them fail-closed with
     * FIFO mutation replay and temporary subscription cleanup ({@code goldleaf-ADR-036} §3.2,
     * {@code S-002}, {@code S-004}).
     *
     * @return number of expired transfers aborted
     */
    public int sweepExpiredLeaseTransfers() {
        final long now = this.clockMs.getAsLong();
        int aborted = 0;
        for (final ActiveOutboundTransfer transfer : this.outboundTransfers.values()) {
            if (transfer.phase == LeaseTransferPhase.PRE_WARM && now >= transfer.preWarmDeadlineMs) {
                abortOutboundTransfer(transfer, "PRE_WARM timeout exceeded", true);
                aborted++;
            } else if (transfer.phase == LeaseTransferPhase.QUIESCE && now >= transfer.quiesceDeadlineMs) {
                abortOutboundTransfer(transfer, "QUIESCE timeout exceeded", true);
                aborted++;
            } else if (transfer.phase == LeaseTransferPhase.PRE_WARM || transfer.phase == LeaseTransferPhase.QUIESCE) {
                final PeerShardHealth targetHealth = this.peerHeartbeats.get(transfer.targetShardId);
                if (targetHealth != null && targetHealth.heartbeat().isDraining()) {
                    abortOutboundTransfer(transfer, "Target shard entered DRAINING before EPOCH_CUTOVER", true);
                    aborted++;
                }
            }
        }
        for (final ActiveInboundTransfer inbound : this.inboundTransfers.values()) {
            if (now >= inbound.expiresAtMs) {
                if (this.inboundTransfers.remove(inbound.transferId, inbound)) {
                    if (inbound.subscribedForTransfer) {
                        unsubscribeFromRegion(inbound.worldId, inbound.regionX, inbound.regionZ, inbound.sourceShardId);
                    }
                    aborted++;
                }
            }
        }
        return aborted;
    }

    private void handleInboundShardHeartbeat(final GoldLeafShardPeerTransport.ShardHeartbeatLoad hb) {
        final String localId = this.leaseTable.localNodeId();
        if (localId.equals(hb.nodeId())) {
            return;
        }
        final String localGroup = (this.config.serverGroup == null || this.config.serverGroup.isBlank())
            ? "default"
            : this.config.serverGroup.trim().toLowerCase(Locale.ROOT);
        if (!localGroup.equals(hb.serverGroup())) {
            return;
        }
        final long now = this.clockMs.getAsLong();
        final long maxSkew = Math.max(1L, this.config.clockSkewMaxMs);
        if (Math.abs(now - hb.timestampMillis()) > maxSkew) {
            this.malformedFramesRejected.incrementAndGet();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected 0x1D heartbeat from '{}' due to clock skew ({} ms > {} ms)",
                hb.nodeId(),
                Math.abs(now - hb.timestampMillis()),
                maxSkew
            );
            return;
        }
        final AtomicBoolean replayRejected = new AtomicBoolean(false);
        this.lastHeartbeatSeqByOrigin.compute(hb.nodeId(), (ignored, lastSeq) -> {
            if (lastSeq != null && hb.frameSeq() <= lastSeq) {
                replayRejected.set(true);
                return lastSeq;
            }
            return hb.frameSeq();
        });
        if (replayRejected.get()) {
            this.malformedFramesRejected.incrementAndGet();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected replayed 0x1D heartbeat from '{}' (frameSeq={})",
                hb.nodeId(),
                hb.frameSeq()
            );
            return;
        }
        this.peerHeartbeats.put(hb.nodeId(), new PeerShardHealth(hb, now));
        this.pendingOutboundHandoffsSinceHeartbeat.remove(hb.nodeId());
        this.heartbeatsReceived.increment();
    }

    private void handleInboundLeaseTransferCtrl(final GoldLeafShardPeerTransport.LeaseTransferCtrl ctrl) {
        final long now = this.clockMs.getAsLong();
        final long maxSkew = Math.max(1L, this.config.clockSkewMaxMs);
        if (Math.abs(now - ctrl.timestampMillis()) > maxSkew) {
            this.malformedFramesRejected.incrementAndGet();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected 0x20 transfer ctrl {} due to clock skew ({} ms > {} ms)",
                ctrl.transferId(),
                Math.abs(now - ctrl.timestampMillis()),
                maxSkew
            );
            return;
        }
        final String localId = this.leaseTable.localNodeId();
        switch (ctrl.phaseOp()) {
            case GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ -> handlePreWarmReqOnTarget(ctrl, localId, now);
            case GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_READY -> handlePreWarmReadyOnSource(ctrl, localId, now);
            case GoldLeafShardPeerTransport.TRANSFER_OP_QUIESCE_FLUSH_DONE -> handleQuiesceFlushDoneOnTarget(ctrl, localId, now);
            case GoldLeafShardPeerTransport.TRANSFER_OP_QUIESCE_ACK -> handleQuiesceAckOnSource(ctrl, localId, now);
            case GoldLeafShardPeerTransport.TRANSFER_OP_TRANSFER_ABORT -> handleTransferAbort(ctrl, localId);
            default -> {
                this.malformedFramesRejected.incrementAndGet();
                LOGGER.warn("[GoldLeaf-Shard S-004] Unknown 0x20 phaseOp {}", ctrl.phaseOp());
            }
        }
    }

    private void handlePreWarmReqOnTarget(
        final GoldLeafShardPeerTransport.LeaseTransferCtrl ctrl,
        final String localId,
        final long now
    ) {
        if (!localId.equals(ctrl.targetShardId())) {
            return;
        }
        if (this.draining.get()) {
            sendLeaseTransferCtrl(
                ctrl.sourceShardId(),
                new GoldLeafShardPeerTransport.LeaseTransferCtrl(
                    ctrl.transferId(),
                    ctrl.worldId(),
                    ctrl.sectionX(),
                    ctrl.sectionZ(),
                    ctrl.sourceShardId(),
                    localId,
                    ctrl.currentLeaseEpoch(),
                    GoldLeafShardPeerTransport.TRANSFER_OP_TRANSFER_ABORT,
                    0L,
                    0,
                    "Target shard is draining",
                    now
                )
            );
            return;
        }
        final int shift = resolveRegionShift();
        final int regionX = (ctrl.sectionX() << shift) >> 5;
        final int regionZ = (ctrl.sectionZ() << shift) >> 5;
        final boolean alreadySubscribed = isSubscribedToRegion(ctrl.worldId(), regionX, regionZ);
        if (!alreadySubscribed) {
            subscribeToRegion(ctrl.worldId(), regionX, regionZ, ctrl.sourceShardId(), DEFAULT_REGION_SUBSCRIPTION_TTL_MS);
        }
        try {
            requestRegionManifestDeltaSync(ctrl.sourceShardId(), ctrl.worldId(), "region", regionX, regionZ, Map.of());
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed off-tick 0x19 pre-warm manifest sync for {}({},{}): {}",
                ctrl.worldId(),
                regionX,
                regionZ,
                ex.getMessage()
            );
        }
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final long ttlMs = Math.max(200L, placement.leaseTransferPrewarmTimeoutMs)
            + Math.max(100L, placement.leaseTransferQuiesceTimeoutMs)
            + 2_000L;
        this.inboundTransfers.put(
            ctrl.transferId(),
            new ActiveInboundTransfer(
                ctrl.transferId(),
                ctrl.worldId(),
                ctrl.sectionX(),
                ctrl.sectionZ(),
                regionX,
                regionZ,
                ctrl.sourceShardId(),
                ctrl.currentLeaseEpoch(),
                now + ttlMs,
                !alreadySubscribed
            )
        );
        sendLeaseTransferCtrl(
            ctrl.sourceShardId(),
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(
                ctrl.transferId(),
                ctrl.worldId(),
                ctrl.sectionX(),
                ctrl.sectionZ(),
                ctrl.sourceShardId(),
                localId,
                ctrl.currentLeaseEpoch(),
                GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_READY,
                0L,
                0,
                "",
                now
            )
        );
    }

    private void handlePreWarmReadyOnSource(
        final GoldLeafShardPeerTransport.LeaseTransferCtrl ctrl,
        final String localId,
        final long now
    ) {
        if (!localId.equals(ctrl.sourceShardId())) {
            return;
        }
        final ActiveOutboundTransfer transfer = this.outboundTransfers.get(ctrl.transferId());
        if (transfer == null || transfer.phase != LeaseTransferPhase.PRE_WARM
            || !transfer.targetShardId.equals(ctrl.targetShardId())
            || transfer.sourceLeaseEpoch != ctrl.currentLeaseEpoch()) {
            return;
        }
        if (now >= transfer.preWarmDeadlineMs) {
            abortOutboundTransfer(transfer, "PRE_WARM timeout exceeded", true);
            return;
        }
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        transfer.quiesceDeadlineMs = now + Math.max(100L, placement.leaseTransferQuiesceTimeoutMs);
        transfer.phase = LeaseTransferPhase.QUIESCE;
        this.quiescedSections.put(
            new GoldLeafShardLeaseTable.SectionKey(transfer.worldId, transfer.sectionX, transfer.sectionZ),
            transfer
        );

        final List<ResidentPlayerDrainSnapshot> captured = transfer.playersProvider != null
            ? transfer.playersProvider.capturePlayersInSection(transfer.worldId, transfer.sectionX, transfer.sectionZ)
            : List.of();
        final List<ResidentPlayerDrainSnapshot> safeCaptured = captured != null ? List.copyOf(captured) : List.of();
        transfer.capturedPlayers = safeCaptured;

        int emittedSnapshots = 0;
        for (final ResidentPlayerDrainSnapshot snap : safeCaptured) {
            if (snap.compressedNbt() != null && snap.compressedNbt().length > 0) {
                onPlayerStateSnapshotReady(null, snap.playerId(), transfer.targetShardId, snap.compressedNbt());
                emittedSnapshots++;
            }
        }
        sendLeaseTransferCtrl(
            transfer.targetShardId,
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(
                transfer.transferId,
                transfer.worldId,
                transfer.sectionX,
                transfer.sectionZ,
                localId,
                transfer.targetShardId,
                transfer.sourceLeaseEpoch,
                GoldLeafShardPeerTransport.TRANSFER_OP_QUIESCE_FLUSH_DONE,
                this.localVoxelMutationSeq.get(),
                emittedSnapshots,
                "",
                now
            )
        );
    }

    private void handleQuiesceFlushDoneOnTarget(
        final GoldLeafShardPeerTransport.LeaseTransferCtrl ctrl,
        final String localId,
        final long now
    ) {
        if (!localId.equals(ctrl.targetShardId())) {
            return;
        }
        final ActiveInboundTransfer inbound = this.inboundTransfers.get(ctrl.transferId());
        if (inbound == null || !inbound.sourceShardId.equals(ctrl.sourceShardId())
            || inbound.currentLeaseEpoch != ctrl.currentLeaseEpoch()) {
            return;
        }
        inbound.finalVoxelSeq = ctrl.finalVoxelSeq();
        inbound.expectedPlayerCount = ctrl.expectedPlayerCount();
        inbound.quiesceFlushReceived = true;
        maybeCompleteInboundQuiesceAck(inbound, now);
    }

    private void notifyInboundTransferPlayerSnapshotReceived(final String sourceShardId) {
        if (this.inboundTransfers.isEmpty()) {
            return;
        }
        final long now = this.clockMs.getAsLong();
        for (final ActiveInboundTransfer inbound : this.inboundTransfers.values()) {
            if (inbound.sourceShardId.equals(sourceShardId) && !inbound.quiesceAckSent) {
                inbound.observedPlayerSnapshots.incrementAndGet();
                if (inbound.quiesceFlushReceived) {
                    maybeCompleteInboundQuiesceAck(inbound, now);
                }
            }
        }
    }

    private void maybeCompleteInboundQuiesceAck(final ActiveInboundTransfer inbound, final long now) {
        if (inbound.quiesceAckSent || inbound.observedPlayerSnapshots.get() < inbound.expectedPlayerCount) {
            return;
        }
        inbound.quiesceAckSent = true;
        final String localId = this.leaseTable.localNodeId();
        final long nextEpoch = inbound.currentLeaseEpoch + 1L;
        final RegionShardFence.RegionLeaseRecord newLease = new RegionShardFence.RegionLeaseRecord(
            inbound.worldId,
            inbound.sectionX,
            inbound.sectionZ,
            localId,
            nextEpoch,
            now + this.config.leaseTtlMs
        );
        this.leaseTable.applyRemoteLease(newLease);
        this.transport.broadcastFrame(GoldLeafShardPeerTransport.encodeLeaseSync(newLease));
        sendLeaseTransferCtrl(
            inbound.sourceShardId,
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(
                inbound.transferId,
                inbound.worldId,
                inbound.sectionX,
                inbound.sectionZ,
                inbound.sourceShardId,
                localId,
                inbound.currentLeaseEpoch,
                GoldLeafShardPeerTransport.TRANSFER_OP_QUIESCE_ACK,
                inbound.finalVoxelSeq,
                inbound.expectedPlayerCount,
                "",
                now
            )
        );
        this.inboundTransfers.remove(inbound.transferId, inbound);
        if (inbound.subscribedForTransfer) {
            unsubscribeFromRegion(inbound.worldId, inbound.regionX, inbound.regionZ, inbound.sourceShardId);
        }
    }

    private void handleQuiesceAckOnSource(
        final GoldLeafShardPeerTransport.LeaseTransferCtrl ctrl,
        final String localId,
        final long now
    ) {
        if (!localId.equals(ctrl.sourceShardId())) {
            return;
        }
        final ActiveOutboundTransfer transfer = this.outboundTransfers.get(ctrl.transferId());
        if (transfer == null || transfer.phase != LeaseTransferPhase.QUIESCE
            || !transfer.targetShardId.equals(ctrl.targetShardId())
            || transfer.sourceLeaseEpoch != ctrl.currentLeaseEpoch()) {
            return;
        }
        if (now >= transfer.quiesceDeadlineMs) {
            abortOutboundTransfer(transfer, "QUIESCE timeout exceeded before EPOCH_CUTOVER", true);
            return;
        }
        transfer.phase = LeaseTransferPhase.EPOCH_CUTOVER;
        final GoldLeafShardLeaseTable.SectionKey sectionKey =
            new GoldLeafShardLeaseTable.SectionKey(transfer.worldId, transfer.sectionX, transfer.sectionZ);
        this.quiescedSections.remove(sectionKey, transfer);
        synchronized (transfer.bufferedMutations) {
            transfer.bufferedMutations.clear();
        }
        final RegionShardFence.RegionLeaseRecord cutoverLease = new RegionShardFence.RegionLeaseRecord(
            transfer.worldId,
            transfer.sectionX,
            transfer.sectionZ,
            transfer.targetShardId,
            transfer.sourceLeaseEpoch + 1L,
            now + this.config.leaseTtlMs
        );
        this.leaseTable.applyRemoteLease(cutoverLease);
        this.transport.broadcastFrame(GoldLeafShardPeerTransport.encodeLeaseSync(cutoverLease));

        transfer.phase = LeaseTransferPhase.HANDOFF_DRAIN;
        int migrated = 0;
        for (final ResidentPlayerDrainSnapshot snap : transfer.capturedPlayers) {
            emitPlayerHandoffForWorld(snap.worldId(), snap.playerId(), transfer.targetShardId, snap.chunkX(), snap.chunkZ());
            migrated++;
        }
        transfer.playersMigrated = migrated;
        transfer.phase = LeaseTransferPhase.COMPLETED;
        this.outboundTransfers.remove(transfer.transferId, transfer);
        this.completedTransferStatuses.put(transfer.transferId, transfer.snapshot());
        this.leaseTransfersCompleted.increment();
    }

    private void emitPlayerHandoffForWorld(
        final String worldId,
        final UUID playerId,
        final String targetShardId,
        final int targetChunkX,
        final int targetChunkZ
    ) {
        if (this.closed.get() || playerId == null || targetShardId == null || targetShardId.isBlank()
            || this.leaseTable.localNodeId().equals(targetShardId)) {
            return;
        }
        final long now = this.clockMs.getAsLong();
        this.inFlightHandoffUntilMs.put(playerId, now + this.config.handoffCooldownMs);
        this.disconnectSaveSuppressUntilMs.put(playerId, now + DISCONNECT_SAVE_SUPPRESSION_TTL_MS);
        final var handoff = new GoldLeafShardPeerTransport.PlayerHandoff(
            worldId,
            playerId,
            this.leaseTable.localNodeId(),
            targetShardId,
            targetChunkX,
            targetChunkZ
        );
        dispatchOrDeferPlayerHandoffFrame(
            playerId,
            targetShardId,
            GoldLeafShardPeerTransport.encodePlayerHandoff(handoff),
            now
        );
    }

    private void dispatchOrDeferPlayerHandoffFrame(
        final UUID playerId,
        final String targetShardId,
        final byte[] frame,
        final long now
    ) {
        final OutboundTransferRef ref = this.latestOutboundTransferByPlayer.get(playerId);
        if (ref != null
            && ref.targetShardId().equals(targetShardId)
            && this.unackedOutboundTransfers.containsKey(ref.transferId())) {
            final DeferredPlayerHandoff deferred = new DeferredPlayerHandoff(
                playerId,
                targetShardId,
                frame,
                now + HANDOFF_ACK_WAIT_TIMEOUT_MS
            );
            this.deferredHandoffsByTransferId.put(ref.transferId(), deferred);
            // Lock-free double-check: if 0x16 ACK cleared unackedOutboundTransfers concurrently, flush immediately.
            if (!this.unackedOutboundTransfers.containsKey(ref.transferId())
                && this.deferredHandoffsByTransferId.remove(ref.transferId(), deferred)) {
                this.latestOutboundTransferByPlayer.remove(playerId, ref);
                deliverPlayerHandoffFrame(playerId, targetShardId, frame);
                this.playerHandoffsEmitted.incrementAndGet();
            }
            return;
        }
        deliverPlayerHandoffFrame(playerId, targetShardId, frame);
        this.playerHandoffsEmitted.incrementAndGet();
    }

    public void setWorldClockSyncListener(
        final java.util.function.@Nullable Consumer<GoldLeafShardPeerTransport.WorldClockSync> listener
    ) {
        this.worldClockSyncListener = listener;
    }

    /**
     * Claims rotating world-clock/weather authority for this shard (e.g., on local weather
     * transition, {@code /weather}, {@code /time}, or sleep night-skip) and returns the monotonic
     * authority timestamp to stamp on the outgoing {@code 0x23} frame.
     */
    public synchronized long claimWorldClockAuthority() {
        final long ts = Math.max(this.clockMs.getAsLong(), this.lastClockAuthorityTimestampMs + 1L);
        this.activeClockAuthorityNodeId = this.leaseTable.localNodeId();
        this.lastClockAuthorityTimestampMs = ts;
        return ts;
    }

    /**
     * Evaluates an inbound {@code 0x23} {@link GoldLeafShardPeerTransport.WorldClockSync} under
     * rotating weather/clock ownership. Accepts newer timestamps (or lexicographically lower
     * {@code leaderNodeId} on exact tie) and updates the tracked authority.
     */
    public synchronized boolean acceptWorldClockAuthority(
        final String leaderNodeId,
        final long timestampMillis
    ) {
        if (leaderNodeId == null || leaderNodeId.isBlank()) {
            return false;
        }
        final String currentOwner = this.activeClockAuthorityNodeId;
        if (timestampMillis < this.lastClockAuthorityTimestampMs) {
            return false;
        }
        if (timestampMillis == this.lastClockAuthorityTimestampMs
            && currentOwner != null
            && leaderNodeId.compareTo(currentOwner) > 0) {
            return false;
        }
        this.activeClockAuthorityNodeId = leaderNodeId;
        this.lastClockAuthorityTimestampMs = timestampMillis;
        return true;
    }

    public @Nullable String activeClockAuthorityNodeId() {
        return this.activeClockAuthorityNodeId;
    }

    /**
     * Returns {@code true} when this shard currently holds world-clock/weather authority for its
     * {@code server-group}: either it is the active rotating authority (still alive and
     * non-draining), or the previous authority went offline/draining and this shard is the
     * deterministic lowest active non-draining {@code nodeId}.
     */
    public boolean isClockLeader() {
        final String localId = this.leaseTable.localNodeId();
        final String localGroup = (this.config.serverGroup != null && !this.config.serverGroup.isBlank())
            ? this.config.serverGroup.trim().toLowerCase(java.util.Locale.ROOT)
            : "default";
        final long nowMs = this.clockMs.getAsLong();
        final long staleCutoffMs = Math.max(6_000L, this.config.leaseTtlMs);
        final String owner = this.activeClockAuthorityNodeId;
        if (owner != null && !owner.isBlank()) {
            if (owner.equals(localId)) {
                return !this.draining.get();
            }
            final PeerShardHealth ownerHealth = this.peerHeartbeats.get(owner);
            if (ownerHealth != null
                && (nowMs - ownerHealth.receivedAtMs()) <= staleCutoffMs
                && !ownerHealth.heartbeat().isDraining()
                && localGroup.equals(ownerHealth.heartbeat().serverGroup())) {
                return false;
            }
        }
        for (final var entry : this.peerHeartbeats.entrySet()) {
            final PeerShardHealth health = entry.getValue();
            if (health == null || (nowMs - health.receivedAtMs()) > staleCutoffMs) {
                continue;
            }
            final GoldLeafShardPeerTransport.ShardHeartbeatLoad hb = health.heartbeat();
            if (hb.isDraining() || !localGroup.equals(hb.serverGroup())) {
                continue;
            }
            if (hb.nodeId().compareTo(localId) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Broadcasts authoritative {@code 0x23} world clock and weather state to all peers in the
     * cluster.
     */
    public int broadcastWorldClockSync(
        final String worldId,
        final long dayTicks,
        final long gameTime,
        final float rainLevel,
        final float thunderLevel,
        final boolean raining,
        final boolean thundering
    ) {
        return broadcastWorldClockSync(
            worldId,
            dayTicks,
            gameTime,
            rainLevel,
            thunderLevel,
            raining,
            thundering,
            claimWorldClockAuthority()
        );
    }

    public int broadcastWorldClockSync(
        final String worldId,
        final long dayTicks,
        final long gameTime,
        final float rainLevel,
        final float thunderLevel,
        final boolean raining,
        final boolean thundering,
        final long authorityTimestampMs
    ) {
        final String localGroup = (this.config.serverGroup != null && !this.config.serverGroup.isBlank())
            ? this.config.serverGroup.trim().toLowerCase(java.util.Locale.ROOT)
            : "default";
        try {
            final var sync = new GoldLeafShardPeerTransport.WorldClockSync(
                this.leaseTable.localNodeId(),
                localGroup,
                worldId,
                dayTicks,
                gameTime,
                rainLevel,
                thunderLevel,
                raining,
                thundering,
                authorityTimestampMs
            );
            final byte[] frame = GoldLeafShardPeerTransport.encodeWorldClockSync(sync, this.config.clusterSecret);
            return this.transport.broadcastFrame(frame);
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to encode 0x23 world clock sync for '{}': {}", worldId, ex.getMessage());
            return 0;
        }
    }

    private void deliverPlayerHandoffFrame(
        final UUID playerId,
        final String targetShardId,
        final byte[] frame
    ) {
        final PlayerProxyBinding binding = this.playerProxyBindings.get(playerId);
        if (binding != null && binding.proxyId() != null && !binding.proxyId().isBlank()) {
            final boolean sentToOwnerProxy = this.transport.sendFrame(binding.proxyId(), frame);
            if (sentToOwnerProxy) {
                this.playerHandoffsUnicast.incrementAndGet();
                if (!binding.proxyId().equals(targetShardId)) {
                    this.transport.sendFrame(targetShardId, frame);
                }
                return;
            }
        }
        this.transport.broadcastFrame(frame);
    }

    private void handleTransferAbort(
        final GoldLeafShardPeerTransport.LeaseTransferCtrl ctrl,
        final String localId
    ) {
        if (localId.equals(ctrl.sourceShardId())) {
            final ActiveOutboundTransfer transfer = this.outboundTransfers.get(ctrl.transferId());
            if (transfer != null
                && (transfer.phase == LeaseTransferPhase.PRE_WARM || transfer.phase == LeaseTransferPhase.QUIESCE)) {
                abortOutboundTransfer(transfer, ctrl.reason(), false);
            }
        } else if (localId.equals(ctrl.targetShardId())) {
            final ActiveInboundTransfer inbound = this.inboundTransfers.remove(ctrl.transferId());
            if (inbound != null && inbound.subscribedForTransfer) {
                unsubscribeFromRegion(inbound.worldId, inbound.regionX, inbound.regionZ, inbound.sourceShardId);
            }
        }
    }

    private void abortOutboundTransfer(
        final ActiveOutboundTransfer transfer,
        final String reason,
        final boolean notifyTarget
    ) {
        if (!this.outboundTransfers.remove(transfer.transferId, transfer)) {
            return;
        }
        transfer.phase = LeaseTransferPhase.ABORTED;
        transfer.abortReason = (reason != null && !reason.isBlank()) ? reason : "Transfer aborted";
        this.quiescedSections.remove(
            new GoldLeafShardLeaseTable.SectionKey(transfer.worldId, transfer.sectionX, transfer.sectionZ),
            transfer
        );
        final List<Runnable> toReplay;
        synchronized (transfer.bufferedMutations) {
            toReplay = new ArrayList<>(transfer.bufferedMutations);
            transfer.bufferedMutations.clear();
        }
        for (final Runnable mutation : toReplay) {
            try {
                mutation.run();
            } catch (final RuntimeException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] Buffered QUIESCE mutation replay threw for {}({},{}): {}",
                    transfer.worldId,
                    transfer.sectionX,
                    transfer.sectionZ,
                    ex.getMessage(),
                    ex
                );
            }
        }
        this.completedTransferStatuses.put(transfer.transferId, transfer.snapshot());
        this.leaseTransfersAborted.increment();
        if (notifyTarget && !this.closed.get()) {
            sendLeaseTransferCtrl(
                transfer.targetShardId,
                new GoldLeafShardPeerTransport.LeaseTransferCtrl(
                    transfer.transferId,
                    transfer.worldId,
                    transfer.sectionX,
                    transfer.sectionZ,
                    transfer.sourceShardId,
                    transfer.targetShardId,
                    transfer.sourceLeaseEpoch,
                    GoldLeafShardPeerTransport.TRANSFER_OP_TRANSFER_ABORT,
                    0L,
                    0,
                    transfer.abortReason,
                    this.clockMs.getAsLong()
                )
            );
        }
    }

    private boolean sendLeaseTransferCtrl(
        final String peerShardId,
        final GoldLeafShardPeerTransport.LeaseTransferCtrl ctrl
    ) {
        try {
            final byte[] frame = GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(ctrl, this.config.clusterSecret);
            return this.transport.sendFrame(peerShardId, frame);
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed to encode 0x20 lease transfer ctrl {}: {}",
                ctrl.transferId(),
                ex.getMessage()
            );
            return false;
        }
    }

    private GoldLeafConfig.Sharding.Placement effectivePlacement() {
        return this.config.placement != null ? this.config.placement : new GoldLeafConfig.Sharding.Placement();
    }

    // =========================================================================
    // 0x1F Cluster Membership Gossip & Dynamic Peer Wiring (ADR-036 §3.8, A.4)
    // =========================================================================

    public long membershipEpoch() {
        return this.membershipEpoch.get();
    }

    public long membershipSyncsReceived() {
        return this.membershipSyncsReceived.sum();
    }

    public Map<String, GoldLeafShardPeerTransport.ShardMemberRecord> knownShardMembers() {
        return Map.copyOf(this.knownShardMembers);
    }

    public Map<String, GoldLeafShardPeerTransport.ProxyMemberRecord> knownProxyMembers() {
        return Map.copyOf(this.knownProxyMembers);
    }

    /**
     * Ingests an authenticated {@code 0x1F} cluster membership sync frame with anti-replay,
     * stale-epoch rejection, {@code A.4} LWW merge, and dynamic peer/proxy endpoint wiring
     * ({@code goldleaf-ADR-036} §3.8, A.4, {@code S-004}).
     */
    public boolean handleInboundClusterMembershipSync(
        final GoldLeafShardPeerTransport.ClusterMembershipSync incoming
    ) {
        Objects.requireNonNull(incoming, "incoming");
        final long now = this.clockMs.getAsLong();
        final long skew = Math.abs(now - incoming.timestampMillis());
        if (skew > this.config.clockSkewMaxMs) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected 0x1F membership sync from '{}' due to clock skew ({} ms > {} ms)",
                incoming.originProxyId(),
                skew,
                this.config.clockSkewMaxMs
            );
            return false;
        }
        final boolean[] seqAccepted = {false};
        this.lastMembershipSeqByProxy.compute(incoming.originProxyId(), (ignored, lastSeq) -> {
            if (lastSeq != null && incoming.frameSeq() <= lastSeq) {
                return lastSeq;
            }
            seqAccepted[0] = true;
            return incoming.frameSeq();
        });
        if (!seqAccepted[0]) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected replayed 0x1F membership sync from '{}' (frameSeq={})",
                incoming.originProxyId(),
                incoming.frameSeq()
            );
            return false;
        }

        final long localEpoch = this.membershipEpoch.get();
        if (incoming.membershipEpoch() < localEpoch) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected stale 0x1F membership sync from '{}' (incomingEpoch={} < localEpoch={})",
                incoming.originProxyId(),
                incoming.membershipEpoch(),
                localEpoch
            );
            return false;
        }
        if (incoming.membershipEpoch() > localEpoch) {
            this.membershipEpoch.accumulateAndGet(incoming.membershipEpoch(), Math::max);
        }

        final String localNodeId = this.leaseTable.localNodeId();
        for (final GoldLeafShardPeerTransport.ShardMemberRecord incShard : incoming.activeShards()) {
            final GoldLeafShardPeerTransport.ShardMemberRecord merged =
                this.knownShardMembers.compute(incShard.nodeId(), (ignored, existing) -> {
                    if (existing == null) {
                        return incShard;
                    }
                    if (incoming.membershipEpoch() > localEpoch) {
                        return incShard.lastHeartbeatMillis() >= existing.lastHeartbeatMillis()
                            ? incShard : existing;
                    }
                    if (incShard.lastHeartbeatMillis() != existing.lastHeartbeatMillis()) {
                        return incShard.lastHeartbeatMillis() > existing.lastHeartbeatMillis()
                            ? incShard : existing;
                    }
                    return incShard.state() >= existing.state() ? incShard : existing;
                });
            if (merged != null && !localNodeId.equals(merged.nodeId())) {
                if (merged.state() == GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT) {
                    this.peerHeartbeats.remove(merged.nodeId());
                } else if (!merged.lshdHost().isBlank() && merged.lshdPort() > 0) {
                    this.transport.upsertPeer(
                        merged.nodeId(),
                        new java.net.InetSocketAddress(merged.lshdHost(), merged.lshdPort())
                    );
                }
            }
        }

        for (final GoldLeafShardPeerTransport.ProxyMemberRecord incProxy : incoming.activeProxies()) {
            final GoldLeafShardPeerTransport.ProxyMemberRecord merged =
                this.knownProxyMembers.compute(incProxy.proxyId(), (ignored, existing) -> {
                    if (existing == null) {
                        return incProxy;
                    }
                    if (incoming.membershipEpoch() > localEpoch) {
                        return incProxy.lastHeartbeatMillis() >= existing.lastHeartbeatMillis()
                            ? incProxy : existing;
                    }
                    if (incProxy.lastHeartbeatMillis() != existing.lastHeartbeatMillis()) {
                        return incProxy.lastHeartbeatMillis() > existing.lastHeartbeatMillis()
                            ? incProxy : existing;
                    }
                    return incProxy.state() >= existing.state() ? incProxy : existing;
                });
            if (merged != null && merged.state() != GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT
                && !merged.lshdHost().isBlank() && merged.lshdPort() > 0) {
                this.transport.upsertPeer(
                    merged.proxyId(),
                    new java.net.InetSocketAddress(merged.lshdHost(), merged.lshdPort())
                );
            }
        }

        this.membershipSyncsReceived.increment();
        return true;
    }

    // =========================================================================
    // Geo-Locale Presence & 4-Guard Majority-Locale Migration (ADR-036 §3.9.5)
    // =========================================================================

    /**
     * Verifies an inbound {@code goldleaf:proxy_tag} login plugin payload fail-closed
     * ({@code goldleaf-ADR-036} A.5, {@code S-004}) and binds {@code playerId -> (proxyId, localeGroup)}.
     *
     * @return {@code true} if verified and bound; {@code false} if rejected fail-closed
     */
    public boolean handleInboundProxyTag(final UUID playerId, final byte[] payload) {
        if (playerId == null || payload == null || payload.length == 0) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Rejected empty goldleaf:proxy_tag payload for player {}", playerId);
            return false;
        }
        try {
            final long now = this.clockMs.getAsLong();
            final GoldLeafProxyTagCodec.ProxyTag tag = GoldLeafProxyTagCodec.decodeAndVerify(
                payload,
                playerId,
                this.config.clusterSecret,
                now,
                this.config.clockSkewMaxMs
            );
            bindPlayerProxy(
                playerId,
                tag.proxyId(),
                tag.localeGroup(),
                tag.clientProtocolVersion(),
                tag.clientFlags()
            );
            if (tag.clientProtocolVersion() > 0 || tag.clientFlags() != 0) {
                final io.papermc.paper.telemetry.KinematicTelemetryService telemetry =
                    io.papermc.paper.telemetry.KinematicTelemetryService.get();
                if (telemetry instanceof dev.leafcraft.goldleaf.telemetry.GoldLeafKinematicTelemetryService glTelemetry
                    && glTelemetry.isKinematicTelemetryEnabled()) {
                    glTelemetry.enrollPlayer(playerId, tag.clientProtocolVersion(), tag.clientFlags());
                }
            }
            if (tag.originEntityId() > 0) {
                if (this.pendingProxyTagEntityIds.size() >= 64) {
                    this.pendingProxyTagEntityIds.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs());
                }
                final long ttlMs = Math.max(10_000L, this.config.clockSkewMaxMs);
                this.pendingProxyTagEntityIds.put(
                    playerId,
                    new StoredPendingClientEntityId(tag.originEntityId(), now + ttlMs)
                );
            } else {
                this.pendingProxyTagEntityIds.remove(playerId);
            }
            return true;
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected goldleaf:proxy_tag for player {}: {}",
                playerId,
                ex.getMessage()
            );
            return false;
        }
    }

    public void bindPlayerProxy(
        final UUID playerId,
        final @Nullable String proxyId,
        final @Nullable String localeGroup
    ) {
        bindPlayerProxy(
            playerId,
            proxyId,
            localeGroup,
            GoldLeafProxyTagCodec.UNKNOWN_CLIENT_PROTOCOL,
            0
        );
    }

    public void bindPlayerProxy(
        final UUID playerId,
        final @Nullable String proxyId,
        final @Nullable String localeGroup,
        final int clientProtocolVersion,
        final int clientFlags
    ) {
        Objects.requireNonNull(playerId, "playerId");
        final String normLocale = normalizeLocaleGroup(localeGroup);
        if (proxyId != null && !proxyId.isBlank()) {
            this.knownProxyIds.add(proxyId);
        }
        this.playerProxyBindings.put(
            playerId,
            new PlayerProxyBinding(proxyId, normLocale, Math.max(0, clientProtocolVersion), clientFlags)
        );
    }

    public void unbindPlayerProxy(final UUID playerId) {
        if (playerId != null) {
            this.playerProxyBindings.remove(playerId);
            this.pendingProxyTagEntityIds.remove(playerId);
        }
    }

    public @Nullable PlayerProxyBinding getPlayerProxyBinding(final UUID playerId) {
        return playerId != null ? this.playerProxyBindings.get(playerId) : null;
    }

    public void recordPlayerLocalePresence(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final UUID playerId,
        final @Nullable String localeGroup
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(playerId, "playerId");
        final String effectiveLocale = (localeGroup != null && !localeGroup.isBlank())
            ? normalizeLocaleGroup(localeGroup)
            : Optional.ofNullable(this.playerProxyBindings.get(playerId))
                .map(PlayerProxyBinding::localeGroup)
                .orElse("global");
        final GoldLeafShardLeaseTable.SectionKey key =
            new GoldLeafShardLeaseTable.SectionKey(worldId, sectionX, sectionZ);
        this.sectionPlayerLocales
            .computeIfAbsent(key, ignored -> new ConcurrentHashMap<>())
            .put(playerId, effectiveLocale);
    }

    public void removePlayerLocalePresence(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final UUID playerId
    ) {
        if (worldId == null || playerId == null) {
            return;
        }
        final GoldLeafShardLeaseTable.SectionKey key =
            new GoldLeafShardLeaseTable.SectionKey(worldId, sectionX, sectionZ);
        final ConcurrentHashMap<UUID, String> players = this.sectionPlayerLocales.get(key);
        if (players != null) {
            players.remove(playerId);
            if (players.isEmpty()) {
                this.sectionPlayerLocales.remove(key, players);
                this.sectionDominantLocaleWindows.remove(key);
            }
        }
    }

    public void recordSectionCombatActivity(
        final String worldId,
        final int sectionX,
        final int sectionZ
    ) {
        Objects.requireNonNull(worldId, "worldId");
        final GoldLeafShardLeaseTable.SectionKey key =
            new GoldLeafShardLeaseTable.SectionKey(worldId, sectionX, sectionZ);
        this.sectionLastCombatMs.put(key, this.clockMs.getAsLong());
    }

    public void pinStaticSection(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final boolean pinned
    ) {
        Objects.requireNonNull(worldId, "worldId");
        final GoldLeafShardLeaseTable.SectionKey key =
            new GoldLeafShardLeaseTable.SectionKey(worldId, sectionX, sectionZ);
        if (pinned) {
            this.staticallyPinnedSections.add(key);
        } else {
            this.staticallyPinnedSections.remove(key);
        }
    }

    /**
     * Evaluates whether a locally owned section should migrate to a peer shard in the dominant
     * player {@code localeGroup} via {@code 0x20} Pre-Warm Atomic Cutover, enforcing all four
     * anti-thrash guards ({@code goldleaf-ADR-036} §3.9.5, {@code leafshard-ADR-005}).
     */
    public LocaleLeaseMigrationDecision evaluateLocaleLeaseMigration(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final @Nullable ResidentPlayersProvider playersProvider
    ) {
        Objects.requireNonNull(worldId, "worldId");
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final String localId = this.leaseTable.localNodeId();
        final String localLocale = normalizeLocaleGroup(this.config.localeGroup);
        if (!placement.localeMigrationEnabled) {
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.DISABLED, worldId, sectionX, sectionZ, localId, null, localLocale, null
            );
        }
        final GoldLeafShardLeaseTable.SectionKey key =
            new GoldLeafShardLeaseTable.SectionKey(worldId, sectionX, sectionZ);
        final GoldLeafShardLeaseTable.RegionLeaseRecord lease =
            this.leaseTable.getActiveLease(worldId, sectionX, sectionZ);
        final long now = this.clockMs.getAsLong();
        if (lease == null || lease.isExpiredAt(now) || !localId.equals(lease.ownerShardId())) {
            this.sectionDominantLocaleWindows.remove(key);
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.NO_ACTIVE_LEASE_OR_PLAYERS, worldId, sectionX, sectionZ,
                lease != null ? lease.ownerShardId() : null, null, localLocale, null
            );
        }
        // Guard 1: statically pinned sections never migrate
        if (this.staticallyPinnedSections.contains(key)) {
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.SUPPRESSED_PINNED_STATIC, worldId, sectionX, sectionZ,
                localId, localId, localLocale, null
            );
        }
        // Guard 2: combat freeze window
        final Long lastCombat = this.sectionLastCombatMs.get(key);
        if (lastCombat != null && (now - lastCombat) < placement.localeMigrationCombatFreezeMs) {
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.SUPPRESSED_COMBAT_FREEZE, worldId, sectionX, sectionZ,
                localId, localId, localLocale, null
            );
        }

        final ConcurrentHashMap<UUID, String> players = this.sectionPlayerLocales.get(key);
        if (players == null || players.isEmpty()) {
            this.sectionDominantLocaleWindows.remove(key);
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.NO_ACTIVE_LEASE_OR_PLAYERS, worldId, sectionX, sectionZ,
                localId, localId, localLocale, null
            );
        }

        final Map<String, Integer> counts = new LinkedHashMap<>();
        int totalPlayers = 0;
        for (final String locale : players.values()) {
            final String norm = normalizeLocaleGroup(locale);
            counts.merge(norm, 1, Integer::sum);
            totalPlayers++;
        }
        if (totalPlayers == 0) {
            this.sectionDominantLocaleWindows.remove(key);
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.NO_ACTIVE_LEASE_OR_PLAYERS, worldId, sectionX, sectionZ,
                localId, localId, localLocale, null
            );
        }

        String dominantLocale = null;
        int dominantCount = 0;
        for (final Map.Entry<String, Integer> entry : counts.entrySet()) {
            if ("global".equals(entry.getKey())) {
                continue;
            }
            if (entry.getValue() > dominantCount
                || (entry.getValue() == dominantCount && dominantLocale != null
                    && entry.getKey().compareTo(dominantLocale) < 0)) {
                dominantLocale = entry.getKey();
                dominantCount = entry.getValue();
            }
        }
        if (dominantLocale == null || dominantLocale.equals(localLocale)) {
            this.sectionDominantLocaleWindows.remove(key);
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.BELOW_MAJORITY_THRESHOLD, worldId, sectionX, sectionZ,
                localId, localId, dominantLocale != null ? dominantLocale : localLocale, null
            );
        }

        // Guard 3: ownerLocaleCount == 0 || dominantRatio >= localeMigrationMajorityRatio
        final int ownerLocaleCount = counts.getOrDefault(localLocale, 0);
        final double dominantRatio = (double) dominantCount / (double) totalPlayers;
        final boolean thresholdMet = (ownerLocaleCount == 0 && dominantCount > 0)
            || dominantRatio >= placement.localeMigrationMajorityRatio;
        if (!thresholdMet) {
            this.sectionDominantLocaleWindows.remove(key);
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.BELOW_MAJORITY_THRESHOLD, worldId, sectionX, sectionZ,
                localId, localId, dominantLocale, null
            );
        }

        // Guard 4: continuous dominance for >= localeMigrationCooldownSec
        final String targetLocale = dominantLocale;
        final DominantLocaleWindow window = this.sectionDominantLocaleWindows.compute(key, (ignored, prev) -> {
            if (prev != null && prev.localeGroup().equals(targetLocale)) {
                return prev;
            }
            return new DominantLocaleWindow(targetLocale, now);
        });
        final long requiredCooldownMs = placement.localeMigrationCooldownSec * 1_000L;
        if ((now - window.sinceMillis()) < requiredCooldownMs) {
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.COOLDOWN_PENDING, worldId, sectionX, sectionZ,
                localId, localId, targetLocale, null
            );
        }

        final String targetShardId = selectHealthyPeerForLocale(targetLocale);
        if (targetShardId == null) {
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.NO_TARGET_SHARD_FOR_LOCALE, worldId, sectionX, sectionZ,
                localId, null, targetLocale, null
            );
        }

        final @Nullable UUID transferId = this.startPreWarmLeaseTransfer(
            worldId, sectionX, sectionZ, targetShardId, playersProvider
        );
        if (transferId == null) {
            return new LocaleLeaseMigrationDecision(
                LocaleMigrationStatus.NO_TARGET_SHARD_FOR_LOCALE, worldId, sectionX, sectionZ,
                localId, targetShardId, targetLocale, null
            );
        }
        this.sectionDominantLocaleWindows.remove(key);
        return new LocaleLeaseMigrationDecision(
            LocaleMigrationStatus.TRANSFER_INITIATED,
            worldId,
            sectionX,
            sectionZ,
            localId,
            targetShardId,
            targetLocale,
            transferId
        );
    }

    /**
     * Evaluates all locally owned sections with recorded player locale occupancy for majority-locale
     * migration ({@code S-005} off-tick periodic sweep).
     */
    public int evaluateAllLocalLocaleMigrations(final @Nullable ResidentPlayersProvider playersProvider) {
        if (this.closed.get() || this.draining.get() || !effectivePlacement().localeMigrationEnabled) {
            return 0;
        }
        int initiated = 0;
        for (final GoldLeafShardLeaseTable.RegionLeaseRecord lease : this.leaseTable.listLocalLeases()) {
            final LocaleLeaseMigrationDecision decision = this.evaluateLocaleLeaseMigration(
                lease.worldName(), lease.sectionX(), lease.sectionZ(), playersProvider
            );
            if (decision.status() == LocaleMigrationStatus.TRANSFER_INITIATED) {
                initiated++;
            }
        }
        return initiated;
    }

    /**
     * Returns any locally held leases that belong to another shard's configured
     * {@code static-territories} once that primary shard has recovered and is healthy/non-draining,
     * using {@code 0x20} Pre-Warm Atomic Cutover ({@code goldleaf-ADR-036} §3.2/§3.6, {@code S-005}).
     */
    public int evaluateStaticTerritoryFailback(final @Nullable ResidentPlayersProvider playersProvider) {
        if (this.closed.get() || this.draining.get()) {
            return 0;
        }
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        if (placement.staticTerritories == null || placement.staticTerritories.isEmpty()) {
            return 0;
        }
        final String localId = this.leaseTable.localNodeId();
        final long now = this.clockMs.getAsLong();
        final int shift = effectiveRegionChunkShift();
        final long heartbeatTimeoutMs = Math.max(
            2_000L,
            (long) Math.max(1, placement.heartbeatMissThreshold) * Math.max(200L, placement.heartbeatIntervalMs)
        );
        int initiated = 0;
        for (final GoldLeafShardLeaseTable.RegionLeaseRecord lease : this.leaseTable.listLocalLeases()) {
            final int rx = (lease.sectionX() << shift) >> 5;
            final int rz = (lease.sectionZ() << shift) >> 5;
            String homePrimary = null;
            for (final GoldLeafConfig.Sharding.Placement.StaticTerritory territory : placement.staticTerritories) {
                if (territory != null
                    && territory.world != null
                    && territory.world.equals(lease.worldName())
                    && territory.primaryShard != null
                    && !territory.primaryShard.isBlank()
                    && rx >= Math.min(territory.minRegionX, territory.maxRegionX)
                    && rx <= Math.max(territory.minRegionX, territory.maxRegionX)
                    && rz >= Math.min(territory.minRegionZ, territory.maxRegionZ)
                    && rz <= Math.max(territory.minRegionZ, territory.maxRegionZ)) {
                    homePrimary = territory.primaryShard;
                    break;
                }
            }
            if (homePrimary == null || localId.equals(homePrimary)) {
                continue;
            }
            final PeerShardHealth hb = this.peerHeartbeats.get(homePrimary);
            if (hb == null || (now - hb.receivedAtMs()) > heartbeatTimeoutMs || hb.heartbeat().isDraining()) {
                continue;
            }
            final GoldLeafShardPeerTransport.ShardMemberRecord member = this.knownShardMembers.get(homePrimary);
            if (member != null && member.state() == GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT) {
                continue;
            }
            if (this.startPreWarmLeaseTransfer(
                lease.worldName(),
                lease.sectionX(),
                lease.sectionZ(),
                homePrimary,
                playersProvider
            ) != null) {
                initiated++;
            }
        }
        return initiated;
    }

    /**
     * Evaluates perimeter-penalized dynamic load rebalancing ({@code goldleaf-ADR-036} §3.1.2)
     * using the most recently broadcast local MSPT and player count ({@code S-005}).
     */
    public @Nullable UUID evaluateLoadRebalancing(final @Nullable ResidentPlayersProvider playersProvider) {
        return this.evaluateLoadRebalancing(this.lastLocalMsptMean, this.lastLocalActivePlayers, playersProvider);
    }

    /**
     * Evaluates {@code Cost = alpha * LoadImbalance + beta * SeamPerimeter} over locally owned
     * boundary sections and initiates a {@code 0x20} Pre-Warm Atomic Cutover (including
     * {@code 0x19}/{@code 0x1A} {@code .lca} delta sync) when all {@code goldleaf-ADR-036} §3.1.2
     * anti-thrash guards pass ({@code S-004}, {@code S-005}).
     */
    public @Nullable UUID evaluateLoadRebalancing(
        final double localMsptMean,
        final int localActivePlayers,
        final @Nullable ResidentPlayersProvider playersProvider
    ) {
        if (this.closed.get() || this.draining.get()) {
            return null;
        }
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        if (!placement.rebalanceEnabled) {
            return null;
        }
        if (!Double.isFinite(localMsptMean) || localMsptMean < 0.0D) {
            return null;
        }
        final long now = this.clockMs.getAsLong();
        final String localId = this.leaseTable.localNodeId();
        final long heartbeatTimeoutMs = Math.max(
            2_000L,
            (long) Math.max(1, placement.heartbeatMissThreshold) * Math.max(200L, placement.heartbeatIntervalMs)
        );
        final long holdWindowMs = Math.max(1L, placement.rebalanceHoldSec) * 1_000L;
        final long cooldownWindowMs = Math.max(1L, placement.rebalanceCooldownSec) * 1_000L;
        final long handoffDeferMs = Math.max(5_000L, this.config.handoffCooldownMs);

        final Map<String, ShardPlacementPolicy.ShardLoadSnapshot> eligiblePeerLoads = new java.util.LinkedHashMap<>();
        final Set<String> activePeerIds = new java.util.HashSet<>();
        for (final var entry : this.peerHeartbeats.entrySet()) {
            final String peerId = entry.getKey();
            final PeerShardHealth health = entry.getValue();
            if (localId.equals(peerId) || health == null) {
                continue;
            }
            if ((now - health.receivedAtMs()) > heartbeatTimeoutMs || health.heartbeat().isDraining()) {
                this.rebalanceImbalanceSinceMs.remove(peerId);
                continue;
            }
            final GoldLeafShardPeerTransport.ShardMemberRecord member = this.knownShardMembers.get(peerId);
            if (member != null && member.state() == GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT) {
                this.rebalanceImbalanceSinceMs.remove(peerId);
                continue;
            }
            activePeerIds.add(peerId);
            final double peerMspt = health.heartbeat().msptMeanMicros() / 1_000.0D;
            final double msptDelta = localMsptMean - peerMspt;
            if (msptDelta >= placement.rebalanceMsptDelta) {
                final long since = this.rebalanceImbalanceSinceMs.computeIfAbsent(peerId, ignored -> now);
                if ((now - since) >= holdWindowMs) {
                    eligiblePeerLoads.put(
                        peerId,
                        new ShardPlacementPolicy.ShardLoadSnapshot(
                            peerId, peerMspt, health.heartbeat().activePlayers(), true
                        )
                    );
                }
            } else {
                this.rebalanceImbalanceSinceMs.remove(peerId);
            }
        }
        this.rebalanceImbalanceSinceMs.keySet().removeIf(id -> !activePeerIds.contains(id));
        if (eligiblePeerLoads.isEmpty()) {
            return null;
        }

        final Set<GoldLeafShardLeaseTable.SectionKey> blocked = new java.util.HashSet<>(this.staticallyPinnedSections);
        final int shift = effectiveRegionChunkShift();
        final List<RegionShardFence.RegionLeaseRecord> localLeases = this.leaseTable.listLocalLeases();
        for (final RegionShardFence.RegionLeaseRecord lease : localLeases) {
            final GoldLeafShardLeaseTable.SectionKey key =
                new GoldLeafShardLeaseTable.SectionKey(lease.worldName(), lease.sectionX(), lease.sectionZ());
            if (isSectionInStaticTerritories(placement, lease.worldName(), lease.sectionX(), lease.sectionZ(), shift)) {
                blocked.add(key);
                continue;
            }
            final Long lastRebalance = this.sectionLastRebalanceMs.get(key);
            if (lastRebalance != null && (now - lastRebalance) < cooldownWindowMs) {
                blocked.add(key);
                continue;
            }
            final Long lastCombat = this.sectionLastCombatMs.get(key);
            if (lastCombat != null && (now - lastCombat) < placement.localeMigrationCombatFreezeMs) {
                blocked.add(key);
                continue;
            }
            final Long lastHandoff = this.sectionLastHandoffMs.get(key);
            if (lastHandoff != null && (now - lastHandoff) < handoffDeferMs) {
                blocked.add(key);
            }
        }
        for (final ActiveOutboundTransfer transfer : this.outboundTransfers.values()) {
            blocked.add(new GoldLeafShardLeaseTable.SectionKey(
                transfer.worldId, transfer.sectionX, transfer.sectionZ
            ));
        }

        final java.util.Optional<ShardPlacementPolicy.RebalanceCandidate> candidateOpt =
            ShardPlacementPolicy.selectRebalanceCandidate(
                localId,
                localMsptMean,
                Math.max(0, localActivePlayers),
                this.leaseTable.listActiveLeases(),
                eligiblePeerLoads,
                placement.rebalanceMsptDelta,
                placement.seamPerimeterWeight,
                blocked
            );
        if (candidateOpt.isEmpty()) {
            return null;
        }
        final ShardPlacementPolicy.RebalanceCandidate candidate = candidateOpt.get();
        final @Nullable UUID transferId = this.startPreWarmLeaseTransfer(
            candidate.worldId(),
            candidate.sectionX(),
            candidate.sectionZ(),
            candidate.targetShardId(),
            playersProvider
        );
        if (transferId != null) {
            this.sectionLastRebalanceMs.put(
                new GoldLeafShardLeaseTable.SectionKey(candidate.worldId(), candidate.sectionX(), candidate.sectionZ()),
                now
            );
            this.rebalanceImbalanceSinceMs.remove(candidate.targetShardId());
            this.loadRebalancesInitiated.increment();
        }
        return transferId;
    }

    private static boolean isSectionInStaticTerritories(
        final GoldLeafConfig.Sharding.Placement placement,
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final int shift
    ) {
        if (placement.staticTerritories == null || placement.staticTerritories.isEmpty()) {
            return false;
        }
        final int rx = (sectionX << shift) >> 5;
        final int rz = (sectionZ << shift) >> 5;
        for (final GoldLeafConfig.Sharding.Placement.StaticTerritory territory : placement.staticTerritories) {
            if (territory != null
                && territory.world != null
                && territory.world.equals(worldId)
                && rx >= Math.min(territory.minRegionX, territory.maxRegionX)
                && rx <= Math.max(territory.minRegionX, territory.maxRegionX)
                && rz >= Math.min(territory.minRegionZ, territory.maxRegionZ)
                && rz <= Math.max(territory.minRegionZ, territory.maxRegionZ)) {
                return true;
            }
        }
        return false;
    }

    public long loadRebalancesInitiated() {
        return this.loadRebalancesInitiated.sum();
    }

    public boolean isRebalanceEnabled() {
        return effectivePlacement().rebalanceEnabled;
    }

    private @Nullable String selectHealthyPeerForLocale(final String requiredLocale) {
        final String localId = this.leaseTable.localNodeId();
        String bestShard = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (final var entry : this.peerHeartbeats.entrySet()) {
            final GoldLeafShardPeerTransport.ShardHeartbeatLoad hb = entry.getValue().heartbeat();
            if (localId.equals(hb.nodeId()) || hb.isDraining()) {
                continue;
            }
            final GoldLeafShardPeerTransport.ShardMemberRecord member =
                this.knownShardMembers.get(hb.nodeId());
            if (member != null && member.state() == GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT) {
                continue;
            }
            if (!requiredLocale.equalsIgnoreCase(hb.localeGroup())) {
                continue;
            }
            final double msptMean = hb.msptMeanMicros() / 1_000.0D;
            final double msptCeiling = hb.msptSoftCeilingMicros() / 1_000.0D;
            if (hb.activePlayers() >= hb.softPlayerCap() || msptMean >= msptCeiling) {
                continue;
            }
            final double score = hb.computeLoadScore();
            if (bestShard == null
                || score < bestScore
                || (Double.compare(score, bestScore) == 0 && hb.nodeId().compareTo(bestShard) < 0)) {
                bestShard = hb.nodeId();
                bestScore = score;
            }
        }
        return bestShard;
    }

    // =========================================================================
    // Native .lca ShardPlacementPolicy, RAID-1 Mirroring & Crash Failover (ADR-036 §3.4-§3.6)
    // =========================================================================

    public int localCapacityWeightMilli() {
        return this.resolveLocalCapacityWeightMilli(this.lastLocalNvmeFreeMb);
    }

    public long backupRegionsSynced() {
        return this.backupRegionsSynced.sum();
    }

    public long crashFailoverPromotions() {
        return this.crashFailoverPromotions.sum();
    }

    /**
     * Returns {@code true} iff this shard is an active {@code 0x1E} crowd-offload member for any
     * section in {@code (worldId, regionX, regionZ)} ({@code goldleaf-ADR-036} §3.4.1 condition 3).
     */
    public boolean isActiveOffloadMemberForRegion(
        final String worldId,
        final int regionX,
        final int regionZ
    ) {
        return this.crowdOffloadCoordinator.isActiveOffloadMemberForRegion(
            worldId,
            regionX,
            regionZ,
            this.leaseTable.localNodeId(),
            effectiveRegionChunkShift(),
            this.clockMs.getAsLong()
        );
    }

    public long crowdOffloadSyncsReceived() {
        return this.crowdOffloadSyncsReceived.sum();
    }

    public long crowdOffloadSyncsRejected() {
        return this.crowdOffloadSyncsRejected.sum();
    }

    public long starAggregatedKinematicsRelayed() {
        return this.starAggregatedKinematicsRelayed.sum();
    }

    private GoldLeafConfig.Sharding.CrowdOffload effectiveCrowdOffload() {
        return this.config.crowdOffload != null ? this.config.crowdOffload : new GoldLeafConfig.Sharding.CrowdOffload();
    }

    private void handleInboundCrowdOffloadSync(final GoldLeafShardPeerTransport.CrowdOffloadSync sync) {
        final long now = this.clockMs.getAsLong();
        final long skew = Math.abs(now - sync.timestampMillis());
        if (this.config.clockSkewMaxMs > 0L && skew > this.config.clockSkewMaxMs) {
            this.crowdOffloadSyncsRejected.increment();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected 0x1E crowd-offload sync for {}({},{}) due to clock skew {} ms",
                sync.worldId(), sync.sectionX(), sync.sectionZ(), skew
            );
            return;
        }
        final GoldLeafShardLeaseTable.RegionLeaseRecord activeLease =
            this.leaseTable.getActiveLease(sync.worldId(), sync.sectionX(), sync.sectionZ());
        if (activeLease == null
            || !activeLease.ownerShardId().equals(sync.primaryShardId())
            || activeLease.leaseEpoch() != sync.leaseEpoch()) {
            this.crowdOffloadSyncsRejected.increment();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected 0x1E crowd-offload sync for {}({},{}): primary/epoch mismatch (got {}@{})",
                sync.worldId(), sync.sectionX(), sync.sectionZ(), sync.primaryShardId(), sync.leaseEpoch()
            );
            return;
        }
        if (!this.crowdOffloadCoordinator.applyRoster(sync, activeLease.leaseEpoch(), now)) {
            this.crowdOffloadSyncsRejected.increment();
            return;
        }
        this.crowdOffloadSyncsReceived.increment();
        final String localId = this.leaseTable.localNodeId();
        if (sync.offloadShardIds().contains(localId) && !localId.equals(sync.primaryShardId())) {
            final int shift = effectiveRegionChunkShift();
            final int rx = (sync.sectionX() << shift) >> 5;
            final int rz = (sync.sectionZ() << shift) >> 5;
            if (!this.isSubscribedToRegion(sync.worldId(), rx, rz)) {
                this.subscribeToRegion(
                    sync.worldId(),
                    rx,
                    rz,
                    sync.primaryShardId(),
                    DEFAULT_REGION_SUBSCRIPTION_TTL_MS
                );
            }
        }
        final var listener = this.crowdOffloadListener;
        if (listener != null) {
            listener.accept(sync);
        }
    }

    private void handleInboundQuantizedKinematicsV11(
        final GoldLeafShardPeerTransport.QuantizedKinematicBatchV11 batch
    ) {
        final long now = this.clockMs.getAsLong();
        final Map<Integer, UUID> slotToUuid = new HashMap<>(batch.identities().size() * 2 + 1);
        for (final GoldLeafShardPeerTransport.KinematicIdentityEntry id : batch.identities()) {
            slotToUuid.put(id.playerSlotId(), id.playerId());
        }
        for (final GoldLeafShardPeerTransport.QuantizedKinematic24B sample : batch.samples()) {
            final UUID playerId = slotToUuid.get(sample.playerSlotId());
            if (playerId == null) {
                continue;
            }
            if (sample.isSetbackPurge()) {
                this.crowdOffloadCoordinator.purgeHitboxHistory(playerId);
            } else {
                this.crowdOffloadCoordinator.recordRemoteHitboxSample(
                    playerId,
                    batch.worldId(),
                    sample.toWorldX(batch.regionOriginX()),
                    sample.toWorldY(),
                    sample.toWorldZ(batch.regionOriginZ()),
                    now
                );
            }
        }
        final var listener = this.quantizedKinematicsListener;
        if (listener != null) {
            listener.accept(batch);
        }
        // STAR_AGGREGATOR relay: if this shard is the primary for an active crowd-offload roster
        // in this region and the batch arrived DIRECT_QUANTIZED from an offload shard, fan out
        // a single STAR_AGGREGATED frame to the other offload shards (§3.3.3).
        if (batch.subMode() == GoldLeafShardPeerTransport.KINEMATIC_SUBMODE_DIRECT_QUANTIZED) {
            relayStarAggregatedKinematicsIfPrimary(batch, now);
        }
    }

    private void relayStarAggregatedKinematicsIfPrimary(
        final GoldLeafShardPeerTransport.QuantizedKinematicBatchV11 inbound,
        final long nowMs
    ) {
        final String localId = this.leaseTable.localNodeId();
        final int shift = effectiveRegionChunkShift();
        final Set<String> relayTargets = new java.util.LinkedHashSet<>();
        for (final GoldLeafShardPeerTransport.CrowdOffloadSync roster : this.crowdOffloadCoordinator.listActiveRosters(nowMs)) {
            if (!inbound.worldId().equals(roster.worldId())
                || !localId.equals(roster.primaryShardId())
                || roster.topologyMode() != GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR) {
                continue;
            }
            final int rx = (roster.sectionX() << shift) >> 5;
            final int rz = (roster.sectionZ() << shift) >> 5;
            if (rx != inbound.regionOriginX() || rz != inbound.regionOriginZ()) {
                continue;
            }
            if (!roster.offloadShardIds().contains(inbound.originShardId())) {
                continue;
            }
            for (final String offloadId : roster.offloadShardIds()) {
                if (!offloadId.equals(inbound.originShardId()) && !offloadId.equals(localId)) {
                    relayTargets.add(offloadId);
                }
            }
        }
        if (relayTargets.isEmpty()) {
            return;
        }
        final var aggregated = new GoldLeafShardPeerTransport.QuantizedKinematicBatchV11(
            localId,
            inbound.worldId(),
            GoldLeafShardPeerTransport.KINEMATIC_SUBMODE_STAR_AGGREGATED,
            inbound.tickSeq(),
            inbound.regionOriginX(),
            inbound.regionOriginZ(),
            inbound.identities(),
            inbound.samples()
        );
        try {
            final byte[] encoded = GoldLeafShardPeerTransport.encodeQuantizedKinematicBatchV11(aggregated);
            for (final String target : relayTargets) {
                if (this.transport.sendFrame(target, encoded)) {
                    this.starAggregatedKinematicsRelayed.increment();
                }
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to relay STAR_AGGREGATED 0x1C v1.1 batch: {}", ex.getMessage());
        }
    }

    /**
     * Evaluates sustained-pressure scale-up and cooldown scale-down hysteresis for a locally owned
     * section and broadcasts an authenticated {@code 0x1E} {@code FRAME_CROWD_OFFLOAD_SYNC} frame
     * on roster changes ({@code goldleaf-ADR-036} §3.3.2, {@code S-004}, {@code S-005}).
     *
     * @return the updated {@code 0x1E} roster if broadcast, or {@code null} if no change
     */
    public GoldLeafShardPeerTransport.@Nullable CrowdOffloadSync evaluateCrowdOffloadForSection(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final int combinedPlayers,
        final double primaryMspt
    ) {
        if (this.closed.get() || this.draining.get()) {
            return null;
        }
        final GoldLeafConfig.Sharding.CrowdOffload co = effectiveCrowdOffload();
        if (!co.enabled) {
            return null;
        }
        final GoldLeafShardLeaseTable.RegionLeaseRecord lease =
            this.leaseTable.getActiveLease(worldId, sectionX, sectionZ);
        final String localId = this.leaseTable.localNodeId();
        if (lease == null || !localId.equals(lease.ownerShardId())) {
            return null;
        }
        final long now = this.clockMs.getAsLong();
        final GoldLeafShardPeerTransport.CrowdOffloadSync current =
            this.crowdOffloadCoordinator.getActiveRoster(worldId, sectionX, sectionZ, now);
        final List<String> currentOffloads = current != null ? current.offloadShardIds() : List.of();
        final CrowdOffloadCoordinator.HysteresisAction action = this.crowdOffloadCoordinator.evaluateSectionHysteresis(
            new CrowdOffloadCoordinator.SectionCoordKey(worldId, sectionX, sectionZ),
            combinedPlayers,
            primaryMspt,
            currentOffloads.size(),
            co.maxOffloadShardsPerSection,
            co.playerThreshold,
            co.releaseThreshold,
            co.msptThreshold,
            co.holdSec * 1_000L,
            co.cooldownSec * 1_000L,
            now
        );
        final long renewedExpiresAt = lease.expiresAtMillis() > now
            ? lease.expiresAtMillis()
            : (now + Math.max(10_000L, this.config.leaseTtlMs));
        final int maxPlayersPerOffload = Math.max(1, Math.max(co.playerThreshold, effectivePlacement().softPlayerCap));
        if (action == CrowdOffloadCoordinator.HysteresisAction.NONE) {
            if (current != null
                && !currentOffloads.isEmpty()
                && renewedExpiresAt > current.expiresAtMillis()
                && (current.expiresAtMillis() - now) <= Math.max(1_000L, this.config.leaseTtlMs / 2L)) {
                final var refreshed = new GoldLeafShardPeerTransport.CrowdOffloadSync(
                    worldId,
                    sectionX,
                    sectionZ,
                    localId,
                    lease.leaseEpoch(),
                    maxPlayersPerOffload,
                    renewedExpiresAt,
                    currentOffloads,
                    current.topologyMode(),
                    current.multicastGroup(),
                    current.multicastPort(),
                    now
                );
                this.crowdOffloadCoordinator.applyRoster(refreshed, lease.leaseEpoch(), now);
                broadcastCrowdOffloadSync(refreshed);
                return refreshed;
            }
            return null;
        }

        final List<String> updatedOffloads = new ArrayList<>(currentOffloads);
        if (action == CrowdOffloadCoordinator.HysteresisAction.SCALE_UP) {
            final int shift = effectiveRegionChunkShift();
            final int rx = (sectionX << shift) >> 5;
            final int rz = (sectionZ << shift) >> 5;
            final Set<String> adjacentNeighbors = collectAdjacentNeighborShardsForRegion(worldId, rx, rz, localId);
            final List<String> designatedBackups = selectBackupShardsForRegion(worldId, rx, rz);
            final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
            final List<CrowdOffloadCoordinator.OffloadCandidate> candidates = new ArrayList<>();
            for (final ShardPlacementPolicy.ShardCandidate sc : collectHealthyPlacementCandidates()) {
                if (localId.equals(sc.shardId()) || updatedOffloads.contains(sc.shardId())) {
                    continue;
                }
                final boolean unsat = sc.isUnsaturated(
                    Math.max(1, placement.softPlayerCap),
                    placement.msptSoftCeiling > 0.0D ? placement.msptSoftCeiling : 40.0D
                );
                final double loadScore = sc.msptMean() * 2.0D + sc.activePlayers() + (unsat ? 0.0D : 100.0D);
                candidates.add(new CrowdOffloadCoordinator.OffloadCandidate(
                    sc.shardId(),
                    sc.localeGroup(),
                    adjacentNeighbors.contains(sc.shardId()),
                    designatedBackups.contains(sc.shardId()),
                    unsat,
                    loadScore,
                    sc.capacityWeightMilli()
                ));
            }
            final int remainingSlots = Math.max(1, co.maxOffloadShardsPerSection - updatedOffloads.size());
            final int burstNeeded = Math.max(1, (combinedPlayers / Math.max(1, co.playerThreshold)) - updatedOffloads.size());
            final int pickCount = Math.min(remainingSlots, burstNeeded);
            final List<String> picked = CrowdOffloadCoordinator.selectOffloadCandidates(
                normalizeLocaleGroup(this.config.localeGroup),
                candidates,
                co.samePopPreferred,
                pickCount
            );
            if (picked.isEmpty()) {
                return null;
            }
            updatedOffloads.addAll(picked);
        } else {
            if (updatedOffloads.isEmpty()) {
                return null;
            }
            updatedOffloads.remove(updatedOffloads.size() - 1);
        }

        final int topologyMode = "LAN_MULTICAST".equalsIgnoreCase(co.kinematicsTopology)
            ? GoldLeafShardPeerTransport.TOPOLOGY_LAN_MULTICAST
            : GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR;
        final long expiresAt = lease.expiresAtMillis() > now ? lease.expiresAtMillis() : (now + Math.max(10_000L, this.config.leaseTtlMs));
        final var sync = new GoldLeafShardPeerTransport.CrowdOffloadSync(
            worldId,
            sectionX,
            sectionZ,
            localId,
            lease.leaseEpoch(),
            maxPlayersPerOffload,
            expiresAt,
            updatedOffloads,
            topologyMode,
            topologyMode == GoldLeafShardPeerTransport.TOPOLOGY_LAN_MULTICAST ? co.multicastGroup : "",
            topologyMode == GoldLeafShardPeerTransport.TOPOLOGY_LAN_MULTICAST ? co.multicastPort : 0,
            now
        );
        this.crowdOffloadCoordinator.applyRoster(sync, lease.leaseEpoch(), now);
        broadcastCrowdOffloadSync(sync);
        return sync;
    }

    public int broadcastCrowdOffloadSync(final GoldLeafShardPeerTransport.CrowdOffloadSync sync) {
        if (this.closed.get() || sync == null) {
            return 0;
        }
        try {
            final byte[] encoded = GoldLeafShardPeerTransport.encodeCrowdOffloadSync(sync, this.config.clusterSecret);
            int sent = this.transport.broadcastFrame(encoded);
            for (final GoldLeafShardPeerTransport.ProxyMemberRecord proxy : this.knownProxyMembers.values()) {
                if (proxy.state() != GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT) {
                    if (this.transport.sendFrameToAddress(
                        new java.net.InetSocketAddress(proxy.lshdHost(), proxy.lshdPort()),
                        encoded
                    )) {
                        sent++;
                    }
                }
            }
            return sent;
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to broadcast 0x1E crowd-offload sync: {}", ex.getMessage());
            return 0;
        }
    }

    /**
     * Drains ready {@code 0x10} v1.1 coalesced world-delta batches (including immediate 4-byte
     * causal micro-deltas) and broadcasts them to active region subscribers and offload shards
     * ({@code goldleaf-ADR-036} §3.3.3, A.1.6).
     */
    public int flushCoalescedWorldDeltas(final long currentTick) {
        if (this.closed.get()) {
            return 0;
        }
        final GoldLeafConfig.Sharding.CrowdOffload co = effectiveCrowdOffload();
        final List<GoldLeafShardPeerTransport.HaloVoxelBatchV11> ready =
            this.crowdOffloadCoordinator.drainReadyCoalescedBatches(
                currentTick,
                co.worldDeltaCoalesceTicks,
                co.lcaWireDictEnabled
            );
        int sentFrames = 0;
        final long now = this.clockMs.getAsLong();
        final int shift = effectiveRegionChunkShift();
        for (final GoldLeafShardPeerTransport.HaloVoxelBatchV11 batch : ready) {
            final int rx = CoordinateUtils.getChunkX(batch.regionId());
            final int rz = CoordinateUtils.getChunkZ(batch.regionId());
            final Set<String> targets = new java.util.LinkedHashSet<>(activeSubscribersForRegion(batch.worldId(), rx, rz));
            targets.addAll(this.crowdOffloadCoordinator.collectActiveOffloadShardsForRegion(
                batch.worldId(), rx, rz, shift, now
            ));
            targets.remove(this.leaseTable.localNodeId());
            if (targets.isEmpty()) {
                continue;
            }
            try {
                final byte[] encoded = GoldLeafShardPeerTransport.encodeHaloVoxelBatchV11(batch);
                for (final String target : targets) {
                    if (this.transport.sendFrame(target, encoded)) {
                        sentFrames++;
                    }
                }
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-Shard S-004] Failed to encode/send 0x10 v1.1 coalesced batch: {}", ex.getMessage());
            }
        }
        return sentFrames;
    }

    public int broadcastQuantizedKinematicsV11(
        final GoldLeafShardPeerTransport.QuantizedKinematicBatchV11 batch,
        final java.util.Collection<String> targetShardIds
    ) {
        if (this.closed.get() || batch == null || targetShardIds == null || targetShardIds.isEmpty()) {
            return 0;
        }
        try {
            final byte[] encoded = GoldLeafShardPeerTransport.encodeQuantizedKinematicBatchV11(batch);
            int sent = 0;
            for (final String target : targetShardIds) {
                if (target != null && !target.equals(this.leaseTable.localNodeId()) && this.transport.sendFrame(target, encoded)) {
                    sent++;
                }
            }
            return sent;
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to encode/send 0x1C v1.1 quantized kinematics: {}", ex.getMessage());
            return 0;
        }
    }

    private int resolveLocalCapacityWeightMilli(final long nvmeFreeMb) {
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        if (placement.capacityWeight > 0.0D) {
            return ShardPlacementPolicy.clampWeightMilli((int) Math.round(placement.capacityWeight * 1_000.0D));
        }
        final long now = this.clockMs.getAsLong();
        if (this.lastAutoWeightComputeMs == Long.MIN_VALUE || (now - this.lastAutoWeightComputeMs) >= 60_000L) {
            final int computed = ShardPlacementPolicy.computeAutoCapacityWeightMilli(
                Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory(),
                nvmeFreeMb
            );
            this.cachedAutoCapacityWeightMilli = computed;
            this.lastAutoWeightComputeMs = now;
        }
        return this.cachedAutoCapacityWeightMilli;
    }

    /**
     * Collects all currently healthy (non-draining, non-suspect, fresh-heartbeat) shard candidates
     * including the local shard for deterministic {@link ShardPlacementPolicy} evaluation.
     */
    public List<ShardPlacementPolicy.ShardCandidate> collectHealthyPlacementCandidates() {
        final long now = this.clockMs.getAsLong();
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final long maxAgeMs = Math.max(1L, placement.heartbeatIntervalMs) * Math.max(1, placement.heartbeatMissThreshold);
        final String localId = this.leaseTable.localNodeId();
        final Map<String, ShardPlacementPolicy.ShardCandidate> byId = new java.util.LinkedHashMap<>();

        if (!this.draining.get()) {
            byId.put(
                localId,
                new ShardPlacementPolicy.ShardCandidate(
                    localId,
                    normalizeLocaleGroup(this.config.localeGroup),
                    this.resolveLocalCapacityWeightMilli(this.lastLocalNvmeFreeMb),
                    this.lastLocalActivePlayers,
                    this.lastLocalMsptMean,
                    true
                )
            );
        }

        for (final var entry : this.peerHeartbeats.entrySet()) {
            final String peerId = entry.getKey();
            if (localId.equals(peerId)) {
                continue;
            }
            final PeerShardHealth health = entry.getValue();
            if (health.heartbeat().isDraining() || (now - health.receivedAtMs()) > maxAgeMs) {
                continue;
            }
            final GoldLeafShardPeerTransport.ShardMemberRecord member = this.knownShardMembers.get(peerId);
            if (member != null && member.state() == GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT) {
                continue;
            }
            final GoldLeafShardPeerTransport.ShardHeartbeatLoad hb = health.heartbeat();
            byId.put(
                peerId,
                new ShardPlacementPolicy.ShardCandidate(
                    peerId,
                    hb.localeGroup(),
                    hb.capacityWeightMilli(),
                    hb.activePlayers(),
                    hb.msptMeanMicros() / 1_000.0D,
                    true
                )
            );
        }

        for (final var entry : this.knownShardMembers.entrySet()) {
            final String peerId = entry.getKey();
            if (localId.equals(peerId) || byId.containsKey(peerId)) {
                continue;
            }
            final GoldLeafShardPeerTransport.ShardMemberRecord member = entry.getValue();
            if (member.state() != GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE) {
                continue;
            }
            final PeerShardHealth health = this.peerHeartbeats.get(peerId);
            if (health != null && (health.heartbeat().isDraining() || (now - health.receivedAtMs()) > maxAgeMs)) {
                continue;
            }
            byId.put(
                peerId,
                new ShardPlacementPolicy.ShardCandidate(
                    peerId,
                    member.localeGroup(),
                    member.capacityWeightMilli(),
                    0,
                    0.0D,
                    true
                )
            );
        }

        for (final String peerId : this.transport.peerIds()) {
            if (localId.equals(peerId) || byId.containsKey(peerId)) {
                continue;
            }
            if (this.knownProxyMembers.containsKey(peerId)) {
                continue;
            }
            final GoldLeafShardPeerTransport.ShardMemberRecord member = this.knownShardMembers.get(peerId);
            if (member != null && member.state() != GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE) {
                continue;
            }
            final PeerShardHealth health = this.peerHeartbeats.get(peerId);
            if (health != null && (health.heartbeat().isDraining() || (now - health.receivedAtMs()) > maxAgeMs)) {
                continue;
            }
            byId.put(
                peerId,
                new ShardPlacementPolicy.ShardCandidate(
                    peerId,
                    "global",
                    ShardPlacementPolicy.DEFAULT_CAPACITY_WEIGHT_MILLI,
                    0,
                    0.0D,
                    true
                )
            );
        }

        return List.copyOf(byId.values());
    }

    /**
     * Resolves primary ownership for an unleased region using {@link ShardPlacementPolicy}
     * {@code A.3.2} (static territory -> existing lease -> coarse-grid {@code 4x4} super-region E-HRW).
     */
    public @Nullable String selectPrimaryForUnleasedRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final @Nullable String requestingLocaleGroup
    ) {
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final String existingOwner = resolveActivePrimaryOwnerForRegion(worldId, regionX, regionZ);
        final List<ShardPlacementPolicy.StaticTerritory> territories = toPolicyStaticTerritories(placement);
        return ShardPlacementPolicy.selectPrimaryForRegion(
            worldId,
            regionX,
            regionZ,
            requestingLocaleGroup,
            existingOwner,
            this.collectHealthyPlacementCandidates(),
            territories,
            Math.max(1, placement.softPlayerCap),
            placement.msptSoftCeiling > 0.0D ? placement.msptSoftCeiling : 40.0D
        );
    }

    /**
     * Selects the designated RAID-1 backup shards for {@code (worldId, regionX, regionZ)} using
     * live leases and healthy cluster candidates ({@code goldleaf-ADR-036} §3.4–§3.5).
     */
    public List<String> selectBackupShardsForRegion(
        final String worldId,
        final int regionX,
        final int regionZ
    ) {
        if (worldId == null || worldId.isBlank()) {
            return List.of();
        }
        final String primaryShardId = resolveActivePrimaryOwnerForRegion(worldId, regionX, regionZ);
        if (primaryShardId == null) {
            return List.of();
        }
        return selectBackupShardsForRegionWithPrimary(
            worldId, regionX, regionZ, primaryShardId, this.collectHealthyPlacementCandidates()
        );
    }

    /**
     * Returns {@code true} iff {@code candidateShardId} is a designated RAID-1 backup mirror for
     * {@code (worldId, regionX, regionZ)} ({@code goldleaf-ADR-036} §3.4.1 condition 4).
     */
    public boolean isDesignatedBackupForRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final String candidateShardId
    ) {
        if (candidateShardId == null || candidateShardId.isBlank()) {
            return false;
        }
        return this.selectBackupShardsForRegion(worldId, regionX, regionZ).contains(candidateShardId);
    }

    private List<String> selectBackupShardsForRegionWithPrimary(
        final String worldId,
        final int regionX,
        final int regionZ,
        final String primaryShardId,
        final List<ShardPlacementPolicy.ShardCandidate> healthyCandidates
    ) {
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        final Set<String> adjacentNeighbors = collectAdjacentNeighborShardsForRegion(
            worldId, regionX, regionZ, primaryShardId
        );
        final Set<String> activeOffloads = this.crowdOffloadCoordinator.collectActiveOffloadShardsForRegion(
            worldId, regionX, regionZ, effectiveRegionChunkShift(), this.clockMs.getAsLong()
        );
        return ShardPlacementPolicy.selectBackupShards(
            worldId,
            regionX,
            regionZ,
            primaryShardId,
            adjacentNeighbors,
            activeOffloads,
            healthyCandidates,
            placement.replicationFactor,
            placement.overlapAsReplica,
            placement.offloadAsReplica,
            ShardPlacementPolicy.PolicyMode.parse(placement.policy)
        );
    }

    /**
     * Off-tick RAID-1 mirror delta-sync sweep ({@code goldleaf-ADR-036} §3.5.2, {@code S-005}).
     * For every remotely leased region where this shard is a designated RAID-1 backup, ensures an
     * active {@code 0x18} subscription and issues a {@code 0x19} chunk-hash manifest sync request
     * to the primary shard (never writing to {@code ColdRegionBlobStore}, {@code S-004}).
     */
    public int syncDesignatedBackupRegions(
        final java.util.function.@Nullable Function<RegionCoordKey, Map<Integer, Long>> localHashesProvider
    ) {
        if (this.closed.get() || this.draining.get()) {
            return 0;
        }
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        if (placement.replicationFactor <= 1
            || ShardPlacementPolicy.PolicyMode.parse(placement.policy) == ShardPlacementPolicy.PolicyMode.NONE) {
            return 0;
        }
        final String localId = this.leaseTable.localNodeId();
        final int sectionShift = effectiveRegionChunkShift();
        final List<ShardPlacementPolicy.ShardCandidate> healthyCandidates = this.collectHealthyPlacementCandidates();
        final Map<RegionCoordKey, String> remoteRegions = new java.util.LinkedHashMap<>();
        for (final GoldLeafShardLeaseTable.RegionLeaseRecord lease : this.leaseTable.listActiveLeases()) {
            if (localId.equals(lease.ownerShardId())) {
                continue;
            }
            final int rx = (lease.sectionX() << sectionShift) >> 5;
            final int rz = (lease.sectionZ() << sectionShift) >> 5;
            remoteRegions.putIfAbsent(new RegionCoordKey(lease.worldName(), rx, rz), lease.ownerShardId());
        }
        int synced = 0;
        for (final var entry : remoteRegions.entrySet()) {
            final RegionCoordKey region = entry.getKey();
            final String primaryShardId = entry.getValue();
            final List<String> backups = selectBackupShardsForRegionWithPrimary(
                region.worldId(), region.regionX(), region.regionZ(), primaryShardId, healthyCandidates
            );
            if (!backups.contains(localId)) {
                continue;
            }
            if (!this.isSubscribedToRegion(region.worldId(), region.regionX(), region.regionZ())) {
                this.subscribeToRegion(
                    region.worldId(),
                    region.regionX(),
                    region.regionZ(),
                    primaryShardId,
                    DEFAULT_REGION_SUBSCRIPTION_TTL_MS
                );
            }
            final Map<Integer, Long> hashes = localHashesProvider != null
                ? localHashesProvider.apply(region)
                : Map.of();
            try {
                if (this.requestRegionManifestDeltaSync(
                    primaryShardId,
                    region.worldId(),
                    "region",
                    region.regionX(),
                    region.regionZ(),
                    hashes != null ? hashes : Map.of()
                )) {
                    synced++;
                    this.backupRegionsSynced.increment();
                }
            } catch (final IOException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] Off-tick RAID-1 mirror 0x19 sync failed for {}({},{}) from {}: {}",
                    region.worldId(),
                    region.regionX(),
                    region.regionZ(),
                    primaryShardId,
                    ex.getMessage()
                );
            }
        }
        return synced;
    }

    /**
     * Evaluates expired leases of silent or {@code SUSPECT} peers and performs declustered
     * {@code epoch + 1} crash takeover ({@code goldleaf-ADR-036} §3.6, {@code S-004}, {@code S-005}).
     * Promotes <b>only</b> sections belonging to regions where this shard is the designated RAID-1
     * backup so recovery load spreads {@code ~1/(N-1)} across survivors.
     *
     * @return number of expired sections promoted to this shard
     */
    public int evaluateCrashFailoverTakeovers() {
        if (this.closed.get() || this.draining.get()) {
            return 0;
        }
        final GoldLeafConfig.Sharding.Placement placement = effectivePlacement();
        if (!placement.autoFailoverEnabled) {
            return 0;
        }
        final long now = this.clockMs.getAsLong();
        final long maxAgeMs = Math.max(1L, placement.heartbeatIntervalMs) * Math.max(1, placement.heartbeatMissThreshold);
        final String localId = this.leaseTable.localNodeId();

        final Set<String> failedPeers = new java.util.LinkedHashSet<>();
        for (final var entry : this.peerHeartbeats.entrySet()) {
            final String peerId = entry.getKey();
            if (!localId.equals(peerId) && (now - entry.getValue().receivedAtMs()) > maxAgeMs) {
                failedPeers.add(peerId);
            }
        }
        for (final var entry : this.knownShardMembers.entrySet()) {
            final String peerId = entry.getKey();
            if (!localId.equals(peerId)
                && entry.getValue().state() == GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT) {
                failedPeers.add(peerId);
            }
        }
        if (failedPeers.isEmpty()) {
            return 0;
        }

        final List<ShardPlacementPolicy.ShardCandidate> healthySurvivors = this.collectHealthyPlacementCandidates();
        if (healthySurvivors.isEmpty()) {
            return 0;
        }
        final int sectionShift = effectiveRegionChunkShift();
        int promoted = 0;

        for (final String failedPeer : failedPeers) {
            final List<GoldLeafShardLeaseTable.RegionLeaseRecord> expired =
                this.leaseTable.listExpiredLeasesForOwner(failedPeer);
            if (expired.isEmpty()) {
                continue;
            }
            final Map<RegionCoordKey, List<GoldLeafShardLeaseTable.RegionLeaseRecord>> byRegion =
                new java.util.LinkedHashMap<>();
            for (final GoldLeafShardLeaseTable.RegionLeaseRecord lease : expired) {
                final int rx = (lease.sectionX() << sectionShift) >> 5;
                final int rz = (lease.sectionZ() << sectionShift) >> 5;
                byRegion.computeIfAbsent(new RegionCoordKey(lease.worldName(), rx, rz), ignored -> new ArrayList<>())
                    .add(lease);
            }
            for (final var entry : byRegion.entrySet()) {
                final RegionCoordKey region = entry.getKey();
                final List<String> backups = selectBackupShardsForRegionWithPrimary(
                    region.worldId(), region.regionX(), region.regionZ(), failedPeer, healthySurvivors
                );
                if (!backups.contains(localId)) {
                    continue;
                }
                for (final GoldLeafShardLeaseTable.RegionLeaseRecord expiredLease : entry.getValue()) {
                    final RegionShardFence.RegionLeaseRecord nextLease = this.claimLocalSectionLease(
                        expiredLease.worldName(),
                        expiredLease.sectionX(),
                        expiredLease.sectionZ()
                    );
                    if (nextLease != null && localId.equals(nextLease.ownerShardId())) {
                        promoted++;
                        this.crashFailoverPromotions.increment();
                    }
                }
            }
        }
        return promoted;
    }

    private @Nullable String resolveActivePrimaryOwnerForRegion(
        final String worldId,
        final int regionX,
        final int regionZ
    ) {
        final int sectionShift = effectiveRegionChunkShift();
        final int minChunkX = regionX << 5;
        final int minChunkZ = regionZ << 5;
        final int minSecX = minChunkX >> sectionShift;
        final int maxSecX = (minChunkX + 31) >> sectionShift;
        final int minSecZ = minChunkZ >> sectionShift;
        final int maxSecZ = (minChunkZ + 31) >> sectionShift;
        for (int sx = minSecX; sx <= maxSecX; sx++) {
            for (int sz = minSecZ; sz <= maxSecZ; sz++) {
                final GoldLeafShardLeaseTable.RegionLeaseRecord lease =
                    this.leaseTable.getActiveLease(worldId, sx, sz);
                if (lease != null) {
                    return lease.ownerShardId();
                }
            }
        }
        return null;
    }

    private Set<String> collectAdjacentNeighborShardsForRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final String primaryShardId
    ) {
        final int ring = this.config.storage != null ? Math.max(0, this.config.storage.overlapRingRegions) : 1;
        if (ring <= 0) {
            return Set.of();
        }
        final Set<String> neighbors = new java.util.LinkedHashSet<>();
        for (int dx = -ring; dx <= ring; dx++) {
            for (int dz = -ring; dz <= ring; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                final String neighborOwner = resolveActivePrimaryOwnerForRegion(worldId, regionX + dx, regionZ + dz);
                if (neighborOwner != null && !primaryShardId.equals(neighborOwner)) {
                    neighbors.add(neighborOwner);
                }
            }
        }
        return neighbors;
    }

    private static List<ShardPlacementPolicy.StaticTerritory> toPolicyStaticTerritories(
        final GoldLeafConfig.Sharding.Placement placement
    ) {
        if (placement.staticTerritories == null || placement.staticTerritories.isEmpty()) {
            return List.of();
        }
        final List<ShardPlacementPolicy.StaticTerritory> out = new ArrayList<>(placement.staticTerritories.size());
        for (final GoldLeafConfig.Sharding.Placement.StaticTerritory t : placement.staticTerritories) {
            if (t != null
                && t.world != null && !t.world.isBlank()
                && t.primaryShard != null && !t.primaryShard.isBlank()
                && t.minRegionX <= t.maxRegionX
                && t.minRegionZ <= t.maxRegionZ) {
                out.add(new ShardPlacementPolicy.StaticTerritory(
                    t.world, t.minRegionX, t.maxRegionX, t.minRegionZ, t.maxRegionZ, t.primaryShard
                ));
            }
        }
        return out;
    }

    private static int effectiveRegionChunkShift() {
        final int rawShift = io.papermc.paper.threadedregions.TickRegions.getRegionChunkShift();
        return rawShift >= 31 ? 4 : rawShift;
    }

    private static String normalizeLocaleGroup(final @Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return "global";
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static @Nullable InetSocketAddress parseHostPortSilent(final @Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        final String trimmed = raw.trim();
        final int sep = trimmed.lastIndexOf(':');
        if (sep <= 0 || sep >= trimmed.length() - 1) {
            return null;
        }
        try {
            final String host = trimmed.substring(0, sep).replace("[", "").replace("]", "");
            final int port = Integer.parseInt(trimmed.substring(sep + 1));
            if (port < 1 || port > 65_535) {
                return null;
            }
            return new java.net.InetSocketAddress(host, port);
        } catch (final NumberFormatException ex) {
            return null;
        }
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
        this.pendingInboundPlayerStates.clear();
        this.pendingProxyTagEntityIds.clear();
        this.latestOutboundTransferByPlayer.clear();
        this.deferredHandoffsByTransferId.clear();
        this.outboundTransfers.clear();
        this.quiescedSections.clear();
        this.inboundTransfers.clear();
        this.peerHeartbeats.clear();
        this.lastHeartbeatSeqByOrigin.clear();
        this.knownShardMembers.clear();
        this.knownProxyMembers.clear();
        this.lastMembershipSeqByProxy.clear();
        this.playerProxyBindings.clear();
        this.sectionPlayerLocales.clear();
        this.sectionLastCombatMs.clear();
        this.sectionDominantLocaleWindows.clear();
        this.staticallyPinnedSections.clear();
        this.rebalanceImbalanceSinceMs.clear();
        this.sectionLastRebalanceMs.clear();
        this.sectionLastHandoffMs.clear();
        this.pendingOutboundHandoffsSinceHeartbeat.clear();
        this.crowdOffloadCoordinator.clear();
        this.transport.close();
    }
}
