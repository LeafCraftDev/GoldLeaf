package dev.leafcraft.goldleaf.sharding;

import ca.spottedleaf.common.time.TickData;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.ShardedColdStorageCoordinator;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.DirtyVoxelHaloSink;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.TickPriority;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Production Layer 2 hook wiring for {@link GoldLeafShardEngine} and
 * {@link ShardedColdStorageCoordinator} ({@code goldleaf-ADR-001} Stage 4,
 * {@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Connects inbound LSHD peer frames ({@code 0x10} halo voxels, {@code 0x11} cross-seam
 * scheduled ticks, {@code 0x12} combat arbitration, {@code 0x17} authoritative block actions,
 * and {@code 0x19}/{@code 0x1A} peer {@code .lca} delta sync) to Folia region threads and
 * off-tick I/O workers, and drives periodic {@code 0x15} ARQ retries plus {@code 0x18}
 * subscription TTL heartbeats.</p>
 */
public final class ShardingProductionHooks implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(ShardingProductionHooks.class);

    public static final long DEFAULT_ARQ_RETRY_INTERVAL_MS = 100L;
    public static final long DEFAULT_HEARTBEAT_INTERVAL_MS = 2_000L;
    public static final long DEFAULT_PLAYER_CHECKPOINT_INTERVAL_MS = 3_000L;
    public static final long DEFAULT_BACKUP_MIRROR_SYNC_INTERVAL_MS = 30_000L;
    public static final long DEFAULT_SUBSCRIPTION_RENEW_INTERVAL_MS =
        GoldLeafShardEngine.DEFAULT_REGION_SUBSCRIPTION_TTL_MS / 3L;
    public static final long DEFAULT_PEER_HYDRATION_IDLE_MS = 60L;
    public static final long DEFAULT_PEER_HYDRATION_MAX_MS = 250L;
    private static final long PEER_HYDRATION_MISS_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(10L);

    @FunctionalInterface
    public interface WorldResolver {
        @Nullable ServerLevel resolve(String worldId);
    }

    @FunctionalInterface
    public interface RegionTaskDispatcher {
        void dispatch(ServerLevel level, int chunkX, int chunkZ, Runnable task);
    }

    @FunctionalInterface
    public interface StorageProviderResolver {
        @Nullable LcaRegionStorageProvider resolve(String worldId, String storageCategory);
    }

    @FunctionalInterface
    public interface HaloChunkApplier {
        void applyChunkBatch(
            String worldId,
            int chunkX,
            int chunkZ,
            int[] sectionYs,
            int[] packedCells,
            int count
        );
    }

    @FunctionalInterface
    public interface AuthoritativeBlockActionHandler {
        void execute(String fromShardId, GoldLeafShardPeerTransport.BlockActionIntent intent);
    }

    @FunctionalInterface
    public interface SeamTickHandler {
        void handle(GoldLeafShardPeerTransport.SeamScheduledTick tick);
    }

    @FunctionalInterface
    public interface CombatArbitrationHandler {
        void handle(GoldLeafShardPeerTransport.CombatArbitration combat);
    }

    public record NodeTelemetrySnapshot(
        int msptMeanMicros,
        int msptP95Micros,
        int activePlayers,
        long nvmeFreeMb,
        List<GoldLeafShardLeaseTable.SectionKey> residentSections,
        Map<GoldLeafShardLeaseTable.SectionKey, Integer> sectionPlayerCounts,
        Map<GoldLeafShardLeaseTable.SectionKey, Double> sectionMsptMs
    ) {
        public static final NodeTelemetrySnapshot EMPTY = new NodeTelemetrySnapshot(
            0, 0, 0, 0L, List.of(), Map.of(), Map.of()
        );
    }

    @FunctionalInterface
    public interface NodeTelemetrySampler {
        NodeTelemetrySnapshot sample();
    }

    private static final class PeerHydrationCollector {
        private final ConcurrentHashMap<Integer, byte[]> chunks = new ConcurrentHashMap<>();
        private volatile long lastArrivalNanos;

        PeerHydrationCollector(final long nowNanos) {
            this.lastArrivalNanos = nowNanos;
        }

        synchronized void accept(final int chunkIndex, final byte[] payload) {
            this.chunks.put(chunkIndex, payload);
            this.lastArrivalNanos = System.nanoTime();
            this.notifyAll();
        }

        synchronized Map<Integer, byte[]> awaitQuiescence(final long idleTimeoutMs, final long maxWaitMs) {
            final long startNanos = System.nanoTime();
            final long maxDeadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, maxWaitMs));
            final long idleNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, idleTimeoutMs));
            while (true) {
                final long now = System.nanoTime();
                if (now >= maxDeadlineNanos) {
                    break;
                }
                final long sinceLast = now - this.lastArrivalNanos;
                if (sinceLast >= idleNanos) {
                    break;
                }
                final long remainingIdleMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(idleNanos - sinceLast));
                final long remainingMaxMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(maxDeadlineNanos - now));
                try {
                    this.wait(Math.min(remainingIdleMs, remainingMaxMs));
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return new HashMap<>(this.chunks);
        }
    }

    private final GoldLeafShardEngine engine;
    private final @Nullable ShardedColdStorageCoordinator coldStorage;
    private final WorldResolver worldResolver;
    private final RegionTaskDispatcher regionDispatcher;
    private final StorageProviderResolver storageProviderResolver;
    private final HaloChunkApplier haloChunkApplier;
    private final AuthoritativeBlockActionHandler blockActionHandler;
    private final SeamTickHandler seamTickHandler;
    private final CombatArbitrationHandler combatHandler;
    private final NodeTelemetrySampler telemetrySampler;
    private final GoldLeafShardEngine.ResidentPlayersProvider residentPlayersProvider;
    private final long peerHydrationIdleMs;
    private final long peerHydrationMaxMs;
    private final ScheduledExecutorService maintenanceScheduler;
    private final ExecutorService offTickIoExecutor;
    private final ConcurrentHashMap<ShardedColdStorageCoordinator.RegionBlobKey, PeerHydrationCollector> activePeerHydrations =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ShardedColdStorageCoordinator.RegionBlobKey, Long> peerHydrationMissUntilNanos =
        new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final LongAdder haloChunkBatchesDispatched = new LongAdder();
    private final LongAdder seamTicksDispatched = new LongAdder();
    private final LongAdder combatIntentsDispatched = new LongAdder();
    private final LongAdder blockActionsDispatched = new LongAdder();
    private final LongAdder arqRetryTicks = new LongAdder();
    private final LongAdder subscriptionRenewTicks = new LongAdder();
    private final LongAdder overlapDeltasRouted = new LongAdder();

    private ShardingProductionHooks(
        final GoldLeafShardEngine engine,
        final @Nullable ShardedColdStorageCoordinator coldStorage,
        final WorldResolver worldResolver,
        final RegionTaskDispatcher regionDispatcher,
        final StorageProviderResolver storageProviderResolver,
        final @Nullable HaloChunkApplier customHaloApplier,
        final @Nullable AuthoritativeBlockActionHandler customBlockHandler,
        final @Nullable SeamTickHandler customSeamTickHandler,
        final @Nullable CombatArbitrationHandler customCombatHandler,
        final @Nullable NodeTelemetrySampler customTelemetrySampler,
        final GoldLeafShardEngine.@Nullable ResidentPlayersProvider customResidentPlayersProvider,
        final long arqRetryIntervalMs,
        final long subscriptionRenewIntervalMs,
        final long peerHydrationIdleMs,
        final long peerHydrationMaxMs
    ) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.coldStorage = coldStorage;
        this.worldResolver = Objects.requireNonNull(worldResolver, "worldResolver");
        this.regionDispatcher = Objects.requireNonNull(regionDispatcher, "regionDispatcher");
        this.storageProviderResolver = Objects.requireNonNull(storageProviderResolver, "storageProviderResolver");
        this.haloChunkApplier = customHaloApplier != null ? customHaloApplier : this::applyHaloChunkLive;
        this.blockActionHandler = customBlockHandler != null ? customBlockHandler : this::executeBlockActionLive;
        this.seamTickHandler = customSeamTickHandler != null ? customSeamTickHandler : this::applySeamTickLive;
        this.combatHandler = customCombatHandler != null ? customCombatHandler : this::handleCombatArbitrationLive;
        this.telemetrySampler = customTelemetrySampler != null
            ? customTelemetrySampler
            : ShardingProductionHooks::sampleLiveNodeTelemetry;
        this.residentPlayersProvider = customResidentPlayersProvider != null
            ? customResidentPlayersProvider
            : ShardingProductionHooks::captureLivePlayersInSection;
        this.peerHydrationIdleMs = Math.max(5L, peerHydrationIdleMs);
        this.peerHydrationMaxMs = Math.max(this.peerHydrationIdleMs, peerHydrationMaxMs);

        this.offTickIoExecutor = Executors.newFixedThreadPool(2, runnable -> {
            final Thread thread = new Thread(runnable, "GoldLeaf-Shard-OffTickIO-" + engine.localNodeId());
            thread.setDaemon(true);
            return thread;
        });
        this.maintenanceScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            final Thread thread = new Thread(runnable, "GoldLeaf-Shard-Maintenance-" + engine.localNodeId());
            thread.setDaemon(true);
            return thread;
        });

        this.engine.setOffTickExecutor(this.offTickIoExecutor);
        this.engine.setHaloBatchListener(this::onHaloVoxelBatch);
        this.engine.setSeamTickListener(this::onSeamScheduledTick);
        this.engine.setCombatListener(this::onCombatArbitration);
        this.engine.setAsyncBlockActionExecutor(this::onBlockActionIntent);
        this.engine.setLcaRegionChunkSource(this::readRegionChunkPayloads);
        this.engine.setLcaChunkDeltaListener(this::onInboundLcaChunkDelta);
        this.engine.setWorldClockSyncListener(this::onInboundWorldClockSync);

        if (this.coldStorage != null) {
            this.coldStorage.setPeerRegionHydrator(this::tryHydrateRegionFromPeer);
        }

        if (arqRetryIntervalMs > 0L) {
            this.maintenanceScheduler.scheduleWithFixedDelay(
                this::runArqRetryTick,
                arqRetryIntervalMs,
                arqRetryIntervalMs,
                TimeUnit.MILLISECONDS
            );
        }
        if (subscriptionRenewIntervalMs > 0L) {
            this.maintenanceScheduler.scheduleWithFixedDelay(
                this::runSubscriptionRenewalTick,
                subscriptionRenewIntervalMs,
                subscriptionRenewIntervalMs,
                TimeUnit.MILLISECONDS
            );
        }
        this.maintenanceScheduler.scheduleWithFixedDelay(
            this::runHeartbeatTick,
            DEFAULT_HEARTBEAT_INTERVAL_MS,
            DEFAULT_HEARTBEAT_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        );
        this.maintenanceScheduler.scheduleWithFixedDelay(
            this::runBackupMirrorSyncTick,
            DEFAULT_BACKUP_MIRROR_SYNC_INTERVAL_MS,
            DEFAULT_BACKUP_MIRROR_SYNC_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        );
        this.maintenanceScheduler.scheduleWithFixedDelay(
            this::runPlayerFailoverCheckpointTick,
            DEFAULT_PLAYER_CHECKPOINT_INTERVAL_MS,
            DEFAULT_PLAYER_CHECKPOINT_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        );
    }

    private static final ThreadLocal<Boolean> APPLYING_INBOUND_WORLD_CLOCK_SYNC = new ThreadLocal<>();
    private static volatile @Nullable ShardingProductionHooks activeLiveInstance;

    /**
     * Attaches all production sharding hooks to {@code engine} and optional {@code coldStorage}.
     */
    public static ShardingProductionHooks attachLive(
        final GoldLeafShardEngine engine,
        final @Nullable ShardedColdStorageCoordinator coldStorage
    ) {
        final ShardingProductionHooks hooks = new ShardingProductionHooks(
            engine,
            coldStorage,
            ShardingProductionHooks::resolveLiveWorld,
            ShardingProductionHooks::dispatchToFoliaRegion,
            ShardingProductionHooks::resolveLiveStorageProvider,
            null,
            null,
            null,
            null,
            null,
            null,
            DEFAULT_ARQ_RETRY_INTERVAL_MS,
            DEFAULT_SUBSCRIPTION_RENEW_INTERVAL_MS,
            DEFAULT_PEER_HYDRATION_IDLE_MS,
            DEFAULT_PEER_HYDRATION_MAX_MS
        );
        activeLiveInstance = hooks;
        return hooks;
    }

    /**
     * Immediately propagates a local weather or world-clock mutation (e.g. {@code /weather},
     * {@code /time}, sleep night-skip, or natural weather change) from any shard to all peers
     * sharing the world, rotating clock/weather authority to this shard ({@code goldleaf-ADR-036}).
     */
    public static void notifyLocalWorldClockOrWeatherChanged(final @Nullable ServerLevel level) {
        if (level == null || Boolean.TRUE.equals(APPLYING_INBOUND_WORLD_CLOCK_SYNC.get())) {
            return;
        }
        final ShardingProductionHooks active = activeLiveInstance;
        if (active == null || active.closed.get()) {
            return;
        }
        final var defaultClockOpt = level.dimensionType().defaultClock();
        if (defaultClockOpt.isEmpty()) {
            return;
        }
        final String worldId = GoldLeafShardLeaseTable.resolveWorldId(level);
        final long dayTicks = level.clockManager().getInstance(defaultClockOpt.get()).totalTicks();
        final long gameTime = level.getGameTime();
        final boolean raining = level.isRaining();
        final boolean thundering = level.isThundering();
        final float rainLevel = raining ? Math.max(level.rainLevel, 0.25F) : 0.0F;
        final float thunderLevel = thundering ? Math.max(level.thunderLevel, 0.25F) : 0.0F;
        final long authorityTs = active.engine.claimWorldClockAuthority();
        active.lastObservedWorldClock.put(
            worldId,
            new ObservedWorldClockState(dayTicks, System.currentTimeMillis(), raining, thundering)
        );
        active.maintenanceScheduler.execute(() -> {
            if (!active.closed.get()) {
                active.engine.broadcastWorldClockSync(
                    worldId,
                    dayTicks,
                    gameTime,
                    rainLevel,
                    thunderLevel,
                    raining,
                    thundering,
                    authorityTs
                );
            }
        });
    }

    /**
     * Testable factory allowing callers to supply deterministic handlers and fast timer intervals.
     */
    public static ShardingProductionHooks attachForTesting(
        final GoldLeafShardEngine engine,
        final @Nullable ShardedColdStorageCoordinator coldStorage,
        final StorageProviderResolver storageProviderResolver,
        final @Nullable HaloChunkApplier haloApplier,
        final @Nullable AuthoritativeBlockActionHandler blockHandler,
        final @Nullable SeamTickHandler seamTickHandler,
        final @Nullable CombatArbitrationHandler combatHandler,
        final long arqRetryIntervalMs,
        final long subscriptionRenewIntervalMs,
        final long peerHydrationIdleMs,
        final long peerHydrationMaxMs
    ) {
        return new ShardingProductionHooks(
            engine,
            coldStorage,
            ignored -> null,
            (level, cx, cz, task) -> task.run(),
            storageProviderResolver,
            haloApplier,
            blockHandler,
            seamTickHandler,
            combatHandler,
            null,
            null,
            arqRetryIntervalMs,
            subscriptionRenewIntervalMs,
            peerHydrationIdleMs,
            peerHydrationMaxMs
        );
    }

    static ShardingProductionHooks attachForTestingWithTelemetry(
        final GoldLeafShardEngine engine,
        final @Nullable ShardedColdStorageCoordinator coldStorage,
        final StorageProviderResolver storageProviderResolver,
        final @Nullable NodeTelemetrySampler telemetrySampler,
        final GoldLeafShardEngine.@Nullable ResidentPlayersProvider residentPlayersProvider
    ) {
        return new ShardingProductionHooks(
            engine,
            coldStorage,
            ignored -> null,
            (level, cx, cz, task) -> task.run(),
            storageProviderResolver,
            null,
            null,
            null,
            null,
            telemetrySampler,
            residentPlayersProvider,
            0L,
            0L,
            DEFAULT_PEER_HYDRATION_IDLE_MS,
            DEFAULT_PEER_HYDRATION_MAX_MS
        );
    }

    // =========================================================================
    // 0x10 Halo Voxel Batch
    // =========================================================================

    private void onHaloVoxelBatch(final GoldLeafShardPeerTransport.HaloVoxelBatch batch) {
        if (this.closed.get() || batch == null || batch.count() <= 0) {
            return;
        }
        final int count = Math.min(batch.count(), Math.min(batch.chunkKeys().length,
            Math.min(batch.sectionYs().length, batch.packedCells().length)));
        if (count <= 0) {
            return;
        }
        // Group entries by chunk key so each chunk schedules at most one region-thread task.
        final Map<Long, int[]> chunkCounts = new HashMap<>();
        for (int i = 0; i < count; i++) {
            chunkCounts.computeIfAbsent(batch.chunkKeys()[i], ignored -> new int[1])[0]++;
        }
        final Map<Long, int[]> chunkSectionYs = new HashMap<>(chunkCounts.size() * 2 + 1);
        final Map<Long, int[]> chunkPackedCells = new HashMap<>(chunkCounts.size() * 2 + 1);
        final Map<Long, int[]> chunkCursors = new HashMap<>(chunkCounts.size() * 2 + 1);
        for (final var entry : chunkCounts.entrySet()) {
            final int n = entry.getValue()[0];
            chunkSectionYs.put(entry.getKey(), new int[n]);
            chunkPackedCells.put(entry.getKey(), new int[n]);
            chunkCursors.put(entry.getKey(), new int[1]);
        }
        for (int i = 0; i < count; i++) {
            final long ck = batch.chunkKeys()[i];
            final int idx = chunkCursors.get(ck)[0]++;
            chunkSectionYs.get(ck)[idx] = batch.sectionYs()[i];
            chunkPackedCells.get(ck)[idx] = batch.packedCells()[i];
        }
        for (final var entry : chunkCounts.entrySet()) {
            final long ck = entry.getKey();
            final int chunkX = CoordinateUtils.getChunkX(ck);
            final int chunkZ = CoordinateUtils.getChunkZ(ck);
            final int n = entry.getValue()[0];
            this.haloChunkBatchesDispatched.increment();
            this.haloChunkApplier.applyChunkBatch(
                batch.worldId(),
                chunkX,
                chunkZ,
                chunkSectionYs.get(ck),
                chunkPackedCells.get(ck),
                n
            );
        }
    }

    private void applyHaloChunkLive(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int[] sectionYs,
        final int[] packedCells,
        final int count
    ) {
        final ServerLevel level = this.worldResolver.resolve(worldId);
        if (level == null) {
            return;
        }
        this.regionDispatcher.dispatch(level, chunkX, chunkZ, () -> {
            if (level.getChunkIfLoaded(chunkX, chunkZ) == null) {
                return;
            }
            final int minSectionY = level.getMinSectionY();
            final int baseX = chunkX << 4;
            final int baseZ = chunkZ << 4;
            for (int i = 0; i < count; i++) {
                final int packed = packedCells[i];
                final int localPos12 = DirtyVoxelHaloSink.unpackLocalPos12(packed);
                final int runtimeStateId = DirtyVoxelHaloSink.unpackRuntimeStateId(packed);
                if (localPos12 < 0 || localPos12 >= 4096) {
                    continue;
                }
                final BlockState state = Block.BLOCK_STATE_REGISTRY.byId(runtimeStateId);
                if (state == null) {
                    continue;
                }
                final int sectionY = sectionYs[i];
                final int wx = baseX | (localPos12 & 15);
                final int wz = baseZ | ((localPos12 >>> 4) & 15);
                final int wy = (sectionY << 4) | ((localPos12 >>> 8) & 15);
                final BlockPos pos = new BlockPos(wx, wy, wz);
                // UPDATE_CLIENTS | UPDATE_KNOWN_SHAPE syncs clients without triggering remote physics cascades.
                level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                final int sectionIndex = sectionY - minSectionY;
                if (sectionIndex >= 0) {
                    LcaResidencyManager.global().onChunkBlockEdited(
                        worldId,
                        chunkX,
                        chunkZ,
                        sectionIndex,
                        localPos12,
                        runtimeStateId
                    );
                }
            }
        });
    }

    // =========================================================================
    // 0x17 Optimistic Block Action (Authoritative Region-Thread Execution)
    // =========================================================================

    private void onBlockActionIntent(
        final String fromShardId,
        final GoldLeafShardPeerTransport.BlockActionIntent intent
    ) {
        if (this.closed.get() || intent == null) {
            return;
        }
        this.blockActionsDispatched.increment();
        this.blockActionHandler.execute(fromShardId, intent);
    }

    private void executeBlockActionLive(
        final String fromShardId,
        final GoldLeafShardPeerTransport.BlockActionIntent intent
    ) {
        final ServerLevel level = this.worldResolver.resolve(intent.worldId());
        if (level == null) {
            return;
        }
        final int chunkX = intent.x() >> 4;
        final int chunkZ = intent.z() >> 4;
        this.regionDispatcher.dispatch(level, chunkX, chunkZ, () -> {
            if (level.getChunkIfLoaded(chunkX, chunkZ) == null) {
                return;
            }
            final BlockPos pos = new BlockPos(intent.x(), intent.y(), intent.z());
            final BlockState current = level.getBlockState(pos);
            final int authoritativeStateId;
            if (!intent.isPlace()) {
                if (current.isAir() || current.getDestroySpeed(level, pos) < 0.0F) {
                    authoritativeStateId = Block.getId(current);
                } else {
                    level.removeBlock(pos, false);
                    authoritativeStateId = Block.getId(level.getBlockState(pos));
                }
            } else {
                final BlockState targetState = resolvePlaceBlockState(intent.itemOrBlockId());
                if (targetState == null || !current.canBeReplaced()) {
                    authoritativeStateId = Block.getId(current);
                } else {
                    level.setBlock(pos, targetState, Block.UPDATE_ALL);
                    authoritativeStateId = Block.getId(level.getBlockState(pos));
                }
            }
            this.engine.emitAuthoritativeBlockReconcile(intent, fromShardId, authoritativeStateId);
        });
    }

    private static @Nullable BlockState resolvePlaceBlockState(final @Nullable String itemOrBlockId) {
        if (itemOrBlockId == null || itemOrBlockId.isBlank()) {
            return null;
        }
        final Identifier id = Identifier.tryParse(itemOrBlockId);
        if (id == null) {
            return null;
        }
        if (BuiltInRegistries.ITEM.containsKey(id)) {
            final Item item = BuiltInRegistries.ITEM.getValue(id);
            if (item instanceof BlockItem blockItem) {
                return blockItem.getBlock().defaultBlockState();
            }
        }
        if (BuiltInRegistries.BLOCK.containsKey(id)) {
            final Block block = BuiltInRegistries.BLOCK.getValue(id);
            if (block != null) {
                return block.defaultBlockState();
            }
        }
        return null;
    }

    // =========================================================================
    // 0x11 Cross-Seam Scheduled Tick
    // =========================================================================

    private void onSeamScheduledTick(final GoldLeafShardPeerTransport.SeamScheduledTick tick) {
        if (this.closed.get() || tick == null) {
            return;
        }
        this.seamTicksDispatched.increment();
        this.seamTickHandler.handle(tick);
    }

    private void applySeamTickLive(final GoldLeafShardPeerTransport.SeamScheduledTick tick) {
        final ServerLevel level = this.worldResolver.resolve(tick.worldId());
        if (level == null) {
            return;
        }
        final int chunkX = tick.x() >> 4;
        final int chunkZ = tick.z() >> 4;
        this.regionDispatcher.dispatch(level, chunkX, chunkZ, () -> {
            if (level.getChunkIfLoaded(chunkX, chunkZ) == null) {
                return;
            }
            final BlockPos pos = new BlockPos(tick.x(), tick.y(), tick.z());
            final long delta = tick.triggerTick() - level.getGameTime();
            final int delay = (int) Math.max(1L, Math.min(delta, 24_000L));
            final TickPriority priority = TickPriority.byValue(tick.priority());
            final Identifier id = tick.tickTypeId() != null ? Identifier.tryParse(tick.tickTypeId()) : null;
            if (tick.isBlock()) {
                Block block = (id != null && BuiltInRegistries.BLOCK.containsKey(id))
                    ? BuiltInRegistries.BLOCK.getValue(id)
                    : null;
                if (block == null) {
                    block = level.getBlockState(pos).getBlock();
                }
                level.scheduleTick(pos, block, delay, priority);
            } else {
                Fluid fluid = (id != null && BuiltInRegistries.FLUID.containsKey(id))
                    ? BuiltInRegistries.FLUID.getValue(id)
                    : null;
                if (fluid == null) {
                    fluid = level.getFluidState(pos).getType();
                }
                level.scheduleTick(pos, fluid, delay, priority);
            }
        });
    }

    // =========================================================================
    // 0x12 Cross-Seam Combat Arbitration
    // =========================================================================

    private void onCombatArbitration(final GoldLeafShardPeerTransport.CombatArbitration combat) {
        if (this.closed.get() || combat == null || combat.resolution()) {
            return;
        }
        this.combatIntentsDispatched.increment();
        this.combatHandler.handle(combat);
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private void handleCombatArbitrationLive(final GoldLeafShardPeerTransport.CombatArbitration combat) {
        if (combat.victimId() == null || combat.damage() <= 0.0F) {
            return;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        final ServerPlayer victim = server.getPlayerList().getPlayer(combat.victimId());
        if (victim == null) {
            return;
        }
        victim.getBukkitEntity().taskScheduler.schedule((final ServerPlayer scheduledVictim) -> {
            if (!scheduledVictim.isAlive() || this.engine.isPlayerInHandoff(scheduledVictim.getUUID())) {
                return;
            }
            final ServerLevel level = scheduledVictim.level();
            if (!GoldLeafShardLeaseTable.resolveWorldId(level).equals(combat.worldId())) {
                return;
            }
            scheduledVictim.hurtServer(level, level.damageSources().generic(), combat.damage());
        }, null, 1L);
    }

    // =========================================================================
    // 0x19 / 0x1A Peer-First .lca Delta Sync
    // =========================================================================

    private Map<Integer, byte[]> readRegionChunkPayloads(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) throws IOException {
        final LcaRegionStorageProvider provider = this.storageProviderResolver.resolve(worldId, storageCategory);
        if (provider == null || provider.isClosed()) {
            return Map.of();
        }
        return provider.readRegionChunkNbtPayloads(regionX, regionZ);
    }

    private void onInboundLcaChunkDelta(final GoldLeafShardPeerTransport.LcaChunkDelta delta) {
        if (this.closed.get() || delta == null || delta.chunkPayload() == null || delta.chunkPayload().length == 0) {
            return;
        }
        final ShardedColdStorageCoordinator.RegionBlobKey key = new ShardedColdStorageCoordinator.RegionBlobKey(
            delta.worldId(),
            delta.storageCategory(),
            delta.regionX(),
            delta.regionZ()
        );
        final PeerHydrationCollector collector = this.activePeerHydrations.get(key);
        if (collector != null) {
            collector.accept(delta.chunkIndex(), delta.chunkPayload());
            return;
        }
        this.overlapDeltasRouted.increment();
        this.offTickIoExecutor.execute(() -> {
            final LcaRegionStorageProvider provider = this.storageProviderResolver.resolve(
                delta.worldId(),
                delta.storageCategory()
            );
            if (provider == null || provider.isClosed()) {
                return;
            }
            final int localX = delta.chunkIndex() & 31;
            final int localZ = (delta.chunkIndex() >>> 5) & 31;
            final int chunkX = (delta.regionX() << 5) | localX;
            final int chunkZ = (delta.regionZ() << 5) | localZ;
            try {
                provider.applyInboundOverlapChunkDeltaBytes(chunkX, chunkZ, delta.chunkPayload());
            } catch (final IOException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] Failed to apply inbound 0x1A chunk delta for {} ({}, {}): {}",
                    delta.worldId(),
                    chunkX,
                    chunkZ,
                    ex.getMessage()
                );
            }
        });
    }

    private boolean tryHydrateRegionFromPeer(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path localPath
    ) throws IOException {
        if (this.closed.get() || localPath == null) {
            return false;
        }
        final String ownerShardId = findRemoteOwnerForRegion(worldId, regionX, regionZ);
        if (ownerShardId == null) {
            return false;
        }
        final ShardedColdStorageCoordinator.RegionBlobKey key = new ShardedColdStorageCoordinator.RegionBlobKey(
            worldId,
            storageCategory,
            regionX,
            regionZ
        );
        final long nowNanos = System.nanoTime();
        final Long missUntil = this.peerHydrationMissUntilNanos.get(key);
        if (missUntil != null && nowNanos < missUntil) {
            return false;
        }
        final PeerHydrationCollector collector = new PeerHydrationCollector(nowNanos);
        if (this.activePeerHydrations.putIfAbsent(key, collector) != null) {
            return false;
        }
        try {
            final boolean sent = this.engine.requestRegionManifestDeltaSync(
                ownerShardId,
                worldId,
                storageCategory,
                regionX,
                regionZ,
                Map.of()
            );
            if (!sent) {
                this.peerHydrationMissUntilNanos.put(key, System.nanoTime() + PEER_HYDRATION_MISS_COOLDOWN_NANOS);
                return false;
            }
            final Map<Integer, byte[]> received = collector.awaitQuiescence(
                this.peerHydrationIdleMs,
                this.peerHydrationMaxMs
            );
            if (received.isEmpty()) {
                this.peerHydrationMissUntilNanos.put(key, System.nanoTime() + PEER_HYDRATION_MISS_COOLDOWN_NANOS);
                return false;
            }
            this.peerHydrationMissUntilNanos.remove(key);
            final Path parentDir = localPath.getParent();
            if (parentDir != null) {
                Files.createDirectories(parentDir);
            }
            final LcaRegionStorageProvider provider = this.storageProviderResolver.resolve(worldId, storageCategory);
            if (provider != null && !provider.isClosed()
                && parentDir != null && parentDir.equals(provider.folder())) {
                for (final var entry : received.entrySet()) {
                    final int idx = entry.getKey();
                    final int chunkX = (regionX << 5) | (idx & 31);
                    final int chunkZ = (regionZ << 5) | ((idx >>> 5) & 31);
                    provider.applyInboundOverlapChunkDeltaBytes(chunkX, chunkZ, entry.getValue());
                }
                provider.flush();
                return Files.isRegularFile(localPath);
            }
            if (parentDir == null) {
                return false;
            }
            try (LcaRegionFileStorage tempStorage = new LcaRegionFileStorage(parentDir)) {
                for (final var entry : received.entrySet()) {
                    final int idx = entry.getKey();
                    final int chunkX = (regionX << 5) | (idx & 31);
                    final int chunkZ = (regionZ << 5) | ((idx >>> 5) & 31);
                    final byte[] bytes = entry.getValue();
                    tempStorage.writeChunkNbtBytes(chunkX, chunkZ, bytes, 0, bytes.length);
                }
                tempStorage.flush();
            }
            return Files.isRegularFile(localPath);
        } finally {
            this.activePeerHydrations.remove(key, collector);
        }
    }

    private @Nullable String findRemoteOwnerForRegion(
        final String worldId,
        final int regionX,
        final int regionZ
    ) {
        final int rawShift = TickRegions.getRegionChunkShift();
        final int shift = rawShift >= 31 ? 4 : rawShift;
        final int minChunkX = regionX << 5;
        final int maxChunkX = minChunkX + 31;
        final int minChunkZ = regionZ << 5;
        final int maxChunkZ = minChunkZ + 31;
        final int minSecX = minChunkX >> shift;
        final int maxSecX = maxChunkX >> shift;
        final int minSecZ = minChunkZ >> shift;
        final int maxSecZ = maxChunkZ >> shift;
        for (int sx = minSecX; sx <= maxSecX; sx++) {
            for (int sz = minSecZ; sz <= maxSecZ; sz++) {
                final String remote = this.engine.leaseTable().resolveRemoteShardIdForWorld(worldId, sx, sz);
                if (remote != null) {
                    return remote;
                }
            }
        }
        return null;
    }

    // =========================================================================
    // Background Maintenance (0x15 ARQ Retry & 0x18 Subscription Renewal)
    // =========================================================================

    private void runArqRetryTick() {
        if (this.closed.get()) {
            return;
        }
        try {
            this.arqRetryTicks.increment();
            this.engine.retransmitUnackedPlayerStates();
            this.engine.sweepExpiredLeaseTransfers();
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] 0x15 ARQ / 0x20 sweep tick failed: {}", ex.getMessage(), ex);
        }
    }

    void runHeartbeatTickNow() {
        this.runHeartbeatTick();
    }

    private void runHeartbeatTick() {
        if (this.closed.get()) {
            return;
        }
        try {
            final NodeTelemetrySnapshot snap = Objects.requireNonNullElse(
                this.telemetrySampler.sample(),
                NodeTelemetrySnapshot.EMPTY
            );
            final java.util.Map<GoldLeafShardLeaseTable.SectionKey, Integer> sectionPlayerCounts =
                new java.util.LinkedHashMap<>(snap.sectionPlayerCounts());
            final java.util.Map<GoldLeafShardLeaseTable.SectionKey, Double> sectionMsptMs = snap.sectionMsptMs();
            this.engine.ensureAndRenewLocalLeases(snap.residentSections());
            this.engine.broadcastHeartbeat(
                snap.msptMeanMicros(),
                snap.msptP95Micros(),
                snap.activePlayers(),
                snap.nvmeFreeMb()
            );
            final MinecraftServer server = MinecraftServer.getServer();
            if (server != null) {
                publishWorldClockSync(server);
            }
            for (final io.papermc.paper.threadedregions.spi.RegionShardFence.RegionLeaseRecord lease : this.engine.leaseTable().listLocalLeases()) {
                sectionPlayerCounts.putIfAbsent(
                    new GoldLeafShardLeaseTable.SectionKey(lease.worldName(), lease.sectionX(), lease.sectionZ()),
                    0
                );
            }
            for (final var entry : sectionPlayerCounts.entrySet()) {
                final GoldLeafShardLeaseTable.SectionKey key = entry.getKey();
                final double sectionMspt = sectionMsptMs.getOrDefault(key, 0.0D);
                final var sync = this.engine.evaluateCrowdOffloadForSection(
                    key.worldId(),
                    key.sectionX(),
                    key.sectionZ(),
                    entry.getValue(),
                    sectionMspt
                );
                if (sync != null) {
                    LOGGER.info(
                        "[GoldLeaf-Shard] Crowd offload 0x1E updated for {}({},{}) (players={}, mspt={}): offloads={}",
                        sync.worldId(), sync.sectionX(), sync.sectionZ(), entry.getValue(),
                        String.format(java.util.Locale.ROOT, "%.2f", sectionMspt), sync.offloadShardIds()
                    );
                }
            }
            this.engine.evaluateAllLocalLocaleMigrations(this.residentPlayersProvider);
            this.engine.evaluateCrashFailoverTakeovers();
            this.engine.evaluateStaticTerritoryFailback(this.residentPlayersProvider);
            this.engine.evaluateLoadRebalancing(this.residentPlayersProvider);
            this.engine.flushCoalescedWorldDeltas(System.currentTimeMillis() / 50L);
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] 0x1D heartbeat / failover / locale-migration tick failed: {}", ex.getMessage(), ex);
        }
    }

    /**
     * Off-tick live Folia node telemetry sampler ({@code goldleaf-ADR-036} §3.1.2/§3.1.3/§3.3.2,
     * {@code F-001}, {@code S-005}). Collects regions before reading owned sections so
     * {@code regionLock.readLock()} is never acquired recursively.
     */
    private static NodeTelemetrySnapshot sampleLiveNodeTelemetry() {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return NodeTelemetrySnapshot.EMPTY;
        }
        final java.util.List<GoldLeafShardLeaseTable.SectionKey> residentSections = new java.util.ArrayList<>();
        final java.util.Map<GoldLeafShardLeaseTable.SectionKey, Integer> sectionPlayerCounts = new java.util.LinkedHashMap<>();
        final java.util.Map<GoldLeafShardLeaseTable.SectionKey, Double> sectionMsptMs = new java.util.LinkedHashMap<>();
        int activePlayers = 0;
        final int rawShift = TickRegions.getRegionChunkShift();
        final int regionShift = rawShift >= 31 ? 4 : rawShift;
        if (server.getPlayerList() != null) {
            final var players = server.getPlayerList().getPlayers();
            activePlayers = players.size();
            for (final ServerPlayer player : players) {
                if (player == null || player.hasDisconnected()) {
                    continue;
                }
                final String worldId = GoldLeafShardLeaseTable.resolveWorldId(player.level());
                final int sx = player.chunkPosition().x() >> regionShift;
                final int sz = player.chunkPosition().z() >> regionShift;
                final GoldLeafShardLeaseTable.SectionKey key = new GoldLeafShardLeaseTable.SectionKey(worldId, sx, sz);
                residentSections.add(key);
                sectionPlayerCounts.merge(key, 1, Integer::sum);
            }
        }

        final long nowNanos = System.nanoTime();
        double maxRegionMeanMs = 0.0D;
        double maxRegionP95Ms = 0.0D;
        boolean sampledAnyRegion = false;
        final java.util.List<ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData>>
            regions = new java.util.ArrayList<>();
        for (final ServerLevel level : server.getAllLevels()) {
            if (level == null) {
                continue;
            }
            regions.clear();
            level.regioniser.computeForAllRegions(regions::add);
            if (regions.isEmpty()) {
                continue;
            }
            final String worldId = GoldLeafShardLeaseTable.resolveWorldId(level);
            for (final var region : regions) {
                final TickRegions.TickRegionData data = region.getData();
                if (data == null) {
                    continue;
                }
                final TickRegionScheduler.RegionScheduleHandle handle = data.getRegionSchedulingHandle();
                if (handle == null) {
                    continue;
                }
                TickData.TickReportData report = handle.getTickReport5s(nowNanos);
                if (report == null || report.collectedTicks() <= 0) {
                    report = handle.getTickReport15s(nowNanos);
                }
                if (report == null || report.collectedTicks() <= 0) {
                    continue;
                }
                final TickData.SegmentedAverage tickTime = report.timePerTickData();
                final double meanMs = Math.max(0.0D, tickTime.segmentAll().average() / 1.0e6D);
                final double p95Ns = tickTime.segment95PercentBest().count() > 0
                    ? tickTime.segment95PercentBest().greatest()
                    : tickTime.segmentAll().greatest();
                final double p95Ms = Math.max(meanMs, p95Ns / 1.0e6D);
                maxRegionMeanMs = Math.max(maxRegionMeanMs, meanMs);
                maxRegionP95Ms = Math.max(maxRegionP95Ms, p95Ms);
                sampledAnyRegion = true;

                final LongArrayList ownedSections = region.getOwnedSections();
                for (int i = 0, len = ownedSections.size(); i < len; i++) {
                    final long secKey = ownedSections.getLong(i);
                    final GoldLeafShardLeaseTable.SectionKey key = new GoldLeafShardLeaseTable.SectionKey(
                        worldId,
                        CoordinateUtils.getChunkX(secKey),
                        CoordinateUtils.getChunkZ(secKey)
                    );
                    sectionMsptMs.merge(key, meanMs, Math::max);
                }
            }
        }
        if (!sampledAnyRegion) {
            final TickRegionScheduler.RegionScheduleHandle globalHandle = RegionizedServer.getGlobalTickData();
            if (globalHandle != null) {
                final TickData.TickReportData globalReport = globalHandle.getTickReport5s(nowNanos);
                if (globalReport != null && globalReport.collectedTicks() > 0) {
                    final TickData.SegmentedAverage tickTime = globalReport.timePerTickData();
                    maxRegionMeanMs = Math.max(0.0D, tickTime.segmentAll().average() / 1.0e6D);
                    final double p95Ns = tickTime.segment95PercentBest().count() > 0
                        ? tickTime.segment95PercentBest().greatest()
                        : tickTime.segmentAll().greatest();
                    maxRegionP95Ms = Math.max(maxRegionMeanMs, p95Ns / 1.0e6D);
                }
            }
        }
        final int meanMicros = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, Math.round(maxRegionMeanMs * 1_000.0D)));
        final int p95Micros = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, Math.round(maxRegionP95Ms * 1_000.0D)));
        final long nvmeFreeMb = sampleUsableDiskMb(server.getServerDirectory());
        return new NodeTelemetrySnapshot(
            meanMicros,
            p95Micros,
            activePlayers,
            nvmeFreeMb,
            residentSections,
            sectionPlayerCounts,
            sectionMsptMs
        );
    }

    private static long sampleUsableDiskMb(final @Nullable Path serverDirectory) {
        try {
            final Path target = serverDirectory != null ? serverDirectory : Path.of(".");
            return Math.max(0L, Files.getFileStore(target).getUsableSpace() >>> 20);
        } catch (final IOException | SecurityException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Failed to sample usable disk space for 0x1D heartbeat: {}", ex.getMessage());
            return 0L;
        }
    }

    /**
     * Captures region-thread-safe {@code 0x15} player drain snapshots for all online players inside
     * {@code (worldId, sectionX, sectionZ)} during automated {@code 0x20} cutovers ({@code F-001},
     * {@code S-004}, {@code S-005}).
     */
    private static List<GoldLeafShardEngine.ResidentPlayerDrainSnapshot> captureLivePlayersInSection(
        final String worldId,
        final int sectionX,
        final int sectionZ
    ) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getPlayerList() == null || worldId == null || worldId.isBlank()) {
            return List.of();
        }
        final int rawShift = TickRegions.getRegionChunkShift();
        final int regionShift = rawShift >= 31 ? 4 : rawShift;
        final List<GoldLeafShardEngine.ResidentPlayerDrainSnapshot> snapshots = new java.util.ArrayList<>();
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player == null || player.hasDisconnected()) {
                continue;
            }
            if (!worldId.equals(GoldLeafShardLeaseTable.resolveWorldId(player.level()))) {
                continue;
            }
            final int cx = player.chunkPosition().x();
            final int cz = player.chunkPosition().z();
            if ((cx >> regionShift) != sectionX || (cz >> regionShift) != sectionZ) {
                continue;
            }
            final byte[] encodedNbt = capturePlayerDrainSnapshotOnOwningRegion(player, cx, cz);
            snapshots.add(new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(
                player.getUUID(), worldId, cx, cz, encodedNbt
            ));
        }
        return snapshots;
    }

    private static byte[] capturePlayerDrainSnapshotOnOwningRegion(
        final ServerPlayer player,
        final int chunkX,
        final int chunkZ
    ) {
        if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(player)) {
            return serializePlayerDrainSnapshot(player);
        }
        final java.util.concurrent.CompletableFuture<byte[]> future = new java.util.concurrent.CompletableFuture<>();
        try {
            RegionizedServer.getInstance().taskQueue.queueTickTaskQueue(
                player.level(),
                chunkX,
                chunkZ,
                () -> {
                    try {
                        future.complete(serializePlayerDrainSnapshot(player));
                    } catch (final Throwable t) {
                        future.completeExceptionally(t);
                    }
                }
            );
            return future.get(1_000L, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Interrupted while capturing 0x15 rebalance snapshot for {}: {}",
                player.getPlainTextName(),
                ex.getMessage(),
                ex
            );
            return new byte[0];
        } catch (final Exception ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed to capture 0x15 rebalance snapshot for {}: {}",
                player.getPlainTextName(),
                ex.getMessage(),
                ex
            );
            return new byte[0];
        }
    }

    private static byte[] serializePlayerDrainSnapshot(final ServerPlayer player) {
        if (player.hasDisconnected() || !ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(player)) {
            return new byte[0];
        }
        try (net.minecraft.util.ProblemReporter.ScopedCollector reporter =
            new net.minecraft.util.ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
            final net.minecraft.world.level.storage.TagValueOutput output =
                net.minecraft.world.level.storage.TagValueOutput.createWithContext(reporter, player.registryAccess());
            player.saveWithoutId(output);
            final net.minecraft.nbt.CompoundTag snapshotTag = output.buildResult();
            snapshotTag.putInt("GoldLeafClientEntityId", player.getId());
            if (player.isSprinting()) {
                snapshotTag.putBoolean("GoldLeafSprinting", true);
            }
            if (player.isShiftKeyDown()) {
                snapshotTag.putBoolean("GoldLeafShiftKeyDown", true);
            }
            if (player.isSwimming()) {
                snapshotTag.putBoolean("GoldLeafSwimming", true);
            }
            if (player.isFallFlying()) {
                snapshotTag.putBoolean("GoldLeafFallFlying", true);
            }
            GoldLeafShardStateService.global().capturePlayerContributions(player, "", snapshotTag);
            return io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec.encode(snapshotTag);
        } catch (final Exception ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed to serialize 0x15 rebalance snapshot for {}: {}",
                player.getPlainTextName(),
                ex.getMessage(),
                ex
            );
            return new byte[0];
        }
    }

    private record ObservedWorldClockState(
        long dayTicks,
        long observedAtMs,
        boolean raining,
        boolean thundering
    ) {}

    private final java.util.concurrent.ConcurrentHashMap<String, ObservedWorldClockState> lastObservedWorldClock =
        new java.util.concurrent.ConcurrentHashMap<>();

    private void publishWorldClockSync(final MinecraftServer server) {
        if (TickRegions.getScheduler() == null) { // NOSONAR java:S2583 S-006 startup guard before TickRegions init
            return;
        }
        final RegionizedServer regionized = RegionizedServer.getInstance();
        if (regionized == null) { // NOSONAR java:S2583 S-006 startup guard before RegionizedServer init
            return;
        }
        regionized.addTask(() -> {
            if (this.closed.get()) {
                return;
            }
            final boolean isAuthority = this.engine.isClockLeader();
            final long nowMs = System.currentTimeMillis();
            for (final ServerLevel level : server.getAllLevels()) {
                if (level == null) {
                    continue;
                }
                final var defaultClockOpt = level.dimensionType().defaultClock();
                if (defaultClockOpt.isEmpty()) {
                    continue;
                }
                final String worldId = GoldLeafShardLeaseTable.resolveWorldId(level);
                final long dayTicks = level.clockManager().getInstance(defaultClockOpt.get()).totalTicks();
                final long gameTime = level.getGameTime();
                final float rainLevel = level.rainLevel;
                final float thunderLevel = level.thunderLevel;
                final boolean raining = level.isRaining();
                final boolean thundering = level.isThundering();

                final ObservedWorldClockState prev = this.lastObservedWorldClock.get(worldId);
                boolean localEventTriggered = false;
                if (prev != null) {
                    final long elapsedTicks = Math.max(0L, (nowMs - prev.observedAtMs()) / 50L);
                    final long expectedDayTicks = prev.dayTicks() + elapsedTicks;
                    final boolean timeJumped = Math.abs(dayTicks - expectedDayTicks) > 100L;
                    final boolean weatherChanged = (prev.raining() != raining) || (prev.thundering() != thundering);
                    localEventTriggered = timeJumped || weatherChanged;
                }
                this.lastObservedWorldClock.put(
                    worldId,
                    new ObservedWorldClockState(dayTicks, nowMs, raining, thundering)
                );

                if (isAuthority || localEventTriggered) {
                    final long authorityTs = this.engine.claimWorldClockAuthority();
                    this.maintenanceScheduler.execute(() -> this.engine.broadcastWorldClockSync(
                        worldId,
                        dayTicks,
                        gameTime,
                        rainLevel,
                        thunderLevel,
                        raining,
                        thundering,
                        authorityTs
                    ));
                }
            }
        });
    }

    private void onInboundWorldClockSync(final GoldLeafShardPeerTransport.WorldClockSync sync) {
        if (this.closed.get() || sync == null) {
            return;
        }
        if (!this.engine.acceptWorldClockAuthority(sync.leaderNodeId(), sync.timestampMillis())) {
            return;
        }
        if (TickRegions.getScheduler() == null) { // NOSONAR java:S2583 S-006 startup guard before TickRegions init
            return;
        }
        final RegionizedServer regionized = RegionizedServer.getInstance();
        if (regionized == null) { // NOSONAR java:S2583 S-006 startup guard before RegionizedServer init
            return;
        }
        regionized.addTask(() -> {
            if (this.closed.get()) {
                return;
            }
            final ServerLevel level = this.worldResolver.resolve(sync.worldId());
            if (level == null) {
                return;
            }
            APPLYING_INBOUND_WORLD_CLOCK_SYNC.set(Boolean.TRUE);
            try {
                final var defaultClockOpt = level.dimensionType().defaultClock();
                long previousDayTicks = -1L;
                if (defaultClockOpt.isPresent()) {
                    final var clock = defaultClockOpt.get();
                    previousDayTicks = level.clockManager().getInstance(clock).totalTicks();
                    if (Math.abs(previousDayTicks - sync.dayTicks()) > 20L) {
                        level.clockManager().setTotalTicks(clock, sync.dayTicks());
                    }
                }
                final boolean wasRaining = level.isRaining();
                final float oldRain = level.rainLevel;
                final float oldThunder = level.thunderLevel;
                final var weatherData = level.getWeatherData();
                if (weatherData.isRaining() != sync.raining()) {
                    weatherData.setRaining(sync.raining());
                }
                if (weatherData.isThundering() != sync.thundering()) {
                    weatherData.setThundering(sync.thundering());
                }
                final float targetRain = sync.raining() ? Math.max(sync.rainLevel(), 0.25F) : sync.rainLevel();
                final float targetThunder = sync.thundering() ? Math.max(sync.thunderLevel(), 0.25F) : sync.thunderLevel();
                level.setRainLevel(targetRain);
                level.setThunderLevel(targetThunder);

                // Broadcast weather transitions & level deltas to all online players on this follower shard
                final boolean rainingFlipped = wasRaining != level.isRaining();
                final boolean levelChanged = Math.abs(oldRain - level.rainLevel) > 0.01F
                    || Math.abs(oldThunder - level.thunderLevel) > 0.01F;
                final boolean skippedToDay = previousDayTicks >= 0L
                    && (previousDayTicks % 24_000L) >= 12_000L
                    && (sync.dayTicks() % 24_000L) < 12_000L;
                if (rainingFlipped || levelChanged || skippedToDay) {
                    final ServerPlayer[] players = level.players().toArray(new ServerPlayer[0]);
                    for (final ServerPlayer player : players) {
                        if (player == null || player.level() != level) {
                            continue;
                        }
                        if (rainingFlipped) {
                            player.setPlayerWeather(
                                level.isRaining() ? org.bukkit.WeatherType.DOWNFALL : org.bukkit.WeatherType.CLEAR,
                                false
                            );
                        }
                        if (rainingFlipped || levelChanged) {
                            player.updateWeather(oldRain, level.rainLevel, oldThunder, level.thunderLevel);
                        }
                        if (skippedToDay && player.isSleeping()) {
                            player.getBukkitEntity().taskScheduler.schedule((ServerPlayer sleepingPlayer) -> {
                                if (sleepingPlayer.level() == level && sleepingPlayer.isSleeping()) {
                                    sleepingPlayer.stopSleepInBed(false, false);
                                }
                            }, null, 1L);
                        }
                    }
                }
                this.lastObservedWorldClock.put(
                    sync.worldId(),
                    new ObservedWorldClockState(sync.dayTicks(), System.currentTimeMillis(), level.isRaining(), level.isThundering())
                );
            } finally {
                APPLYING_INBOUND_WORLD_CLOCK_SYNC.remove();
            }
        });
    }

    private void runBackupMirrorSyncTick() {
        if (this.closed.get()) {
            return;
        }
        try {
            this.engine.syncDesignatedBackupRegions(null);
            this.engine.healPlayerDataReplicas();
            if (this.coldStorage != null
                && this.coldStorage.coldStore() instanceof dev.leafcraft.goldleaf.storage.ErasureCodedPeerBlobStore ecStore) {
                ecStore.healDegradedBlobs();
            }
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Off-tick RAID-1 mirror sync / heal tick failed: {}", ex.getMessage(), ex);
        }
    }

    /**
     * Periodically checkpoints every online player's live NBT and {@link GoldLeafShardStateService}
     * contributions over {@code 0x15} to their region's designated RAID-1 backup shard(s) so that
     * unexpected crashes or {@code SIGKILL} failover preserve player position, inventory, health,
     * XP, and HUD opt-in ({@code goldleaf-ADR-036} §3.6, {@code F-001}, {@code S-005}).
     */
    private void runPlayerFailoverCheckpointTick() {
        if (this.closed.get() || this.engine.isDraining()) {
            return;
        }
        try {
            final MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getPlayerList() == null) {
                return;
            }
            final List<net.minecraft.server.level.ServerPlayer> players = server.getPlayerList().getPlayers();
            if (players.isEmpty()) {
                return;
            }
            final List<String> fallbackPeers = this.engine.knownPeerShardIds();
            for (final net.minecraft.server.level.ServerPlayer player : players) {
                if (player == null || player.isRemoved() || player.hasDisconnected()) {
                    continue;
                }
                final ServerLevel level = player.level();
                final String worldId = GoldLeafShardLeaseTable.resolveWorldId(level);
                final int cx = player.chunkPosition().x();
                final int cz = player.chunkPosition().z();
                final int rx = Math.floorDiv(cx, 32);
                final int rz = Math.floorDiv(cz, 32);
                List<String> backupShards = this.engine.selectBackupShardsForRegion(worldId, rx, rz);
                if (backupShards.isEmpty()) {
                    backupShards = fallbackPeers;
                }
                if (backupShards.isEmpty()) {
                    continue;
                }
                final List<String> targets = List.copyOf(backupShards);
                final UUID playerId = player.getUUID();
                this.regionDispatcher.dispatch(level, cx, cz, () -> {
                    if (this.closed.get()
                        || player.isRemoved()
                        || player.hasDisconnected()
                        || !ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(player)) {
                        return;
                    }
                    final byte[] encoded;
                    try (net.minecraft.util.ProblemReporter.ScopedCollector reporter =
                        new net.minecraft.util.ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
                        final net.minecraft.world.level.storage.TagValueOutput output =
                            net.minecraft.world.level.storage.TagValueOutput.createWithContext(reporter, player.registryAccess());
                        player.saveWithoutId(output);
                        final net.minecraft.nbt.CompoundTag snapshotTag = output.buildResult();
                        GoldLeafShardStateService.global().capturePlayerContributions(player, targets.get(0), snapshotTag);
                        encoded = io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec.encode(snapshotTag);
                    } catch (final Exception ex) {
                        LOGGER.warn(
                            "[GoldLeaf-Shard S-004] Failed to serialize periodic 0x15 failover checkpoint for {}: {}",
                            player.getPlainTextName(),
                            ex.getMessage(),
                            ex
                        );
                        return;
                    }
                    if (encoded.length == 0 || this.closed.get()) {
                        return;
                    }
                    this.offTickIoExecutor.execute(() -> {
                        if (this.closed.get()) {
                            return;
                        }
                        for (final String targetShard : targets) {
                            this.engine.onPlayerStateSnapshotReady(level, playerId, targetShard, encoded);
                        }
                    });
                });
            }
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Off-tick 0x15 player failover checkpoint tick failed: {}", ex.getMessage(), ex);
        }
    }

    private void runSubscriptionRenewalTick() {
        if (this.closed.get()) {
            return;
        }
        try {
            this.subscriptionRenewTicks.increment();
            this.engine.renewActiveRegionSubscriptions();
            this.engine.pruneExpiredRegionSubscriptions();
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Shard S-004] 0x18 subscription renewal tick failed: {}", ex.getMessage(), ex);
        }
    }

    // =========================================================================
    // Live Defaults
    // =========================================================================

    private static @Nullable ServerLevel resolveLiveWorld(final String worldId) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null || worldId == null || worldId.isBlank()) {
            return null;
        }
        for (final ServerLevel level : server.getAllLevels()) {
            if (worldId.equals(GoldLeafShardLeaseTable.resolveWorldId(level))) {
                return level;
            }
        }
        return null;
    }

    private static void dispatchToFoliaRegion(
        final ServerLevel level,
        final int chunkX,
        final int chunkZ,
        final Runnable task
    ) {
        RegionizedServer.getInstance().taskQueue.queueTickTaskQueue(level, chunkX, chunkZ, task);
    }

    private static @Nullable LcaRegionStorageProvider resolveLiveStorageProvider(
        final String worldId,
        final String storageCategory
    ) {
        if (storageCategory != null && !storageCategory.isBlank() && !"region".equalsIgnoreCase(storageCategory)) {
            return null;
        }
        return LcaResidencyManager.global().getStorageProvider(worldId);
    }

    // =========================================================================
    // Telemetry & Lifecycle (S-002)
    // =========================================================================

    public long haloChunkBatchesDispatched() {
        return this.haloChunkBatchesDispatched.sum();
    }

    public long seamTicksDispatched() {
        return this.seamTicksDispatched.sum();
    }

    public long combatIntentsDispatched() {
        return this.combatIntentsDispatched.sum();
    }

    public long blockActionsDispatched() {
        return this.blockActionsDispatched.sum();
    }

    public long arqRetryTicks() {
        return this.arqRetryTicks.sum();
    }

    public long subscriptionRenewTicks() {
        return this.subscriptionRenewTicks.sum();
    }

    public long overlapDeltasRouted() {
        return this.overlapDeltasRouted.sum();
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        if (activeLiveInstance == this) {
            activeLiveInstance = null;
        }
        this.engine.setHaloBatchListener(null);
        this.engine.setSeamTickListener(null);
        this.engine.setCombatListener(null);
        this.engine.setAsyncBlockActionExecutor(null);
        this.engine.setLcaRegionChunkSource(null);
        this.engine.setLcaChunkDeltaListener(null);
        this.engine.setOffTickExecutor(null);
        if (this.coldStorage != null) {
            this.coldStorage.setPeerRegionHydrator(null);
        }
        this.activePeerHydrations.clear();
        this.maintenanceScheduler.shutdownNow();
        this.offTickIoExecutor.shutdownNow();
    }
}
