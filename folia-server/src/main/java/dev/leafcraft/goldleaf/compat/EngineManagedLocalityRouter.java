package dev.leafcraft.goldleaf.compat;

import dev.leafcraft.goldleaf.compat.intake.AffinitySchedulerBridge;
import dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor;
import dev.leafcraft.goldleaf.sharding.CrossShardPlayerReplicaManager;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatLocalitySpi.DispatchOutcome;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 4-Class Engine-Managed Locality dispatch router ({@code goldleaf-ADR-044} §3.1, §7.2,
 * {@code COMPAT-01}, {@code COMPAT-03}, {@code COMPAT-09}, {@code S-001..S-005}).
 *
 * <p>Routes Class 1 pure reads to {@link GlobalStatusPlane} (zero hops, zero locks), preserves
 * Class 2 inline fast paths ({@code ~0 ns}), dispatches Class 3 fire-and-forget mutations as
 * sealed wire-serializable {@link TypedLocalityIntent} records to local sub-tick inboxes or remote
 * {@code LSHD} shards with {@link CrossShardPlayerReplicaManager} &amp; {@link RegionShardFence}
 * guards, and enforces Class 4 strict ownership / non-blocking Tier 4 remote-read fences.</p>
 */
public final class EngineManagedLocalityRouter implements PaperCompatLocalitySpi.Provider {

    private static final Logger LOGGER = LoggerFactory.getLogger(EngineManagedLocalityRouter.class);
    private static final EngineManagedLocalityRouter GLOBAL = new EngineManagedLocalityRouter();

    @FunctionalInterface
    public interface RemoteIntentForwarder {
        boolean forward(String targetShardId, byte[] encodedIntent);
    }

    @FunctionalInterface
    public interface LocalIntentDispatcher {
        boolean dispatchLocalSubTick(TypedLocalityIntent intent);
    }

    @FunctionalInterface
    public interface ReplicaAuthorityResolver {
        boolean isReplica(UUID playerId);

        default @Nullable String resolveRemoteShard(final UUID playerId) {
            return null;
        }
    }

    @FunctionalInterface
    public interface RemoteChunkLocalityProbe {
        boolean isResidentInLocalOrHaloTier01(String worldName, int chunkX, int chunkZ);
    }

    private final CausalTicket.Clock ticketClock;
    private final CausalTicketOrderingQueue<TypedLocalityIntent> localInbox;
    private final TypedLocalityIntent.IntentDeduplicationCache inboundDeduplication =
        new TypedLocalityIntent.IntentDeduplicationCache(16_384);

    private volatile @Nullable LocalIntentDispatcher localDispatcher;
    private volatile @Nullable RemoteIntentForwarder remoteForwarder;
    private volatile @Nullable ReplicaAuthorityResolver replicaResolver;
    private volatile @Nullable RemoteChunkLocalityProbe chunkLocalityProbe;
    private volatile @Nullable Predicate<String> worldUnloadingCheck;
    private volatile @Nullable Predicate<UUID> entityRetiredCheck;

    private final LongAdder inlineExecutions = new LongAdder();
    private final LongAdder localSubTickDispatches = new LongAdder();
    private final LongAdder remoteShardForwards = new LongAdder();
    private final LongAdder replicaMutationsBlocked = new LongAdder();
    private final LongAdder tier4BlockingReadsRejected = new LongAdder();
    private final LongAdder inboundDuplicatesDropped = new LongAdder();

    public EngineManagedLocalityRouter() {
        this(1);
    }

    public EngineManagedLocalityRouter(final int localOriginNodeId) {
        this.ticketClock = new CausalTicket.Clock(localOriginNodeId);
        this.localInbox = new CausalTicketOrderingQueue<>();
    }

    public static EngineManagedLocalityRouter global() {
        return GLOBAL;
    }

    public CausalTicket.Clock ticketClock() {
        return this.ticketClock;
    }

    public CausalTicketOrderingQueue<TypedLocalityIntent> localInbox() {
        return this.localInbox;
    }

    public void setLocalDispatcher(final @Nullable LocalIntentDispatcher dispatcher) {
        this.localDispatcher = dispatcher;
    }

    public void setRemoteForwarder(final @Nullable RemoteIntentForwarder forwarder) {
        this.remoteForwarder = forwarder;
    }

    public void setReplicaResolver(final @Nullable ReplicaAuthorityResolver resolver) {
        this.replicaResolver = resolver;
    }

    public void setChunkLocalityProbe(final @Nullable RemoteChunkLocalityProbe probe) {
        this.chunkLocalityProbe = probe;
    }

    public void setWorldUnloadingCheck(final @Nullable Predicate<String> check) {
        this.worldUnloadingCheck = check;
    }

    public void setEntityRetiredCheck(final @Nullable Predicate<UUID> check) {
        this.entityRetiredCheck = check;
    }

    /**
     * Evaluates a Class 1 synchronous voxel read from an off-region tick thread. Succeeds lock-free
     * only when the chunk is resident in local Tier 0–1 or the local seam halo cache; rejects
     * non-resident remote-leased chunks that would require a blocking Tier 4 RPC ({@code S-005}).
     */
    public DispatchOutcome evaluateSyncCrossRegionChunkRead(
        final String worldName,
        final int chunkX,
        final int chunkZ
    ) {
        Objects.requireNonNull(worldName, "worldName");
        if (PaperCompatLocalitySpi.isStrictLocalityMode()) {
            recordImplicitRead("World#getBlockAt", null);
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }
        final RemoteChunkLocalityProbe probe = this.chunkLocalityProbe;
        if (probe != null && probe.isResidentInLocalOrHaloTier01(worldName, chunkX, chunkZ)) {
            return DispatchOutcome.EXECUTED_INLINE;
        }
        final RegionShardFence fence = RegionShardFence.get();
        if (fence != null && fence.isRemoteLeasedSection(null, chunkX >> 4, chunkZ >> 4)) {
            this.tier4BlockingReadsRejected.increment();
            return DispatchOutcome.REJECTED_REMOTE_TIER4_BLOCKING;
        }
        return DispatchOutcome.EXECUTED_INLINE;
    }

    /**
     * Guards direct NMS / Class 4 mutations targeting a player: fails closed immediately when the
     * target is a non-ticking seam replica ({@code COMPAT-09}, {@code S-001}, {@code S-004}).
     */
    public DispatchOutcome guardDirectMutationOnPlayer(final UUID playerId, final boolean isOwnedLocalTickThread) {
        Objects.requireNonNull(playerId, "playerId");
        if (isResidentReplica(playerId)) {
            this.replicaMutationsBlocked.increment();
            return DispatchOutcome.REJECTED_REPLICA_MUTATION;
        }
        if (!isOwnedLocalTickThread) {
            return DispatchOutcome.REJECTED_CLASS4_OWNERSHIP;
        }
        this.inlineExecutions.increment();
        return DispatchOutcome.EXECUTED_INLINE;
    }

    /**
     * Dispatches a Class 3 sealed {@link TypedLocalityIntent}, routing across local sub-tick
     * immediate inboxes or remote {@code LSHD} shards with replica and lease-fence guards.
     */
    public DispatchOutcome dispatchIntent(final TypedLocalityIntent intent) {
        Objects.requireNonNull(intent, "intent");
        if (PaperCompatLocalitySpi.isStrictLocalityMode()) {
            recordAutoRoutedMutation(intent.getClass().getSimpleName(), null);
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }

        // Check retired target entity or unloading world (S-002).
        final UUID targetPlayer = extractTargetEntityId(intent);
        if (targetPlayer != null) {
            final Predicate<UUID> retired = this.entityRetiredCheck;
            if (retired != null && retired.test(targetPlayer)) {
                return DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING;
            }
            // Replica / remote-shard player authority guard (COMPAT-09 §7.2).
            final String remoteShard = resolveRemoteAuthoritativeShard(targetPlayer);
            if (remoteShard != null) {
                return forwardToRemoteShard(remoteShard, intent);
            }
            if (isResidentReplica(targetPlayer)) {
                this.replicaMutationsBlocked.increment();
                return DispatchOutcome.REJECTED_REPLICA_MUTATION;
            }
        }

        if (intent instanceof TypedLocalityIntent.SetSingleBlock blockSet) {
            final Predicate<String> unloading = this.worldUnloadingCheck;
            if (unloading != null && unloading.test(blockSet.worldName())) {
                return DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING;
            }
            final RegionShardFence fence = RegionShardFence.get();
            if (fence != null) {
                final int sectionX = (blockSet.blockX() >> 4) >> 4;
                final int sectionZ = (blockSet.blockZ() >> 4) >> 4;
                final String remoteShard = fence.resolveRemoteShardId(null, sectionX, sectionZ);
                if (remoteShard != null) {
                    return forwardToRemoteShard(remoteShard, intent);
                }
            }
        }

        // Local-JVM cross-region sub-tick dispatch wrapped in CausalTicketOrderingQueue.
        final LocalIntentDispatcher dispatcher = this.localDispatcher;
        if (dispatcher != null) {
            if (dispatcher.dispatchLocalSubTick(intent)) {
                this.localSubTickDispatches.increment();
                return DispatchOutcome.ROUTED_LOCAL_SUB_TICK;
            }
            return DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING;
        }
        this.localInbox.enqueue(intent.ticket(), intent, null);
        this.localSubTickDispatches.increment();
        return DispatchOutcome.ROUTED_LOCAL_SUB_TICK;
    }

    /**
     * Receives an inbound wire-encoded {@link TypedLocalityIntent} from a remote shard, performing
     * {@code (chainId, chainSeq)} idempotency deduplication before enqueuing onto the local causal
     * inbox ({@code COMPAT-09}).
     */
    public boolean receiveRemoteIntentFrame(final byte[] encodedFrame, final Consumer<TypedLocalityIntent> onAccepted)
        throws IOException {
        Objects.requireNonNull(encodedFrame, "encodedFrame");
        Objects.requireNonNull(onAccepted, "onAccepted");
        final TypedLocalityIntent decoded = TypedLocalityIntent.decode(encodedFrame);
        this.ticketClock.observe(decoded.ticket().lamportTs());
        if (!this.inboundDeduplication.acceptIfNew(decoded.ticket())) {
            this.inboundDuplicatesDropped.increment();
            return false;
        }
        onAccepted.accept(decoded);
        return true;
    }

    private DispatchOutcome forwardToRemoteShard(final String targetShardId, final TypedLocalityIntent intent) {
        final RemoteIntentForwarder forwarder = this.remoteForwarder;
        if (forwarder == null) {
            this.replicaMutationsBlocked.increment();
            return DispatchOutcome.REJECTED_REPLICA_MUTATION;
        }
        try {
            final byte[] wire = TypedLocalityIntent.encode(intent);
            if (forwarder.forward(targetShardId, wire)) {
                this.remoteShardForwards.increment();
                return DispatchOutcome.FORWARDED_REMOTE_SHARD;
            }
            return DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING;
        } catch (final IOException ex) {
            LOGGER.warn("Failed to encode TypedLocalityIntent for remote shard {}", targetShardId, ex);
            return DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING;
        }
    }

    private static @Nullable UUID extractTargetEntityId(final TypedLocalityIntent intent) {
        return switch (intent) {
            case TypedLocalityIntent.SendMessage m -> m.targetPlayerId();
            case TypedLocalityIntent.SetGameMode m -> m.targetPlayerId();
            case TypedLocalityIntent.SetHealth m -> m.targetEntityId();
            case TypedLocalityIntent.GiveExp m -> m.targetPlayerId();
            case TypedLocalityIntent.KickPlayer m -> m.targetPlayerId();
            case TypedLocalityIntent.TeleportEntity m -> m.targetEntityId();
            case TypedLocalityIntent.VirtualScoreboardDelta m -> m.targetPlayerId();
            case TypedLocalityIntent.DispatchCommand m -> m.senderEntityId();
            case TypedLocalityIntent.SetSingleBlock ignored -> null;
        };
    }

    @Override
    public boolean isResidentReplica(final UUID playerId) {
        if (playerId == null) {
            return false;
        }
        final ReplicaAuthorityResolver resolver = this.replicaResolver;
        if (resolver != null && resolver.isReplica(playerId)) {
            return true;
        }
        final PaperCompatStatusSpi.EntityStatusSnapshot snap = PaperCompatStatusSpi.getEntityStatus(playerId);
        if (snap != null && snap.remoteReplica()) {
            return true;
        }
        final CrossShardPlayerReplicaManager mgr = CrossShardPlayerReplicaManager.active();
        return mgr != null && mgr.getRemoteSnapshot(playerId) != null;
    }

    @Override
    public @Nullable String resolveRemoteAuthoritativeShard(final UUID playerId) {
        if (playerId == null) {
            return null;
        }
        final ReplicaAuthorityResolver resolver = this.replicaResolver;
        if (resolver != null) {
            final String resolved = resolver.resolveRemoteShard(playerId);
            if (resolved != null) {
                return resolved;
            }
        }
        final PaperCompatStatusSpi.EntityStatusSnapshot snap = PaperCompatStatusSpi.getEntityStatus(playerId);
        if (snap != null && snap.remoteReplica() && snap.authoritativeShardId() != null) {
            return snap.authoritativeShardId();
        }
        final CrossShardPlayerReplicaManager mgr = CrossShardPlayerReplicaManager.active();
        if (mgr != null) {
            final CrossShardPlayerReplicaManager.RemotePlayerSnapshot remote = mgr.getRemoteSnapshot(playerId);
            if (remote != null) {
                return remote.originShardId();
            }
        }
        return null;
    }

    @Override
    public DispatchOutcome dispatchPlayerMessage(
        final UUID targetPlayerId,
        final String message,
        final boolean isJsonComponent
    ) {
        final CausalTicket ticket = this.ticketClock.newRoot("player:" + targetPlayerId);
        return dispatchIntent(new TypedLocalityIntent.SendMessage(ticket, 0L, targetPlayerId, message, isJsonComponent));
    }

    @Override
    public DispatchOutcome dispatchPlayerGamemode(final UUID targetPlayerId, final int gameModeId) {
        final CausalTicket ticket = this.ticketClock.newRoot("player:" + targetPlayerId);
        return dispatchIntent(new TypedLocalityIntent.SetGameMode(ticket, 0L, targetPlayerId, gameModeId));
    }

    @Override
    public DispatchOutcome dispatchPlayerHealth(final UUID targetPlayerId, final double health) {
        final CausalTicket ticket = this.ticketClock.newRoot("entity:" + targetPlayerId);
        return dispatchIntent(new TypedLocalityIntent.SetHealth(ticket, 0L, targetPlayerId, health));
    }

    @Override
    public DispatchOutcome dispatchPlayerExp(final UUID targetPlayerId, final int amount) {
        final CausalTicket ticket = this.ticketClock.newRoot("player:" + targetPlayerId);
        return dispatchIntent(new TypedLocalityIntent.GiveExp(ticket, 0L, targetPlayerId, amount));
    }

    @Override
    public DispatchOutcome dispatchPlayerKick(final UUID targetPlayerId, final String reason) {
        final CausalTicket ticket = this.ticketClock.newRoot("player:" + targetPlayerId);
        return dispatchIntent(new TypedLocalityIntent.KickPlayer(ticket, 0L, targetPlayerId, reason));
    }

    @Override
    public DispatchOutcome dispatchSingleBlockSet(
        final String worldName,
        final int blockX,
        final int blockY,
        final int blockZ,
        final String blockDataString,
        final boolean applyPhysics
    ) {
        final String affinity = "chunk:" + worldName + ":" + (blockX >> 4) + ":" + (blockZ >> 4);
        final CausalTicket ticket = this.ticketClock.newRoot(affinity);
        return dispatchIntent(new TypedLocalityIntent.SetSingleBlock(
            ticket, 0L, worldName, blockX, blockY, blockZ, blockDataString, applyPhysics
        ));
    }

    @Override
    public DispatchOutcome dispatchEntityCommand(
        final @Nullable UUID senderEntityId,
        final @Nullable String worldName,
        final int blockX,
        final int blockY,
        final int blockZ,
        final String commandLine
    ) {
        final String affinity = senderEntityId != null
            ? "entity:" + senderEntityId
            : (worldName != null ? "chunk:" + worldName + ":" + (blockX >> 4) + ":" + (blockZ >> 4) : "global");
        final CausalTicket ticket = this.ticketClock.newRoot(affinity);
        return dispatchIntent(new TypedLocalityIntent.DispatchCommand(
            ticket, 0L, senderEntityId, worldName, blockX, blockY, blockZ, commandLine
        ));
    }

    @Override
    public PaperCompatLocalitySpi.TaskAffinity resolveTaskAffinity(final @Nullable Object taskTarget) {
        if (taskTarget == null) {
            return PaperCompatLocalitySpi.TaskAffinity.GLOBAL_DEFAULT;
        }
        final AffinitySchedulerBridge.ResolvedAffinity resolved = AffinitySchedulerBridge.resolveAffinity(taskTarget);
        if (resolved.lane() == AffinitySchedulerBridge.AffinityLane.ENTITY && resolved.entity() != null) {
            return new PaperCompatLocalitySpi.TaskAffinity(
                PaperCompatLocalitySpi.TaskAffinityLane.ENTITY,
                resolved.entity()
            );
        }
        if (resolved.lane() == AffinitySchedulerBridge.AffinityLane.REGION
            && resolved.location() != null
            && resolved.location().getWorld() != null) {
            return new PaperCompatLocalitySpi.TaskAffinity(
                PaperCompatLocalitySpi.TaskAffinityLane.REGION,
                resolved.location()
            );
        }
        return PaperCompatLocalitySpi.TaskAffinity.GLOBAL_DEFAULT;
    }

    @Override
    public void recordImplicitRead(final String apiName, final @Nullable String callerClass) {
        TickHazardMonitor.recordLocalityImplicitRead(apiName, callerClass);
    }

    @Override
    public void recordAutoRoutedMutation(final String apiName, final @Nullable String callerClass) {
        TickHazardMonitor.recordLocalityAutoRoutedMutation(apiName, callerClass);
    }

    public long inlineExecutions() {
        return this.inlineExecutions.sum();
    }

    public long localSubTickDispatches() {
        return this.localSubTickDispatches.sum();
    }

    public long remoteShardForwards() {
        return this.remoteShardForwards.sum();
    }

    public long replicaMutationsBlocked() {
        return this.replicaMutationsBlocked.sum();
    }

    public long tier4BlockingReadsRejected() {
        return this.tier4BlockingReadsRejected.sum();
    }

    public long inboundDuplicatesDropped() {
        return this.inboundDuplicatesDropped.sum();
    }

    public void resetForTest() {
        this.localDispatcher = null;
        this.remoteForwarder = null;
        this.replicaResolver = null;
        this.chunkLocalityProbe = null;
        this.worldUnloadingCheck = null;
        this.entityRetiredCheck = null;
        this.inlineExecutions.reset();
        this.localSubTickDispatches.reset();
        this.remoteShardForwards.reset();
        this.replicaMutationsBlocked.reset();
        this.tier4BlockingReadsRejected.reset();
        this.inboundDuplicatesDropped.reset();
    }

    /**
     * Convenience helper wiring a remote shard byte-frame consumer (e.g., {@code LSHD} transport).
     */
    public static RemoteIntentForwarder toFrameForwarder(final BiConsumer<String, byte[]> sender) {
        Objects.requireNonNull(sender, "sender");
        return (shardId, payload) -> {
            sender.accept(shardId, payload);
            return true;
        };
    }
}
