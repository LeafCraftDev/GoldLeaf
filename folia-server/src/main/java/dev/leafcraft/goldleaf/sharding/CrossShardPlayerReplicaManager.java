package dev.leafcraft.goldleaf.sharding;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.authlib.GameProfile;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec;
import io.papermc.paper.threadedregions.spi.RegionMigrationHook;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified cross-shard resident replica {@link ServerPlayer} visibility and promote/demote-in-place
 * manager ({@code goldleaf-ADR-001} Stage 4, {@code goldleaf-ADR-034}, {@code S-002},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Unifies cross-shard player visibility, pre-border state preparation, and authority handoff
 * around a single {@link ServerPlayer} entity model:</p>
 * <ul>
 *   <li>Local simulating players record lock-free kinematic samples on their own Folia region
 *       thread; an off-tick daemon scheduler broadcasts batched CRC-32C-verified {@code 0x1C}
 *       frames every {@code broadcastIntervalMs} ({@code S-005}).</li>
 *   <li>Receiving shards materialize non-ticking resident replica {@link ServerPlayer} instances
 *       in {@link ServerLevel} (only in already-loaded chunks within {@code viewDistanceBlocks}
 *       and bounded by {@code maxVisibleShadowPlayers}), so vanilla {@code ChunkMap}/{@code ServerEntity}
 *       automatically renders movement, rotation, pose, and hitboxes to nearby viewers.</li>
 *   <li>When a player crosses a shard seam, the origin shard demotes its {@link ServerPlayer} to
 *       a resident replica in place and the destination shard promotes its resident replica in
 *       place — eliminating entity despawn/respawn flicker for bystanders.</li>
 * </ul>
 */
public final class CrossShardPlayerReplicaManager implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(CrossShardPlayerReplicaManager.class);

    public static final long REMOTE_STALE_TTL_MS = 5_000L;
    public static final long PREWARM_INTERVAL_MS = 2_000L;
    public static final int MAX_REMOTE_SNAPSHOTS = 2_048;

    private static final EnumSet<ClientboundPlayerInfoUpdatePacket.Action> REPLICA_INFO_ACTIONS = EnumSet.of(
        ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER,
        ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE,
        ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LISTED,
        ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LATENCY,
        ClientboundPlayerInfoUpdatePacket.Action.UPDATE_HAT
    );

    private static volatile @Nullable CrossShardPlayerReplicaManager active;

    public record LocalPlayerSample(
        String worldId,
        GoldLeafShardPeerTransport.PlayerKinematicEntry entry,
        long updatedAtMs
    ) {
    }

    public record RemotePlayerSnapshot(
        String originShardId,
        String worldId,
        GoldLeafShardPeerTransport.PlayerKinematicEntry entry,
        long lastSeenMs
    ) {
    }

    /**
     * Packet-only lightweight Ring 2 virtual entity state ({@code goldleaf-ADR-036} A.6).
     * Rendered via direct clientbound packets at {@code ring2UpdateHz} without spawning a
     * {@link ServerPlayer} in {@link ServerLevel} or running server-side entity ticks.
     */
    public static final class VirtualReplicaState {
        private final int entityId;
        private final UUID playerId;
        private final String playerName;
        private final String worldId;
        private volatile double x;
        private volatile double y;
        private volatile double z;
        private volatile float yRot;
        private volatile float xRot;
        private volatile float yHeadRot;
        private volatile boolean onGround;
        private volatile double lastSentX = Double.NaN;
        private volatile double lastSentY = Double.NaN;
        private volatile double lastSentZ = Double.NaN;
        private volatile float lastSentYRot = Float.NaN;
        private volatile float lastSentXRot = Float.NaN;
        private volatile boolean lastSentOnGround;
        private volatile long lastPacketSentMs;
        private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();

        VirtualReplicaState(
            final int entityId,
            final UUID playerId,
            final String playerName,
            final String worldId,
            final GoldLeafShardPeerTransport.PlayerKinematicEntry entry,
            final long createdAtMs
        ) {
            this.entityId = entityId;
            this.playerId = playerId;
            this.playerName = playerName;
            this.worldId = worldId;
            updateFrom(entry);
            this.lastPacketSentMs = createdAtMs;
        }

        void updateFrom(final GoldLeafShardPeerTransport.PlayerKinematicEntry entry) {
            this.x = entry.x();
            this.y = entry.y();
            this.z = entry.z();
            this.yRot = entry.yRot();
            this.xRot = entry.xRot();
            this.yHeadRot = entry.yHeadRot();
            this.onGround = entry.onGround();
        }

        boolean hasKinematicDelta() {
            return Double.doubleToLongBits(this.x) != Double.doubleToLongBits(this.lastSentX)
                || Double.doubleToLongBits(this.y) != Double.doubleToLongBits(this.lastSentY)
                || Double.doubleToLongBits(this.z) != Double.doubleToLongBits(this.lastSentZ)
                || Float.floatToIntBits(this.yRot) != Float.floatToIntBits(this.lastSentYRot)
                || Float.floatToIntBits(this.xRot) != Float.floatToIntBits(this.lastSentXRot)
                || this.onGround != this.lastSentOnGround;
        }

        void markPositionSent() {
            this.lastSentX = this.x;
            this.lastSentY = this.y;
            this.lastSentZ = this.z;
            this.lastSentYRot = this.yRot;
            this.lastSentXRot = this.xRot;
            this.lastSentOnGround = this.onGround;
        }

        public int entityId() {
            return this.entityId;
        }

        public UUID playerId() {
            return this.playerId;
        }

        public String playerName() {
            return this.playerName;
        }

        public String worldId() {
            return this.worldId;
        }

        public double x() {
            return this.x;
        }

        public double y() {
            return this.y;
        }

        public double z() {
            return this.z;
        }

        public long lastPacketSentMs() {
            return this.lastPacketSentMs;
        }

        public int viewerCount() {
            return this.viewers.size();
        }
    }

    private static final AtomicInteger HEADLESS_VIRTUAL_ENTITY_IDS = new AtomicInteger(1_000_000);

    private final GoldLeafShardEngine engine;
    private final GoldLeafConfig.Sharding.Visibility config;
    private final LongSupplier clockMs;
    private final @Nullable ScheduledExecutorService scheduler;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final ConcurrentHashMap<UUID, LocalPlayerSample> localSamples = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, RemotePlayerSnapshot> remoteSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ServerPlayer> residentReplicas = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, VirtualReplicaState> ring2VirtualReplicas = new ConcurrentHashMap<>();
    private final Set<UUID> ring3CulledIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, Integer> promotedEntityIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastPreWarmMs = new ConcurrentHashMap<>();
    private final Set<UUID> joiningPlayerGuards = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> pendingReplicaRemovals = new ConcurrentHashMap<>();
    private volatile Predicate<UUID> localAuthorityCheck = CrossShardPlayerReplicaManager::hasLiveServerPlayerOrPendingConnection;

    private final LongAdder kinematicBatchesBroadcast = new LongAdder();
    private final LongAdder kinematicBatchesReceived = new LongAdder();
    private final LongAdder replicasPromotedInPlace = new LongAdder();
    private final LongAdder playersDemotedInPlace = new LongAdder();
    private final LongAdder preWarmSnapshotsEmitted = new LongAdder();
    private final LongAdder ring2VirtualSpawns = new LongAdder();
    private final LongAdder ring2VirtualUpdates = new LongAdder();
    private final LongAdder ring2ToRing1Promotions = new LongAdder();
    private final LongAdder ring1ToRing2Demotions = new LongAdder();

    public static CrossShardPlayerReplicaManager attachLive(
        final GoldLeafShardEngine engine,
        final GoldLeafConfig.Sharding.Visibility config
    ) {
        final CrossShardPlayerReplicaManager manager = new CrossShardPlayerReplicaManager(
            engine,
            config,
            System::currentTimeMillis,
            true
        );
        active = manager;
        return manager;
    }

    CrossShardPlayerReplicaManager(
        final GoldLeafShardEngine engine,
        final GoldLeafConfig.Sharding.Visibility config,
        final LongSupplier clockMs,
        final boolean startScheduler
    ) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.config = Objects.requireNonNull(config, "config");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.engine.setPlayerKinematicsListener(this::onInboundKinematicBatch);
        if (startScheduler && this.config.enabled) {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                final Thread t = new Thread(r, "goldleaf-shard-visibility-" + engine.localNodeId());
                t.setDaemon(true);
                return t;
            });
            final long intervalMs = Math.max(50L, Math.min(1_000L, this.config.broadcastIntervalMs));
            this.scheduler.scheduleAtFixedRate(
                this::runMaintenanceTick,
                intervalMs,
                intervalMs,
                TimeUnit.MILLISECONDS
            );
        } else {
            this.scheduler = null;
        }
    }

    public static @Nullable CrossShardPlayerReplicaManager active() {
        final CrossShardPlayerReplicaManager current = active;
        return (current != null && !current.closed.get() && current.config.enabled) ? current : null;
    }

    public static boolean isActive() {
        return active() != null;
    }

    /**
     * Marks {@code playerId} as actively joining this shard during {@code PrepareSpawnTask} so
     * inbound {@code 0x1C} kinematics from the origin shard cannot spawn a competing resident
     * replica before {@code PlayerList#placeNewPlayer} finishes ({@code F-001}, {@code S-002}).
     */
    public void markJoiningPlayerGuard(final UUID playerId) {
        if (playerId == null) {
            return;
        }
        this.joiningPlayerGuards.add(playerId);
        this.remoteSnapshots.remove(playerId);
        final VirtualReplicaState virtual = this.ring2VirtualReplicas.remove(playerId);
        if (virtual != null) {
            despawnVirtualReplicaForAllViewers(virtual);
        }
        this.promotedEntityIds.remove(playerId);
    }

    /**
     * Releases the joining-player replica guard once login either completes in
     * {@code PlayerList#placeNewPlayer} or aborts in {@code PrepareSpawnTask#close} ({@code S-002}).
     */
    public void releaseJoiningPlayerGuard(final UUID playerId) {
        if (playerId != null) {
            this.joiningPlayerGuards.remove(playerId);
        }
    }

    /**
     * Returns {@code true} if {@code playerId} is currently local, joining, or mid-teleport on this
     * shard and therefore must not materialize as a cross-shard resident replica.
     */
    boolean isLocallyOwnedOrJoining(final UUID playerId) {
        if (playerId == null) {
            return false;
        }
        return this.localSamples.containsKey(playerId)
            || this.joiningPlayerGuards.contains(playerId)
            || this.localAuthorityCheck.test(playerId);
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private static boolean hasLiveServerPlayerOrPendingConnection(final UUID playerId) {
        final MinecraftServer server = MinecraftServer.getServer();
        return server != null && server.getPlayerList().hasActiveOrPendingConnection(playerId);
    }

    void setLocalAuthorityCheckForTest(final Predicate<UUID> check) {
        this.localAuthorityCheck = Objects.requireNonNull(check, "check");
    }

    void trackPendingRemovalForTest(final UUID playerId, final CompletableFuture<Void> removal) {
        final CompletableFuture<Void> tracked = this.pendingReplicaRemovals.merge(
            playerId,
            removal,
            CompletableFuture::allOf
        );
        tracked.whenComplete((ignored, err) -> this.pendingReplicaRemovals.remove(playerId, tracked));
    }

    boolean hasJoiningPlayerGuard(final UUID playerId) {
        return playerId != null && this.joiningPlayerGuards.contains(playerId);
    }

    int pendingReplicaRemovalCount() {
        return this.pendingReplicaRemovals.size();
    }

    /**
     * Records a local simulating player's kinematic sample on their own Folia region thread
     * (lock-free, zero network/disk I/O, {@code S-005}).
     */
    public void recordLocalPlayerSample(final ServerPlayer player) {
        if (this.closed.get() || !this.config.enabled || player == null || player.isShardReplica || !player.valid) {
            return;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(player.level());
        byte flags = 0;
        if (player.onGround()) {
            flags |= GoldLeafShardPeerTransport.KINEMATIC_FLAG_ON_GROUND;
        }
        if (player.isShiftKeyDown()) {
            flags |= GoldLeafShardPeerTransport.KINEMATIC_FLAG_SNEAKING;
        }
        if (player.isSprinting()) {
            flags |= GoldLeafShardPeerTransport.KINEMATIC_FLAG_SPRINTING;
        }
        final var entry = new GoldLeafShardPeerTransport.PlayerKinematicEntry(
            player.getUUID(),
            player.getGameProfile().name(),
            player.getX(),
            player.getY(),
            player.getZ(),
            player.getYRot(),
            player.getXRot(),
            player.getYHeadRot(),
            flags
        );
        this.localSamples.put(player.getUUID(), new LocalPlayerSample(worldId, entry, this.clockMs.getAsLong()));
    }

    /**
     * Pre-warms {@code targetShard} with an early {@code 0x15} player-state snapshot while the
     * player is approaching a shard border (e.g., inside the 32-block hysteresis deadband),
     * throttled to once every {@value #PREWARM_INTERVAL_MS} ms.
     */
    public void maybePreWarmTargetShard(final ServerPlayer player, final String targetShard) {
        if (this.closed.get() || !this.config.enabled || player == null || player.isShardReplica
            || targetShard == null || targetShard.isBlank()) {
            return;
        }
        final long now = this.clockMs.getAsLong();
        final Long last = this.lastPreWarmMs.get(player.getUUID());
        if (last != null && (now - last) < PREWARM_INTERVAL_MS) {
            return;
        }
        final RegionMigrationHook migrationHook = RegionMigrationHook.get();
        if (migrationHook == null || !migrationHook.wantsInlinePlayerStateSnapshot(player.getUUID())) {
            return;
        }
        this.lastPreWarmMs.put(player.getUUID(), now);
        try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
            final TagValueOutput output = TagValueOutput.createWithContext(reporter, player.registryAccess());
            player.saveWithoutId(output);
            final CompoundTag snapshotTag = output.buildResult();
            GoldLeafShardStateService.global().capturePlayerContributions(player, targetShard, snapshotTag);
            final byte[] encoded = PlayerStateDictionaryCodec.encode(snapshotTag);
            migrationHook.onPlayerStateSnapshotReady(player.level(), player.getUUID(), targetShard, encoded);
            this.preWarmSnapshotsEmitted.increment();
        } catch (final Exception ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed to pre-warm 0x15 snapshot for {} -> {}",
                player.getPlainTextName(),
                targetShard,
                ex
            );
        }
    }

    /**
     * Records a local sample directly for unit tests (without requiring an NMS {@link ServerPlayer}).
     */
    void recordLocalSampleForTest(
        final String worldId,
        final GoldLeafShardPeerTransport.PlayerKinematicEntry entry
    ) {
        this.localSamples.put(entry.playerId(), new LocalPlayerSample(worldId, entry, this.clockMs.getAsLong()));
    }

    /**
     * Off-tick maintenance cycle: broadcasts batched {@code 0x1C} kinematics for all local players
     * and evicts remote snapshots/replicas older than {@value #REMOTE_STALE_TTL_MS} ms.
     */
    public void runMaintenanceTick() {
        if (this.closed.get() || !this.config.enabled) {
            return;
        }
        try {
            broadcastLocalSamples();
            pruneStaleRemoteSnapshots();
            evaluateCrowdLodAcrossWorlds();
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Visibility maintenance tick failed", ex);
        }
    }

    private void broadcastLocalSamples() {
        if (this.localSamples.isEmpty()) {
            return;
        }
        final Map<String, List<GoldLeafShardPeerTransport.PlayerKinematicEntry>> byWorld = new HashMap<>();
        for (final LocalPlayerSample sample : this.localSamples.values()) {
            byWorld.computeIfAbsent(sample.worldId(), ignored -> new ArrayList<>()).add(sample.entry());
        }
        for (final var worldEntry : byWorld.entrySet()) {
            final String worldId = worldEntry.getKey();
            final List<GoldLeafShardPeerTransport.PlayerKinematicEntry> all = worldEntry.getValue();
            final int maxPerFrame = GoldLeafShardPeerTransport.MAX_KINEMATIC_BATCH_ENTRIES;
            for (int start = 0; start < all.size(); start += maxPerFrame) {
                final int end = Math.min(start + maxPerFrame, all.size());
                final int sent = this.engine.broadcastPlayerKinematics(worldId, all.subList(start, end));
                if (sent > 0) {
                    this.kinematicBatchesBroadcast.increment();
                }
            }
        }
    }

    private void pruneStaleRemoteSnapshots() {
        final long now = this.clockMs.getAsLong();
        for (final var entry : this.remoteSnapshots.entrySet()) {
            if (now - entry.getValue().lastSeenMs() >= REMOTE_STALE_TTL_MS) {
                if (this.remoteSnapshots.remove(entry.getKey(), entry.getValue())) {
                    final ServerPlayer staleReplica = this.residentReplicas.remove(entry.getKey());
                    if (staleReplica != null) {
                        scheduleRemoveReplica(staleReplica);
                    }
                    final VirtualReplicaState staleVirtual = this.ring2VirtualReplicas.remove(entry.getKey());
                    if (staleVirtual != null) {
                        despawnVirtualReplicaForAllViewers(staleVirtual);
                    }
                    this.ring3CulledIds.remove(entry.getKey());
                    this.promotedEntityIds.remove(entry.getKey());
                    if (this.config.syncTabList && !isLocallyOwnedOrJoining(entry.getKey())) {
                        broadcastTabListRemove(entry.getKey());
                    }
                }
            }
        }
    }

    private void evaluateCrowdLodAcrossWorlds() {
        final GoldLeafConfig.Sharding shardingCfg = this.engine.shardingConfig();
        if (shardingCfg == null || shardingCfg.crowdOffload == null || !shardingCfg.crowdOffload.enabled) {
            return;
        }
        if (this.localSamples.isEmpty() || (this.remoteSnapshots.isEmpty() && this.ring2VirtualReplicas.isEmpty())) {
            return;
        }
        final Map<String, double[]> worldCentroids = new HashMap<>();
        for (final LocalPlayerSample sample : this.localSamples.values()) {
            final double[] acc = worldCentroids.computeIfAbsent(sample.worldId(), ignored -> new double[3]);
            acc[0] += sample.entry().x();
            acc[1] += sample.entry().z();
            acc[2] += 1.0D;
        }
        for (final var worldEntry : worldCentroids.entrySet()) {
            final double[] acc = worldEntry.getValue();
            final int localCount = (int) acc[2];
            if (localCount > 0) {
                applyCrowdLodForObserver(worldEntry.getKey(), acc[0] / acc[2], acc[1] / acc[2], localCount);
            }
        }
    }

    /**
     * Handles an inbound {@code 0x1C} player kinematic batch off-tick (UDP receive thread).
     */
    public void onInboundKinematicBatch(final GoldLeafShardPeerTransport.PlayerKinematicBatch batch) {
        if (this.closed.get() || !this.config.enabled || batch == null) {
            return;
        }
        this.kinematicBatchesReceived.increment();
        final long now = this.clockMs.getAsLong();
        for (final GoldLeafShardPeerTransport.PlayerKinematicEntry entry : batch.entries()) {
            final UUID playerId = entry.playerId();
            if (entry.removed()) {
                this.remoteSnapshots.remove(playerId);
                final ServerPlayer replica = this.residentReplicas.remove(playerId);
                if (replica != null) {
                    scheduleRemoveReplica(replica);
                }
                final VirtualReplicaState virtual = this.ring2VirtualReplicas.remove(playerId);
                if (virtual != null) {
                    despawnVirtualReplicaForAllViewers(virtual);
                }
                this.ring3CulledIds.remove(playerId);
                this.promotedEntityIds.remove(playerId);
                if (this.config.syncTabList && !isLocallyOwnedOrJoining(playerId)) {
                    broadcastTabListRemove(playerId);
                }
                continue;
            }
            if (isLocallyOwnedOrJoining(playerId)) {
                this.ring3CulledIds.remove(playerId);
                continue;
            }
            if (this.remoteSnapshots.size() >= MAX_REMOTE_SNAPSHOTS && !this.remoteSnapshots.containsKey(playerId)) {
                continue;
            }
            final RemotePlayerSnapshot previous = this.remoteSnapshots.put(
                playerId,
                new RemotePlayerSnapshot(batch.originShardId(), batch.worldId(), entry, now)
            );
            if (previous == null && this.config.syncTabList) {
                broadcastTabListAdd(playerId, entry.playerName());
            }
            if (this.config.maxVisibleShadowPlayers > 0
                && !this.ring2VirtualReplicas.containsKey(playerId)
                && !this.ring3CulledIds.contains(playerId)
                && !isRing1SaturatedByLocalCrowd()) {
                dispatchReplicaUpdateIfLiveServer(batch.originShardId(), batch.worldId(), entry);
            }
        }
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private void dispatchReplicaUpdateIfLiveServer(
        final String originShardId,
        final String worldId,
        final GoldLeafShardPeerTransport.PlayerKinematicEntry entry
    ) {
        if (isLocallyOwnedOrJoining(entry.playerId())) {
            return;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        final ServerLevel level = resolveLevel(server, worldId);
        if (level == null) {
            return;
        }
        final boolean hasExistingReplica = this.residentReplicas.containsKey(entry.playerId());
        if (!hasExistingReplica && !isWithinViewDistanceOfAnyLocalPlayer(worldId, entry.x(), entry.z())) {
            return;
        }
        final int chunkX = (int) Math.floor(entry.x()) >> 4;
        final int chunkZ = (int) Math.floor(entry.z()) >> 4;
        try {
            RegionizedServer.getInstance().taskQueue.queueTickTaskQueue(
                level,
                chunkX,
                chunkZ,
                () -> applyReplicaUpdateOnRegionThread(server, level, originShardId, entry)
            );
        } catch (final RuntimeException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed to dispatch replica update for {} at ({},{})",
                entry.playerName(),
                chunkX,
                chunkZ,
                ex
            );
        }
    }

    boolean isRing1SaturatedByLocalCrowd() {
        final GoldLeafConfig.Sharding shardingCfg = this.engine.shardingConfig();
        return shardingCfg != null
            && shardingCfg.crowdOffload != null
            && shardingCfg.crowdOffload.enabled
            && this.localSamples.size() >= Math.max(0, shardingCfg.crowdOffload.ring1MaxLiveReplicas);
    }

    private void applyReplicaUpdateOnRegionThread(
        final MinecraftServer server,
        final ServerLevel level,
        final String originShardId,
        final GoldLeafShardPeerTransport.PlayerKinematicEntry entry
    ) {
        if (this.closed.get()
            || isLocallyOwnedOrJoining(entry.playerId())
            || this.ring2VirtualReplicas.containsKey(entry.playerId())
            || this.ring3CulledIds.contains(entry.playerId())
            || isRing1SaturatedByLocalCrowd()) {
            return;
        }
        final int chunkX = (int) Math.floor(entry.x()) >> 4;
        final int chunkZ = (int) Math.floor(entry.z()) >> 4;
        if (level.getChunkIfLoaded(chunkX, chunkZ) == null) {
            return;
        }
        final ServerPlayer existing = this.residentReplicas.get(entry.playerId());
        if (existing != null) {
            if (existing.isRemoved() || !existing.isShardReplica) {
                this.residentReplicas.remove(entry.playerId(), existing);
            } else if (existing.level() == level && TickThread.isTickThreadFor(existing)) {
                applyKinematicsToReplica(existing, originShardId, entry);
                return;
            } else {
                this.residentReplicas.remove(entry.playerId(), existing);
                scheduleRemoveReplica(existing);
                return;
            }
        }
        if (this.residentReplicas.size() >= this.config.maxVisibleShadowPlayers) {
            return;
        }
        if (!isWithinViewDistanceOfAnyLocalPlayer(GoldLeafShardLeaseTable.resolveWorldId(level), entry.x(), entry.z())) {
            return;
        }
        final GameProfile profile = new GameProfile(entry.playerId(), entry.playerName());
        final ServerPlayer replica = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        final Integer preservedEntityId = this.promotedEntityIds.remove(entry.playerId());
        if (preservedEntityId != null) {
            // Zero-flicker Ring 2 -> Ring 1 promotion: reuse the exact virtual client entityId (ADR-036 A.6).
            replica.setId(preservedEntityId);
        }
        replica.isShardReplica = true;
        replica.shardReplicaOwner = originShardId;
        applyKinematicsToReplica(replica, originShardId, entry);
        final ServerPlayer race = this.residentReplicas.putIfAbsent(entry.playerId(), replica);
        if (race != null) {
            return;
        }
        level.addReplicaPlayer(replica);
        if (!replica.valid || !replica.inWorld) {
            // Do not retain an unattached replica whose EntityScheduler has no ticking region (S-002).
            this.residentReplicas.remove(entry.playerId(), replica);
            replica.retireScheduler();
            replica.getBukkitEntity().packetProcessor.close();
            return;
        }
        broadcastTabListAdd(entry.playerId(), entry.playerName());
    }

    private static void applyKinematicsToReplica(
        final ServerPlayer replica,
        final String originShardId,
        final GoldLeafShardPeerTransport.PlayerKinematicEntry entry
    ) {
        replica.shardReplicaOwner = originShardId;
        replica.absSnapTo(entry.x(), entry.y(), entry.z(), entry.yRot(), entry.xRot());
        replica.setYHeadRot(entry.yHeadRot());
        replica.setOnGround(entry.onGround());
        replica.setShiftKeyDown(entry.sneaking());
        replica.setSprinting(entry.sprinting());
    }

    /**
     * Ensures no stale resident replica for {@code playerId} exists in a different Folia region or
     * world before {@code PrepareSpawnTask} spawns the player at {@code spawnChunk}. If a replica
     * already lives in {@code spawnLevel} at the same region section, it is left intact for
     * in-place promotion.
     */
    public CompletableFuture<Void> ensureNoCrossRegionReplicaConflict(
        final @Nullable ServerLevel spawnLevel,
        final UUID playerId,
        final net.minecraft.world.level.ChunkPos spawnChunk
    ) {
        return ensureNoCrossRegionReplicaConflict(spawnLevel, playerId, spawnChunk, -1);
    }

    /**
     * Ensures no stale, cross-region, entityId-mismatched, or orphaned resident replica for
     * {@code playerId} remains in {@code spawnLevel} before {@code PrepareSpawnTask} enters
     * {@code Ready} ({@code F-001}, {@code S-002}, {@code goldleaf-ADR-036}).
     */
    public CompletableFuture<Void> ensureNoCrossRegionReplicaConflict(
        final @Nullable ServerLevel spawnLevel,
        final UUID playerId,
        final net.minecraft.world.level.ChunkPos spawnChunk,
        final int desiredClientEntityId
    ) {
        if (playerId == null) {
            return CompletableFuture.completedFuture(null);
        }
        markJoiningPlayerGuard(playerId);

        CompletableFuture<Void> barrier = this.pendingReplicaRemovals.get(playerId);

        final ServerPlayer tracked = this.residentReplicas.get(playerId);
        if (tracked != null && !tracked.isRemoved()) {
            final boolean entityIdMatches = desiredClientEntityId <= 0 || tracked.getId() == desiredClientEntityId;
            if (!tracked.isShardReplica || !entityIdMatches || !isSameFoliaRegion(spawnLevel, tracked, spawnChunk)) {
                this.residentReplicas.remove(playerId, tracked);
                final CompletableFuture<Void> removal = scheduleRemoveReplica(tracked);
                barrier = barrier == null ? removal : CompletableFuture.allOf(barrier, removal);
            }
        } else if (tracked != null) {
            this.residentReplicas.remove(playerId, tracked);
        }

        if (spawnLevel != null) {
            final Entity worldEntity = spawnLevel.getEntity(playerId);
            if (worldEntity instanceof ServerPlayer worldReplica
                && worldReplica.isShardReplica
                && worldReplica != tracked
                && !worldReplica.isRemoved()) {
                this.residentReplicas.remove(playerId, worldReplica);
                final CompletableFuture<Void> removal = scheduleRemoveReplica(worldReplica);
                barrier = barrier == null ? removal : CompletableFuture.allOf(barrier, removal);
            }
        }

        return barrier != null ? barrier : CompletableFuture.completedFuture(null);
    }

    private static boolean isSameFoliaRegion(
        final @Nullable ServerLevel spawnLevel,
        final ServerPlayer existing,
        final net.minecraft.world.level.ChunkPos spawnChunk
    ) {
        if (spawnLevel == null || existing.level() != spawnLevel) {
            return false;
        }
        if (spawnLevel.regioniser != null) {
            final var existingRegion = spawnLevel.regioniser.getRegionAtUnsynchronised(
                existing.chunkPosition().x(),
                existing.chunkPosition().z()
            );
            final var spawnRegion = spawnLevel.regioniser.getRegionAtUnsynchronised(
                spawnChunk.x(),
                spawnChunk.z()
            );
            if (existingRegion != null && spawnRegion != null) {
                return existingRegion == spawnRegion;
            }
        }
        final int rawShift = io.papermc.paper.threadedregions.TickRegions.getRegionChunkShift();
        final int shift = rawShift >= 31 ? 4 : rawShift;
        return (existing.chunkPosition().x() >> shift) == (spawnChunk.x() >> shift)
            && (existing.chunkPosition().z() >> shift) == (spawnChunk.z() >> shift);
    }

    /**
     * Claims an existing resident replica {@link ServerPlayer} for in-place promotion on the
     * destination shard's Folia region thread during {@code PrepareSpawnTask.Ready#spawn}.
     *
     * <p>If a live replica exists in {@code targetLevel} on the current tick thread, it is
     * promoted in place (preserving entity ID and {@code ChunkMap} tracking with zero flicker for
     * nearby viewers). If a replica exists on another region/world, it is scheduled for removal
     * and {@code null} is returned so the caller spawns a fresh {@link ServerPlayer}.</p>
     */
    public @Nullable ServerPlayer claimResidentReplicaForPromotion(
        final ServerLevel targetLevel,
        final UUID playerId
    ) {
        return claimResidentReplicaForPromotion(targetLevel, playerId, -1);
    }

    /**
     * Claims an existing resident replica {@link ServerPlayer} for in-place promotion only when its
     * entity ID matches {@code desiredClientEntityId} (or {@code desiredClientEntityId <= 0}),
     * ensuring seamless transfers never silently change the client's {@code LocalPlayer} entity ID
     * ({@code goldleaf-ADR-036}, {@code S-002}).
     */
    public @Nullable ServerPlayer claimResidentReplicaForPromotion(
        final ServerLevel targetLevel,
        final UUID playerId,
        final int desiredClientEntityId
    ) {
        if (playerId == null) {
            return null;
        }
        this.remoteSnapshots.remove(playerId);
        final ServerPlayer replica = this.residentReplicas.remove(playerId);
        if (replica == null) {
            return null;
        }
        final boolean entityIdMatches = desiredClientEntityId <= 0 || replica.getId() == desiredClientEntityId;
        if (entityIdMatches
            && replica.level() == targetLevel
            && !replica.isRemoved()
            && replica.isShardReplica
            && TickThread.isTickThreadFor(replica)) {
            // Keep replica.isShardReplica=true until ServerLevel#promoteReplicaPlayer re-adds the
            // player to NearbyPlayers; otherwise PrepareSpawnTask's player.load()/snapTo() across
            // a chunk boundary invokes NearbyPlayers#tickPlayer before addPlayer (GLF-7).
            replica.shardReplicaOwner = null;
            replica.wasPromotedFromShardReplica = true;
            replica.resetDisconnectedState();
            this.replicasPromotedInPlace.increment();
            return replica;
        }
        scheduleRemoveReplica(replica);
        return null;
    }

    /**
     * Demotes a handed-off local {@link ServerPlayer} into a resident replica in place on the
     * origin shard's Folia region thread during {@code PlayerList#remove}, keeping the entity
     * tracked in {@code ChunkMap} so nearby viewers never see a despawn flicker as the player
     * continues walking on the destination shard.
     */
    public boolean demotePlayerToReplica(final ServerPlayer player) {
        if (this.closed.get() || !this.config.enabled || player == null
            || player.isRemoved() || !TickThread.isTickThreadFor(player)) {
            return false;
        }
        final UUID playerId = player.getUUID();
        this.joiningPlayerGuards.remove(playerId);
        this.localSamples.remove(playerId);
        this.lastPreWarmMs.remove(playerId);
        if (this.config.maxVisibleShadowPlayers <= 0
            || this.residentReplicas.size() >= this.config.maxVisibleShadowPlayers) {
            return false;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(player.level());
        player.level().demotePlayerToReplica(player);
        player.shardReplicaOwner = "remote";
        final ServerPlayer previous = this.residentReplicas.put(playerId, player);
        if (previous != null && previous != player) {
            scheduleRemoveReplica(previous);
        }
        byte flags = 0;
        if (player.onGround()) {
            flags |= GoldLeafShardPeerTransport.KINEMATIC_FLAG_ON_GROUND;
        }
        if (player.isShiftKeyDown()) {
            flags |= GoldLeafShardPeerTransport.KINEMATIC_FLAG_SNEAKING;
        }
        if (player.isSprinting()) {
            flags |= GoldLeafShardPeerTransport.KINEMATIC_FLAG_SPRINTING;
        }
        final var entry = new GoldLeafShardPeerTransport.PlayerKinematicEntry(
            playerId,
            player.getGameProfile().name(),
            player.getX(),
            player.getY(),
            player.getZ(),
            player.getYRot(),
            player.getXRot(),
            player.getYHeadRot(),
            flags
        );
        this.remoteSnapshots.put(playerId, new RemotePlayerSnapshot("remote", worldId, entry, this.clockMs.getAsLong()));
        this.playersDemotedInPlace.increment();
        return true;
    }

    /**
     * Forwards damage dealt to a resident replica {@link ServerPlayer} across the seam to the
     * victim's authoritative shard via {@code 0x12} ({@code FRAME_COMBAT_ARBITRATION}).
     */
    public boolean forwardReplicaDamageIntent(
        final ServerLevel world,
        final UUID victimId,
        final @Nullable UUID attackerId,
        final @Nullable String targetShardId,
        final float damage,
        final String damageType
    ) {
        if (this.closed.get() || !this.config.enabled || victimId == null || damage <= 0.0F) {
            return false;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(world);
        final var intent = new GoldLeafShardPeerTransport.CombatArbitration(
            worldId,
            victimId,
            attackerId,
            damage,
            damageType != null ? damageType : "generic",
            false,
            false
        );
        final byte[] frame = GoldLeafShardPeerTransport.encodeCombatArbitration(intent);
        if (targetShardId != null && !targetShardId.isBlank() && !"remote".equals(targetShardId)) {
            return this.engine.transport().sendFrame(targetShardId, frame);
        }
        return this.engine.transport().broadcastFrame(frame) > 0;
    }

    /**
     * Cleans up local sampling state on player disconnect and broadcasts a {@code FLAG_REMOVED}
     * {@code 0x1C} frame when the disconnect is a real quit (not a cross-shard handoff).
     */
    public void onLocalPlayerDisconnected(final ServerPlayer player, final boolean handedOff) {
        if (player == null) {
            return;
        }
        final UUID playerId = player.getUUID();
        this.joiningPlayerGuards.remove(playerId);
        this.ring3CulledIds.remove(playerId);
        final LocalPlayerSample removed = this.localSamples.remove(playerId);
        this.lastPreWarmMs.remove(playerId);
        if (!handedOff && !this.closed.get() && this.config.enabled) {
            final String worldId = removed != null
                ? removed.worldId()
                : GoldLeafShardLeaseTable.resolveWorldId(player.level());
            final var tombstone = new GoldLeafShardPeerTransport.PlayerKinematicEntry(
                playerId,
                player.getGameProfile().name(),
                player.getX(),
                player.getY(),
                player.getZ(),
                player.getYRot(),
                player.getXRot(),
                player.getYHeadRot(),
                GoldLeafShardPeerTransport.KINEMATIC_FLAG_REMOVED
            );
            this.engine.broadcastPlayerKinematics(worldId, List.of(tombstone));
        }
    }

    /**
     * Sends {@link ClientboundPlayerInfoUpdatePacket} entries for all currently active remote
     * players to a newly joined local player so their tab-list and replica rendering are ready.
     */
    public void sendActiveReplicasToJoiningPlayer(final ServerPlayer joiningPlayer) {
        if (this.closed.get() || !this.config.enabled || !this.config.syncTabList
            || joiningPlayer == null || joiningPlayer.connection == null) {
            return;
        }
        final List<ClientboundPlayerInfoUpdatePacket.Entry> entries = new ArrayList<>();
        for (final RemotePlayerSnapshot snapshot : this.remoteSnapshots.values()) {
            final UUID remoteId = snapshot.entry().playerId();
            if (remoteId.equals(joiningPlayer.getUUID()) || this.localSamples.containsKey(remoteId)) {
                continue;
            }
            entries.add(createReplicaInfoEntry(remoteId, snapshot.entry().playerName()));
        }
        if (!entries.isEmpty()) {
            joiningPlayer.connection.send(new ClientboundPlayerInfoUpdatePacket(REPLICA_INFO_ACTIONS, entries));
        }
    }

    public static ClientboundPlayerInfoUpdatePacket createReplicaInfoPacket(final ServerPlayer replica) {
        return createReplicaInfoPacket(replica.getUUID(), replica.getGameProfile().name());
    }

    public static ClientboundPlayerInfoUpdatePacket createReplicaInfoPacket(final UUID playerId, final String name) {
        return new ClientboundPlayerInfoUpdatePacket(REPLICA_INFO_ACTIONS, createReplicaInfoEntry(playerId, name));
    }

    private static ClientboundPlayerInfoUpdatePacket.Entry createReplicaInfoEntry(
        final UUID playerId,
        final String name
    ) {
        final String safeName = (name != null && !name.isBlank()) ? name : "Player";
        return new ClientboundPlayerInfoUpdatePacket.Entry(
            playerId,
            new GameProfile(playerId, safeName),
            true,
            0,
            GameType.SURVIVAL,
            null,
            true,
            0,
            null
        );
    }

    boolean isWithinViewDistanceOfAnyLocalPlayer(final String worldId, final double x, final double z) {
        final double maxDistSq = (double) this.config.viewDistanceBlocks * (double) this.config.viewDistanceBlocks;
        for (final LocalPlayerSample local : this.localSamples.values()) {
            if (!worldId.equals(local.worldId())) {
                continue;
            }
            final double dx = local.entry().x() - x;
            final double dz = local.entry().z() - z;
            if ((dx * dx + dz * dz) <= maxDistSq) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable ServerLevel resolveLevel(final MinecraftServer server, final String worldId) {
        for (final ServerLevel level : server.getAllLevels()) {
            if (worldId.equals(GoldLeafShardLeaseTable.resolveWorldId(level))) {
                return level;
            }
        }
        return null;
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private static void broadcastTabListAdd(final UUID playerId, final String name) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        final ClientboundPlayerInfoUpdatePacket packet = createReplicaInfoPacket(playerId, name);
        for (final ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            if (viewer != null && !viewer.isShardReplica && !viewer.getUUID().equals(playerId) && viewer.connection != null) {
                viewer.connection.send(packet);
            }
        }
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private static void broadcastTabListRemove(final UUID playerId) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        final ClientboundPlayerInfoRemovePacket packet = new ClientboundPlayerInfoRemovePacket(List.of(playerId));
        for (final ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            if (viewer != null && !viewer.isShardReplica && !viewer.getUUID().equals(playerId) && viewer.connection != null) {
                viewer.connection.send(packet);
            }
        }
    }

    private CompletableFuture<Void> scheduleRemoveReplica(final ServerPlayer replica) {
        if (replica == null || replica.isRemoved()) {
            return CompletableFuture.completedFuture(null);
        }
        if (!replica.valid || !replica.inWorld) {
            // Replica is not attached to EntityLookup / any ticking region; return completed so callers never hang (S-002).
            return CompletableFuture.completedFuture(null);
        }
        if (TickThread.isTickThreadFor(replica)) {
            replica.level().removeReplicaPlayer(replica);
            return CompletableFuture.completedFuture(null);
        }
        final UUID playerId = replica.getUUID();
        final CompletableFuture<Void> removal = new CompletableFuture<>();
        final CompletableFuture<Void> tracked = this.pendingReplicaRemovals.merge(
            playerId,
            removal,
            CompletableFuture::allOf
        );
        tracked.whenComplete((ignored, err) -> this.pendingReplicaRemovals.remove(playerId, tracked));
        final boolean scheduled = replica.getBukkitEntity().taskScheduler.schedule(
            (final Entity scheduledEntity) -> {
                try {
                    if (scheduledEntity instanceof ServerPlayer sp && sp.isShardReplica && !sp.isRemoved()) {
                        sp.level().removeReplicaPlayer(sp);
                    }
                } finally {
                    removal.complete(null);
                }
            },
            (final Entity ignored) -> removal.complete(null),
            1L
        );
        if (!scheduled) {
            removal.complete(null);
        }
        return tracked;
    }

    /**
     * Evaluates 3-ring interest LOD ({@code goldleaf-ADR-036} §3.3.3, A.6) for remote players in
     * {@code worldId} relative to an observer at {@code (observerX, observerZ)}, managing Ring 2
     * packet-only virtual entities at {@code ring2UpdateHz} and preserving {@code entityId} across
     * Ring 1 &lt;-&gt; Ring 2 transitions for zero despawn/respawn flicker.
     */
    public CrowdOffloadCoordinator.LodPlan applyCrowdLodForObserver(
        final String worldId,
        final double observerX,
        final double observerZ,
        final int localSameShardPlayers
    ) {
        Objects.requireNonNull(worldId, "worldId");
        final GoldLeafConfig.Sharding shardingCfg = this.engine.shardingConfig();
        final GoldLeafConfig.Sharding.CrowdOffload co = shardingCfg != null ? shardingCfg.crowdOffload : null;
        final int ring1Cap = co != null ? co.ring1MaxLiveReplicas : 40;
        final int ring2Cap = co != null ? co.ring2MaxDecimatedPlayers : 120;
        final int ring2Hz = co != null ? Math.max(1, co.ring2UpdateHz) : 4;
        final int maxBytesPerSec = co != null ? co.perObserverMaxBytesPerSec : 32_768;
        final double maxDistSq = (double) this.config.viewDistanceBlocks * (double) this.config.viewDistanceBlocks;

        final List<CrowdOffloadCoordinator.ObserverTarget> targets = new ArrayList<>();
        final Set<UUID> previouslyVisible = new HashSet<>();
        for (final RemotePlayerSnapshot snap : this.remoteSnapshots.values()) {
            if (!worldId.equals(snap.worldId())) {
                continue;
            }
            final double dx = snap.entry().x() - observerX;
            final double dz = snap.entry().z() - observerZ;
            final double distSq = dx * dx + dz * dz;
            if (distSq > maxDistSq) {
                continue;
            }
            final UUID id = snap.entry().playerId();
            targets.add(new CrowdOffloadCoordinator.ObserverTarget(id, snap.entry().x(), snap.entry().z(), false));
            if (this.residentReplicas.containsKey(id) || this.ring2VirtualReplicas.containsKey(id)) {
                previouslyVisible.add(id);
            }
        }

        final CrowdOffloadCoordinator.LodPlan plan = CrowdOffloadCoordinator.classifyKinematics3RingLod(
            observerX,
            observerZ,
            localSameShardPlayers,
            targets,
            ring1Cap,
            ring2Cap,
            ring2Hz,
            maxBytesPerSec,
            previouslyVisible
        );

        final long now = this.clockMs.getAsLong();
        final long minIntervalMs = Math.max(1L, 1_000L / ring2Hz);

        // Ring 2/3 -> Ring 1 promotion: preserve client entityId so ServerPlayer upgrades in place.
        for (final UUID ring1Id : plan.ring1Live()) {
            final boolean wasRing3 = this.ring3CulledIds.remove(ring1Id);
            final VirtualReplicaState promoted = this.ring2VirtualReplicas.remove(ring1Id);
            if (promoted != null) {
                this.promotedEntityIds.put(ring1Id, promoted.entityId());
                this.ring2ToRing1Promotions.increment();
                final RemotePlayerSnapshot snap = this.remoteSnapshots.get(ring1Id);
                if (snap != null) {
                    dispatchReplicaUpdateIfLiveServer(snap.originShardId(), snap.worldId(), snap.entry());
                }
            } else if (wasRing3 && !this.residentReplicas.containsKey(ring1Id)) {
                final RemotePlayerSnapshot snap = this.remoteSnapshots.get(ring1Id);
                if (snap != null) {
                    dispatchReplicaUpdateIfLiveServer(snap.originShardId(), snap.worldId(), snap.entry());
                }
            }
        }

        // Ring 2 decimated packet-only virtual entities (and Ring 1 -> Ring 2 demotion).
        for (final UUID ring2Id : plan.ring2Decimated()) {
            this.ring3CulledIds.remove(ring2Id);
            final RemotePlayerSnapshot snap = this.remoteSnapshots.get(ring2Id);
            if (snap == null) {
                continue;
            }
            VirtualReplicaState virtual = this.ring2VirtualReplicas.get(ring2Id);
            if (virtual == null) {
                final ServerPlayer demotedRing1 = this.residentReplicas.remove(ring2Id);
                final int entityId;
                if (demotedRing1 != null) {
                    entityId = demotedRing1.getId();
                    scheduleRemoveReplica(demotedRing1);
                    this.ring1ToRing2Demotions.increment();
                } else {
                    entityId = allocateVirtualEntityId(worldId);
                }
                virtual = new VirtualReplicaState(
                    entityId,
                    ring2Id,
                    snap.entry().playerName(),
                    worldId,
                    snap.entry(),
                    now
                );
                this.ring2VirtualReplicas.put(ring2Id, virtual);
                this.ring2VirtualSpawns.increment();
                broadcastVirtualReplicaSpawnOrMove(virtual, now, minIntervalMs, true);
            } else {
                virtual.updateFrom(snap.entry());
                if ((now - virtual.lastPacketSentMs) >= minIntervalMs) {
                    virtual.lastPacketSentMs = now;
                    this.ring2VirtualUpdates.increment();
                    broadcastVirtualReplicaSpawnOrMove(virtual, now, minIntervalMs, false);
                }
            }
        }

        // Ring 3 culling: track culled IDs so 10 Hz inbound 0x1C batches never re-spawn Ring 1 entities.
        for (final UUID culledId : plan.ring3Culled()) {
            this.ring3CulledIds.add(culledId);
            final VirtualReplicaState virtual = this.ring2VirtualReplicas.remove(culledId);
            if (virtual != null) {
                despawnVirtualReplicaForAllViewers(virtual);
            }
            final ServerPlayer ring1 = this.residentReplicas.remove(culledId);
            if (ring1 != null) {
                scheduleRemoveReplica(ring1);
            }
            this.promotedEntityIds.remove(culledId);
        }

        return plan;
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private int allocateVirtualEntityId(final String worldId) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server != null) {
            final ServerLevel level = resolveLevel(server, worldId);
            if (level != null) {
                return level.getNextEntityId();
            }
        }
        return HEADLESS_VIRTUAL_ENTITY_IDS.incrementAndGet();
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private void broadcastVirtualReplicaSpawnOrMove(
        final VirtualReplicaState virtual,
        final long now,
        final long minIntervalMs,
        final boolean forceSpawn
    ) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        final double maxDistSq = (double) this.config.viewDistanceBlocks * (double) this.config.viewDistanceBlocks;
        final boolean hasDelta = virtual.hasKinematicDelta();
        ClientboundAddEntityPacket addPkt = null;
        ClientboundTeleportEntityPacket movePkt = null;
        ClientboundPlayerInfoUpdatePacket infoPkt = null;

        for (final ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            if (viewer == null || viewer.isShardReplica || viewer.connection == null
                || viewer.getUUID().equals(virtual.playerId())) {
                continue;
            }
            if (!virtual.worldId().equals(GoldLeafShardLeaseTable.resolveWorldId(viewer.level()))) {
                continue;
            }
            final double dx = viewer.getX() - virtual.x;
            final double dz = viewer.getZ() - virtual.z;
            if ((dx * dx + dz * dz) > maxDistSq) {
                if (virtual.viewers.remove(viewer.getUUID())) {
                    viewer.connection.send(new ClientboundRemoveEntitiesPacket(virtual.entityId()));
                }
                continue;
            }
            if (virtual.viewers.add(viewer.getUUID()) || forceSpawn) {
                if (infoPkt == null) {
                    infoPkt = createReplicaInfoPacket(virtual.playerId(), virtual.playerName());
                }
                if (addPkt == null) {
                    addPkt = new ClientboundAddEntityPacket(
                        virtual.entityId(),
                        virtual.playerId(),
                        virtual.x,
                        virtual.y,
                        virtual.z,
                        virtual.xRot,
                        virtual.yRot,
                        viewer.getType(),
                        0,
                        Vec3.ZERO,
                        virtual.yHeadRot
                    );
                }
                viewer.connection.send(infoPkt);
                viewer.connection.send(addPkt);
            } else if (hasDelta) {
                if (movePkt == null) {
                    movePkt = ClientboundTeleportEntityPacket.teleport(
                        virtual.entityId(),
                        new PositionMoveRotation(new Vec3(virtual.x, virtual.y, virtual.z), Vec3.ZERO, virtual.yRot, virtual.xRot),
                        Set.of(),
                        virtual.onGround
                    );
                }
                viewer.connection.send(movePkt);
            }
        }
        virtual.markPositionSent();
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private static void despawnVirtualReplicaForAllViewers(final VirtualReplicaState virtual) {
        if (virtual.viewers.isEmpty()) {
            return;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            virtual.viewers.clear();
            return;
        }
        final ClientboundRemoveEntitiesPacket removePkt = new ClientboundRemoveEntitiesPacket(virtual.entityId());
        for (final UUID viewerId : virtual.viewers) {
            final ServerPlayer viewer = server.getPlayerList().getPlayer(viewerId);
            if (viewer != null && viewer.connection != null) {
                viewer.connection.send(removePkt);
            }
        }
        virtual.viewers.clear();
    }

    public @Nullable VirtualReplicaState getRing2VirtualReplica(final UUID playerId) {
        return playerId != null ? this.ring2VirtualReplicas.get(playerId) : null;
    }

    public int ring2VirtualReplicaCount() {
        return this.ring2VirtualReplicas.size();
    }

    public int ring3CulledCount() {
        return this.ring3CulledIds.size();
    }

    public boolean isRing3Culled(final UUID playerId) {
        return playerId != null && this.ring3CulledIds.contains(playerId);
    }

    public @Nullable Integer peekPromotedEntityId(final UUID playerId) {
        return playerId != null ? this.promotedEntityIds.get(playerId) : null;
    }

    public long ring2VirtualSpawns() {
        return this.ring2VirtualSpawns.sum();
    }

    public long ring2VirtualUpdates() {
        return this.ring2VirtualUpdates.sum();
    }

    public long ring2ToRing1Promotions() {
        return this.ring2ToRing1Promotions.sum();
    }

    public long ring1ToRing2Demotions() {
        return this.ring1ToRing2Demotions.sum();
    }

    public @Nullable RemotePlayerSnapshot getRemoteSnapshot(final UUID playerId) {
        return this.remoteSnapshots.get(playerId);
    }

    public int remoteSnapshotCount() {
        return this.remoteSnapshots.size();
    }

    public int residentReplicaCount() {
        return this.residentReplicas.size();
    }

    public long kinematicBatchesBroadcast() {
        return this.kinematicBatchesBroadcast.sum();
    }

    public long kinematicBatchesReceived() {
        return this.kinematicBatchesReceived.sum();
    }

    public long replicasPromotedInPlace() {
        return this.replicasPromotedInPlace.sum();
    }

    public long playersDemotedInPlace() {
        return this.playersDemotedInPlace.sum();
    }

    public long preWarmSnapshotsEmitted() {
        return this.preWarmSnapshotsEmitted.sum();
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        if (active == this) {
            active = null;
        }
        this.engine.setPlayerKinematicsListener(null);
        if (this.scheduler != null) {
            this.scheduler.shutdownNow();
        }
        for (final ServerPlayer replica : this.residentReplicas.values()) {
            scheduleRemoveReplica(replica);
        }
        for (final VirtualReplicaState virtual : this.ring2VirtualReplicas.values()) {
            despawnVirtualReplicaForAllViewers(virtual);
        }
        this.ring2VirtualReplicas.clear();
        this.ring3CulledIds.clear();
        this.promotedEntityIds.clear();
        this.residentReplicas.clear();
        this.remoteSnapshots.clear();
        this.localSamples.clear();
        this.lastPreWarmMs.clear();
        this.joiningPlayerGuards.clear();
        this.pendingReplicaRemovals.clear();
    }
}
