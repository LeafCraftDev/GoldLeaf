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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.TagValueOutput;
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

    private final GoldLeafShardEngine engine;
    private final GoldLeafConfig.Sharding.Visibility config;
    private final LongSupplier clockMs;
    private final @Nullable ScheduledExecutorService scheduler;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final ConcurrentHashMap<UUID, LocalPlayerSample> localSamples = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, RemotePlayerSnapshot> remoteSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ServerPlayer> residentReplicas = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastPreWarmMs = new ConcurrentHashMap<>();

    private final LongAdder kinematicBatchesBroadcast = new LongAdder();
    private final LongAdder kinematicBatchesReceived = new LongAdder();
    private final LongAdder replicasPromotedInPlace = new LongAdder();
    private final LongAdder playersDemotedInPlace = new LongAdder();
    private final LongAdder preWarmSnapshotsEmitted = new LongAdder();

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
                    if (this.config.syncTabList && !this.localSamples.containsKey(entry.getKey())) {
                        broadcastTabListRemove(entry.getKey());
                    }
                }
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
                if (this.config.syncTabList && !this.localSamples.containsKey(playerId)) {
                    broadcastTabListRemove(playerId);
                }
                continue;
            }
            if (this.localSamples.containsKey(playerId)) {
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
            if (this.config.maxVisibleShadowPlayers > 0) {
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

    private void applyReplicaUpdateOnRegionThread(
        final MinecraftServer server,
        final ServerLevel level,
        final String originShardId,
        final GoldLeafShardPeerTransport.PlayerKinematicEntry entry
    ) {
        if (this.closed.get() || this.localSamples.containsKey(entry.playerId())) {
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
        replica.isShardReplica = true;
        replica.shardReplicaOwner = originShardId;
        applyKinematicsToReplica(replica, originShardId, entry);
        final ServerPlayer race = this.residentReplicas.putIfAbsent(entry.playerId(), replica);
        if (race != null) {
            return;
        }
        broadcastTabListAdd(entry.playerId(), entry.playerName());
        level.addReplicaPlayer(replica);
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
    public java.util.concurrent.CompletableFuture<Void> ensureNoCrossRegionReplicaConflict(
        final ServerLevel spawnLevel,
        final UUID playerId,
        final net.minecraft.world.level.ChunkPos spawnChunk
    ) {
        final ServerPlayer existing = this.residentReplicas.get(playerId);
        if (existing == null || existing.isRemoved()) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        final int rawShift = io.papermc.paper.threadedregions.TickRegions.getRegionChunkShift();
        final int shift = rawShift >= 31 ? 4 : rawShift;
        final boolean sameRegion = existing.level() == spawnLevel
            && (existing.chunkPosition().x() >> shift) == (spawnChunk.x() >> shift)
            && (existing.chunkPosition().z() >> shift) == (spawnChunk.z() >> shift);
        if (sameRegion) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        this.residentReplicas.remove(playerId, existing);
        final java.util.concurrent.CompletableFuture<Void> removed = new java.util.concurrent.CompletableFuture<>();
        final boolean scheduled = existing.getBukkitEntity().taskScheduler.schedule(
            (final Entity e) -> {
                try {
                    if (e instanceof ServerPlayer sp && sp.isShardReplica && !sp.isRemoved()) {
                        sp.level().removeReplicaPlayer(sp);
                    }
                } finally {
                    removed.complete(null);
                }
            },
            (final Entity ignored) -> removed.complete(null),
            1L
        );
        if (!scheduled) {
            removed.complete(null);
        }
        return removed;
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
        if (playerId == null) {
            return null;
        }
        this.remoteSnapshots.remove(playerId);
        final ServerPlayer replica = this.residentReplicas.remove(playerId);
        if (replica == null) {
            return null;
        }
        if (replica.level() == targetLevel
            && !replica.isRemoved()
            && replica.isShardReplica
            && TickThread.isTickThreadFor(replica)) {
            replica.isShardReplica = false;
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

    private static void scheduleRemoveReplica(final ServerPlayer replica) {
        if (replica.isRemoved()) {
            return;
        }
        if (TickThread.isTickThreadFor(replica)) {
            replica.level().removeReplicaPlayer(replica);
        } else {
            replica.getBukkitEntity().taskScheduler.schedule(
                (final Entity scheduled) -> {
                    if (scheduled instanceof ServerPlayer sp && sp.isShardReplica && !sp.isRemoved()) {
                        sp.level().removeReplicaPlayer(sp);
                    }
                },
                null,
                1L
            );
        }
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
        this.residentReplicas.clear();
        this.remoteSnapshots.clear();
        this.localSamples.clear();
        this.lastPreWarmMs.clear();
    }
}
