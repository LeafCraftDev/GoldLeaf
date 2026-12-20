package dev.leafcraft.goldleaf.audit;

import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.diagnostics.GoldLeafHistoryCommand;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardEngine;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTable;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import dev.leafcraft.goldleaf.sharding.ShardingBootstrapRegistrar;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrService;
import dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.StorageBootstrapRegistrar;
import dev.leafcraft.goldleaf.storage.StorageDaemonHistoryIpcClient;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedContainerDelta;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditBatch;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditResult;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.spi.PaperCompatStatusSpi.EntityStatusSnapshot;
import io.papermc.paper.spi.PaperCompatStatusSpi.ServerMetricsSnapshot;
import io.papermc.paper.spi.PaperCompatStatusSpi.TimestampedEntityStatus;
import io.papermc.paper.spi.PaperCompatStatusSpi.TimestampedServerMetrics;
import io.papermc.paper.spi.PaperHistorySpi;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.storage.TagValueInput;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 implementation of {@link WorldHistoryService} and {@link PaperHistorySpi.Provider},
 * unifying {@code goldleaf-ADR-054} (4D snapshots) and {@code goldleaf-ADR-055} (causal action
 * audit) for live server hooks, `/goldleaf history`, and third-party scanning/restoration plugins
 * ({@code PITR-07}, {@code AUDIT-04}, {@code AUDIT-08}, {@code S-002..S-005}).
 *
 * @governedBy goldleaf-ADR-054, goldleaf-ADR-055, goldleaf-ADR-001
 * @trace REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-003, S-004, S-005, F-001
 */
public final class GoldLeafWorldHistoryService implements WorldHistoryService, PaperHistorySpi.Provider, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafWorldHistoryService.class);
    private static final int WORKER_THREADS = 2;
    private static final int MAX_WORKER_QUEUE = 4_096;

    private static final GoldLeafWorldHistoryService GLOBAL = new GoldLeafWorldHistoryService(
        GoldLeafPitrService.global(),
        GoldLeafAuditService.global(),
        GoldLeafBulkBlockEditService.global(),
        GoldLeafHistoryCommand.global()
    );

    private final GoldLeafPitrService pitrService;
    private final GoldLeafAuditService auditService;
    private final GoldLeafBulkBlockEditService bulkEditService;
    private final GoldLeafHistoryCommand historyCommand;
    private final GoldLeafCoreProtectApiBridge coreProtectBridge;
    private final CoreProtectCompatView coreProtectView;
    private final Object workerLock = new Object();
    private final ConcurrentHashMap<String, ClaimHook> claimHooks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<LshdHistoryRpcCodec.RegionApplyResponse>> pendingRemoteApplies =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<LshdHistoryRpcCodec.PlayerDataSyncResponse>> pendingPlayerSyncs =
        new ConcurrentHashMap<>();
    private final LshdHistoryRpcCodec.FragmentReassembler rpcReassembler =
        new LshdHistoryRpcCodec.FragmentReassembler();
    private final java.util.concurrent.atomic.AtomicLong rpcFrameSeq = new java.util.concurrent.atomic.AtomicLong(1L);

    private volatile @Nullable ExecutorService offTickWorker;
    private volatile @Nullable GoldLeafPitrRestoreCoordinator pitrCoordinator;
    private volatile @Nullable GoldLeafAuditRollbackCoordinator auditCoordinator;
    private volatile @Nullable StorageDaemonHistoryIpcClient storageDaemonClient;
    private volatile @Nullable GoldLeafShardEngine shardEngine;
    private volatile BooleanSupplier tickThreadDetector = TickThread::isTickThread;
    private volatile Supplier<PaperCompatStatusSpi.@Nullable Provider> statusProviderSupplier = PaperCompatStatusSpi::get;

    public static GoldLeafWorldHistoryService global() {
        return GLOBAL;
    }

    private volatile List<String> redactedCommandPrefixes = List.of("/login", "/register", "/changepassword", "/l", "/reg");

    /** Overrides the tick-thread detector (used by unit tests to verify {@code S-005} on-tick vs off-tick paths). */
    public void setTickThreadDetectorForTest(final @Nullable BooleanSupplier detector) {
        final BooleanSupplier effective = detector != null ? detector : TickThread::isTickThread;
        this.tickThreadDetector = effective;
        this.coreProtectBridge.setTickThreadDetectorForTest(effective);
    }

    /** Overrides the {@link PaperCompatStatusSpi.Provider} lookup (used by unit tests for isolated status rings). */
    public void setStatusProviderSupplierForTest(final @Nullable Supplier<PaperCompatStatusSpi.@Nullable Provider> supplier) {
        this.statusProviderSupplier = supplier != null ? supplier : PaperCompatStatusSpi::get;
    }

    public GoldLeafWorldHistoryService(
        final GoldLeafPitrService pitrService,
        final GoldLeafAuditService auditService,
        final GoldLeafBulkBlockEditService bulkEditService,
        final GoldLeafHistoryCommand historyCommand
    ) {
        this.pitrService = Objects.requireNonNull(pitrService, "pitrService");
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.bulkEditService = Objects.requireNonNull(bulkEditService, "bulkEditService");
        this.historyCommand = Objects.requireNonNull(historyCommand, "historyCommand");
        this.coreProtectBridge = new GoldLeafCoreProtectApiBridge(auditService, false);
        this.coreProtectBridge.setStateSpecCodec(LIVE_STATE_CODEC);
        this.coreProtectView = new CoreProtectCompatViewImpl();
    }

    /**
     * Rebinds live restore/rollback coordinators, updates {@link GoldLeafCoreProtectApiBridge}
     * from {@link GoldLeafConfig}, attaches coordinators to {@link GoldLeafHistoryCommand}, and
     * refreshes {@link PaperHistorySpi} fast-path volatile flags.
     */
    public synchronized void reconfigure(final @Nullable GoldLeafConfig config) {
        reconfigure(config, StorageBootstrapRegistrar.getStorageDaemonHistoryIpcClient());
    }

    /**
     * Rebinds live restore/rollback coordinators with Layer 1 container provider/applier, optional
     * {@code storage-daemon} IPC client, sharding locality/RPC dispatchers, state-palette manifest,
     * and {@link PaperHistorySpi} fast-path volatile flags.
     */
    public synchronized void reconfigure(
        final @Nullable GoldLeafConfig config,
        final @Nullable StorageDaemonHistoryIpcClient daemonClient
    ) {
        this.storageDaemonClient = daemonClient;
        final boolean cpCompat = config != null
            && config.history != null
            && config.history.actions != null
            && config.history.actions.enabled
            && config.history.actions.coreProtectApiCompat;
        this.coreProtectBridge.setEnabled(cpCompat);
        this.redactedCommandPrefixes = normalizeRedactedCommandPrefixes(
            config != null && config.history != null && config.history.actions != null
                ? config.history.actions.redactCommands
                : null
        );

        final GoldLeafPitrRestoreCoordinator pitrCoord = new GoldLeafPitrRestoreCoordinator(
            this.pitrService,
            this.bulkEditService,
            GoldLeafWorldHistoryService::readLiveOrColdChunkVoxels,
            GoldLeafWorldHistoryService::readLiveOrColdContainers,
            GoldLeafWorldHistoryService::decodeBlockStateSpec,
            this::resolveRegionLocality,
            this::dispatchRemoteRegionApply,
            this::dispatchPlayerDataSync,
            -4
        );
        pitrCoord.setLiveContainerApplier(GoldLeafWorldHistoryService::applyLiveContainersOnRegionThread);

        final GoldLeafAuditRollbackCoordinator auditCoord = new GoldLeafAuditRollbackCoordinator(
            this.auditService,
            this.bulkEditService,
            GoldLeafWorldHistoryService::decodeBlockStateSpec,
            this::resolveRegionLocality,
            this::dispatchRemoteRegionApply,
            daemonClient
        );
        auditCoord.setLiveContainerDeltaApplier(GoldLeafWorldHistoryService::applyLiveContainerDeltasOnRegionThread);
        this.pitrCoordinator = pitrCoord;
        this.auditCoordinator = auditCoord;
        this.pitrService.setEpochCommitListener(
            this.auditService.isActive() ? this.auditService::enqueuePitrEpochCommitted : null
        );
        dev.leafcraft.goldleaf.storage.GoldLeafCrossPlaneRecoveryService.global().configure(
            config != null && config.history != null ? config.history.recovery : null
        );
        this.historyCommand.attachCoordinators(pitrCoord, auditCoord);
        this.historyCommand.attachStorageDaemonClient(daemonClient);
        this.historyCommand.setClaimVerifierSupplier(this::claimVerifierForActor);

        final GoldLeafShardEngine activeShard = ShardingBootstrapRegistrar.getActiveEngine();
        if (activeShard != null) {
            attachShardEngine(activeShard);
        }

        if (this.pitrService.isActive() || this.auditService.isActive()) {
            persistStatePaletteManifests();
        }

        PaperHistorySpi.register(this);
        WorldHistoryService.register(this);
    }

    /** Attaches or detaches {@link GoldLeafShardEngine} for {@code 0x27}/{@code 0x28} multi-node history RPCs. */
    public synchronized void attachShardEngine(final @Nullable GoldLeafShardEngine engine) {
        final GoldLeafShardEngine prev = this.shardEngine;
        if (prev != null && prev != engine) {
            prev.setHistoryQueryRpcListener(null);
            prev.setHistoryApplyRpcListener(null);
        }
        this.shardEngine = engine;
        if (engine != null) {
            engine.setHistoryQueryRpcListener(this::handleInboundHistoryQueryRpc);
            engine.setHistoryApplyRpcListener(this::handleInboundHistoryApplyRpc);
        }
    }

    @Override
    public void registerClaimHook(final String hookId, final ClaimHook hook) {
        Objects.requireNonNull(hookId, "hookId");
        Objects.requireNonNull(hook, "hook");
        this.claimHooks.put(hookId, hook);
    }

    @Override
    public void unregisterClaimHook(final String hookId) {
        Objects.requireNonNull(hookId, "hookId");
        this.claimHooks.remove(hookId);
    }

    /**
     * Builds the active {@link ClaimVerifier} enforcing all registered {@link ClaimHook} callbacks
     * ({@code S-003}), bypassing only when {@code hasOverridePermission} is explicitly {@code true}.
     */
    public ClaimVerifier claimVerifierForActor(final boolean hasOverridePermission) {
        if (hasOverridePermission || this.claimHooks.isEmpty()) {
            return ClaimVerifier.ALLOW_ALL;
        }
        return (actorUuid, worldId, x, y, z) -> {
            for (final Map.Entry<String, ClaimHook> entry : this.claimHooks.entrySet()) {
                try {
                    if (!entry.getValue().canModifyBlock(actorUuid, worldId, x, y, z)) {
                        return false;
                    }
                } catch (final RuntimeException ex) {
                    LOGGER.warn(
                        "[GoldLeaf-History S-003/S-004] ClaimHook '{}' threw for {} ({},{},{}); failing closed",
                        entry.getKey(), worldId, x, y, z, ex
                    );
                    return false;
                }
            }
            return true;
        };
    }

    private void persistStatePaletteManifests() {
        if (Block.BLOCK_STATE_REGISTRY.size() <= 0) {
            return;
        }
        final Map<Integer, String> palette = new LinkedHashMap<>(Block.BLOCK_STATE_REGISTRY.size());
        for (int id = 0; id < Block.BLOCK_STATE_REGISTRY.size(); id++) {
            final BlockState st = Block.BLOCK_STATE_REGISTRY.byId(id);
            if (st != null) {
                palette.put(id, formatBlockStateSpec(st));
            }
        }
        this.pitrService.writeStatePaletteManifest(palette);
        this.auditService.writeStatePaletteManifest(palette);
    }

    public @Nullable GoldLeafPitrRestoreCoordinator pitrCoordinator() {
        return this.pitrCoordinator;
    }

    public @Nullable GoldLeafAuditRollbackCoordinator auditCoordinator() {
        return this.auditCoordinator;
    }

    public GoldLeafCoreProtectApiBridge coreProtectBridge() {
        return this.coreProtectBridge;
    }

    /** Executes an off-tick task on the bounded history daemon pool ({@code S-005}). */
    public ExecutorService offTickExecutor() {
        ExecutorService exec = this.offTickWorker;
        if (exec != null && !exec.isShutdown()) {
            return exec;
        }
        synchronized (this.workerLock) {
            exec = this.offTickWorker;
            if (exec == null || exec.isShutdown()) {
                final java.util.concurrent.atomic.AtomicInteger idx = new java.util.concurrent.atomic.AtomicInteger(1);
                exec = new ThreadPoolExecutor(
                    WORKER_THREADS,
                    WORKER_THREADS,
                    60L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(MAX_WORKER_QUEUE),
                    r -> {
                        final Thread t = new Thread(r, "GoldLeaf-HistoryApiWorker-" + idx.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy()
                );
                this.offTickWorker = exec;
            }
            return exec;
        }
    }

    public void shutdown() {
        final ExecutorService exec;
        synchronized (this.workerLock) {
            exec = this.offTickWorker;
            this.offTickWorker = null;
        }
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(3L, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                exec.shutdownNow();
            }
        }
        PaperHistorySpi.refreshActiveFlags();
    }

    @Override
    public void close() {
        shutdown();
    }

    // ---- PaperHistorySpi.Provider ----

    @Override
    public boolean isActionsActive() {
        return this.auditService.isActive();
    }

    @Override
    public boolean isSnapshotsActive() {
        return this.pitrService.isActive();
    }

    @Override
    public boolean hasAnyInspectWandActive() {
        return this.historyCommand.hasAnyInspectWandEnabled();
    }

    @Override
    public long allocateRootCauseId() {
        return this.auditService.allocateRootCauseId();
    }

    @Override
    public void onBlockBreak(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        this.auditService.recordActionOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_BLOCK_BREAK,
            encodeBlockStateId(oldState),
            encodeBlockStateId(newState),
            0,
            rootCauseId
        );
    }

    @Override
    public void onBlockPlace(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        this.auditService.recordActionOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_BLOCK_PLACE,
            encodeBlockStateId(oldState),
            encodeBlockStateId(newState),
            0,
            rootCauseId
        );
    }

    @Override
    public void onBlockChange(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        this.auditService.recordActionOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_BLOCK_CHANGE,
            encodeBlockStateId(oldState),
            encodeBlockStateId(newState),
            0,
            rootCauseId
        );
    }

    @Override
    public void onChat(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String message
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final byte[] metaBytes = (message != null && !message.isEmpty())
            ? message.getBytes(StandardCharsets.UTF_8)
            : null;
        this.auditService.recordActionWithMetaOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_CHAT,
            0,
            0,
            0,
            0L,
            metaBytes
        );
    }

    @Override
    public void onCommand(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String commandLine
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final String sanitized = redactCommandLine(commandLine);
        final byte[] metaBytes = (sanitized != null && !sanitized.isEmpty())
            ? sanitized.getBytes(StandardCharsets.UTF_8)
            : null;
        this.auditService.recordActionWithMetaOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_COMMAND,
            0,
            0,
            0,
            0L,
            metaBytes
        );
    }

    @Override
    public void onEntityKill(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final String normalizedKey = entityTypeKey != null ? entityTypeKey.trim() : "";
        final byte[] metaBytes = !normalizedKey.isEmpty()
            ? normalizedKey.getBytes(StandardCharsets.UTF_8)
            : null;
        this.auditService.recordActionWithMetaOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_ENTITY_KILL,
            parseNonNegativeIntOrHash(normalizedKey),
            0,
            0,
            rootCauseId,
            metaBytes
        );
    }

    @Override
    public void onHangingPlace(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final String normalizedKey = entityTypeKey != null ? entityTypeKey.trim() : "";
        final byte[] metaBytes = !normalizedKey.isEmpty()
            ? normalizedKey.getBytes(StandardCharsets.UTF_8)
            : null;
        this.auditService.recordActionWithMetaOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_HANGING_PLACE,
            0,
            parseNonNegativeIntOrHash(normalizedKey),
            0,
            rootCauseId,
            metaBytes
        );
    }

    @Override
    public void onHangingBreak(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final String normalizedKey = entityTypeKey != null ? entityTypeKey.trim() : "";
        final byte[] metaBytes = !normalizedKey.isEmpty()
            ? normalizedKey.getBytes(StandardCharsets.UTF_8)
            : null;
        this.auditService.recordActionWithMetaOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_HANGING_BREAK,
            parseNonNegativeIntOrHash(normalizedKey),
            0,
            0,
            rootCauseId,
            metaBytes
        );
    }

    @Override
    public void onPlayerDisconnect(final UUID playerId) {
        if (playerId != null) {
            this.historyCommand.onPlayerDisconnect(playerId);
        }
    }

    @Override
    public void onMcaChunkWritten(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final byte[] uncompressedChunkNbt
    ) {
        if (!this.pitrService.isActive() || uncompressedChunkNbt == null || uncompressedChunkNbt.length == 0) {
            return;
        }
        try {
            final CompoundTag root = NbtIo.read(
                new DataInputStream(new ByteArrayInputStream(uncompressedChunkNbt)),
                NbtAccounter.unlimitedHeap()
            );
            if (root == null) {
                return;
            }
            final String normWorld = normalizeWorldId(worldId);
            final ListTag sectionsTag = root.getListOrEmpty("sections");
            if (!sectionsTag.isEmpty()) {
                final int minSecY = root.getIntOr("yPos", -4);
                int maxIdx = 23;
                for (final Tag t : sectionsTag) {
                    if (t instanceof CompoundTag sc) {
                        final int idx = sc.getByteOr("Y", (byte) 0) - minSecY;
                        if (idx > maxIdx && idx < 64) {
                            maxIdx = idx;
                        }
                    }
                }
                final int[][] sections = new int[maxIdx + 1][4096];
                for (final Tag t : sectionsTag) {
                    if (!(t instanceof CompoundTag sc)) {
                        continue;
                    }
                    final int idx = sc.getByteOr("Y", (byte) 0) - minSecY;
                    if (idx < 0 || idx >= sections.length || !sc.contains("block_states")) {
                        continue;
                    }
                    final CompoundTag bs = sc.getCompoundOrEmpty("block_states");
                    final ListTag pal = bs.getListOrEmpty("palette");
                    if (pal.isEmpty()) {
                        continue;
                    }
                    final int[] palIds = new int[pal.size()];
                    for (int i = 0; i < pal.size(); i++) {
                        palIds[i] = LIVE_STATE_CODEC.encodeBlockState(formatPaletteTag(pal.getCompoundOrEmpty(i)));
                    }
                    if (palIds.length == 1) {
                        if (palIds[0] != 0) {
                            Arrays.fill(sections[idx], palIds[0]);
                        }
                        continue;
                    }
                    final long[] data = bs.getLongArray("data").orElse(new long[0]);
                    if (data.length == 0) {
                        continue;
                    }
                    final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palIds.length - 1));
                    final long mask = (1L << bits) - 1L;
                    final int perLong = 64 / bits;
                    for (int i = 0; i < 4096; i++) {
                        final int li = i / perLong;
                        if (li >= data.length) {
                            break;
                        }
                        final int pIdx = (int) ((data[li] >>> ((i % perLong) * bits)) & mask);
                        if (pIdx >= 0 && pIdx < palIds.length) {
                            sections[idx][i] = palIds[pIdx];
                        }
                    }
                }
                this.pitrService.stageChunkVoxelsOffTick(normWorld, chunkX, chunkZ, sections);
            }
            final Map<String, byte[]> blockEntities = LcaRegionStorageProvider.extractBlockEntitiesForPitr(uncompressedChunkNbt);
            if (!blockEntities.isEmpty()) {
                final int localIdx = ((chunkZ & 31) << 5) | (chunkX & 31);
                this.pitrService.stageLayerNbtOffTick(
                    LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK,
                    normWorld,
                    chunkX >> 5,
                    chunkZ >> 5,
                    localIdx,
                    blockEntities
                );
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed staging .mca chunk {} ({},{})", worldId, chunkX, chunkZ, ex);
        }
    }

    private static String formatPaletteTag(final CompoundTag entry) {
        final String name = entry.getStringOr("Name", "minecraft:air");
        if (!entry.contains("Properties")) {
            return name;
        }
        final CompoundTag props = entry.getCompoundOrEmpty("Properties");
        if (props.isEmpty()) {
            return name;
        }
        final StringBuilder sb = new StringBuilder(name).append('[');
        boolean first = true;
        for (final String k : props.keySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(k).append('=').append(props.getStringOr(k, ""));
        }
        sb.append(']');
        return sb.toString();
    }

    @Override
    public void onContainerTransfer(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int itemRegistryId,
        final int signedDelta,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()
            || signedDelta == 0
            || Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get())) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final int action = signedDelta > 0
            ? LcauArchiveFormat.ACTION_CONTAINER_ADD
            : LcauArchiveFormat.ACTION_CONTAINER_REMOVE;
        this.auditService.recordActionOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            action,
            itemRegistryId,
            0,
            Math.abs(signedDelta),
            rootCauseId
        );
    }

    @Override
    public void onRegionChunkSaved(final String worldId, final int chunkX, final int chunkZ) {
        if (!this.auditService.isActive() || worldId == null) {
            return;
        }
        this.auditService.notifyChunkSavedOffTick(normalizeWorldId(worldId), chunkX >> 5, chunkZ >> 5);
    }

    @Override
    public void onSignEdit(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState signState
    ) {
        onSignEdit(level, pos, actorUuid, actorName, signState, null);
    }

    @Override
    public void onSignEdit(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState signState,
        final @Nullable String signText
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final int stateId = encodeBlockStateId(signState);
        final byte[] metaBytes = (signText != null && !signText.isEmpty())
            ? signText.getBytes(StandardCharsets.UTF_8)
            : null;
        this.auditService.recordActionWithMetaOnRegionThread(
            level.dimension().identifier().toString(),
            level.getGameTime(),
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            actorId,
            LcauArchiveFormat.ACTION_SIGN_EDIT,
            stateId,
            stateId,
            0,
            0L,
            metaBytes
        );
    }

    @Override
    public boolean tryHandleInspectWandClick(
        final ServerPlayer player,
        final ServerLevel level,
        final BlockPos pos
    ) {
        if (!this.historyCommand.isInspectWandEnabled(player.getUUID())) {
            return false;
        }
        final String worldId = level.dimension().identifier().toString();
        final org.bukkit.entity.Player bukkitPlayer = player.getBukkitEntity();
        this.historyCommand.inspectCoordinateAsync(bukkitPlayer, worldId, pos.getX(), pos.getY(), pos.getZ());
        return true;
    }

    @Override
    public void onPlayerDataSaved(final UUID playerId, final byte[] compressedNbt) {
        if (!this.pitrService.isActive() || playerId == null || compressedNbt == null || compressedNbt.length == 0) {
            return;
        }
        final byte[] copy = compressedNbt.clone();
        final int hash = playerId.hashCode();
        final int localIdx = hash & 1023;
        final int rx = (hash >>> 10) & 255;
        final int rz = (hash >>> 18) & 255;
        offTickExecutor().execute(() -> this.pitrService.stageLayerNbtOffTick(
            LcpArchiveFormat.LAYER_PLAYERDATA,
            "global",
            rx,
            rz,
            localIdx,
            Map.of(playerId + ".dat", copy)
        ));
    }

    // ---- WorldHistoryService ----

    @Override
    public boolean isSnapshotsEnabled() {
        return this.pitrService.isActive();
    }

    @Override
    public boolean isActionsEnabled() {
        return this.auditService.isActive();
    }

    @Override
    public boolean isCoreProtectCompatEnabled() {
        return this.coreProtectBridge.isEnabled();
    }

    @Override
    public CoreProtectCompatView coreProtectCompat() {
        return this.coreProtectView;
    }

    @Override
    public ServiceStatus status() {
        final GoldLeafPitrService.StatusSummary pitr = this.pitrService.statusSummary();
        final GoldLeafAuditService.StatusSummary act = this.auditService.statusSummary();
        return new ServiceStatus(
            pitr.enabled(),
            act.enabled(),
            act.linkedToSnapshots(),
            this.coreProtectBridge.isEnabled(),
            pitr.mode(),
            act.mode(),
            pitr.epochCount(),
            act.segmentCount(),
            act.ringDropsTotal()
        );
    }

    @Override
    public boolean recordBlockPlace(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final @Nullable String oldStateSpec,
        final String newStateSpec,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        return this.auditService.recordActionOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            LcauArchiveFormat.ACTION_BLOCK_PLACE,
            LIVE_STATE_CODEC.encodeBlockState(oldStateSpec),
            LIVE_STATE_CODEC.encodeBlockState(newStateSpec),
            0,
            rootCauseId
        );
    }

    @Override
    public boolean recordBlockBreak(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String oldStateSpec,
        final @Nullable String newStateSpec,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        return this.auditService.recordActionOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            LcauArchiveFormat.ACTION_BLOCK_BREAK,
            LIVE_STATE_CODEC.encodeBlockState(oldStateSpec),
            LIVE_STATE_CODEC.encodeBlockState(newStateSpec),
            0,
            rootCauseId
        );
    }

    @Override
    public boolean recordContainerTransaction(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String itemSpec,
        final int signedDelta,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive() || signedDelta == 0) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final int action = signedDelta > 0
            ? LcauArchiveFormat.ACTION_CONTAINER_ADD
            : LcauArchiveFormat.ACTION_CONTAINER_REMOVE;
        return this.auditService.recordActionOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            action,
            LIVE_STATE_CODEC.encodeItem(itemSpec),
            0,
            Math.abs(signedDelta),
            rootCauseId
        );
    }

    @Override
    public boolean recordSignEdit(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String signBlockStateSpec,
        final String signText,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final int signStateId = LIVE_STATE_CODEC.encodeBlockState(signBlockStateSpec);
        final byte[] metaBytes = (signText != null && !signText.isEmpty())
            ? signText.getBytes(StandardCharsets.UTF_8)
            : null;
        return this.auditService.recordActionWithMetaOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            LcauArchiveFormat.ACTION_SIGN_EDIT,
            signStateId,
            signStateId,
            0,
            rootCauseId,
            metaBytes
        );
    }

    @Override
    public boolean recordChat(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String message
    ) {
        if (!this.auditService.isActive()) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final byte[] metaBytes = (message != null && !message.isEmpty())
            ? message.getBytes(StandardCharsets.UTF_8)
            : null;
        return this.auditService.recordActionWithMetaOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            LcauArchiveFormat.ACTION_CHAT,
            0,
            0,
            0,
            0L,
            metaBytes
        );
    }

    @Override
    public boolean recordCommand(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String commandLine
    ) {
        if (!this.auditService.isActive()) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final String sanitized = redactCommandLine(commandLine);
        final byte[] metaBytes = (sanitized != null && !sanitized.isEmpty())
            ? sanitized.getBytes(StandardCharsets.UTF_8)
            : null;
        return this.auditService.recordActionWithMetaOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            LcauArchiveFormat.ACTION_COMMAND,
            0,
            0,
            0,
            0L,
            metaBytes
        );
    }

    @Override
    public boolean recordEntityKill(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String entityTypeSpec,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final String normalizedKey = entityTypeSpec != null ? entityTypeSpec.trim() : "";
        final byte[] metaBytes = !normalizedKey.isEmpty()
            ? normalizedKey.getBytes(StandardCharsets.UTF_8)
            : null;
        return this.auditService.recordActionWithMetaOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            LcauArchiveFormat.ACTION_ENTITY_KILL,
            parseNonNegativeIntOrHash(normalizedKey),
            0,
            0,
            rootCauseId,
            metaBytes
        );
    }

    @Override
    public boolean recordHangingPlace(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String entityTypeSpec,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final String normalizedKey = entityTypeSpec != null ? entityTypeSpec.trim() : "";
        final byte[] metaBytes = !normalizedKey.isEmpty()
            ? normalizedKey.getBytes(StandardCharsets.UTF_8)
            : null;
        return this.auditService.recordActionWithMetaOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            LcauArchiveFormat.ACTION_HANGING_PLACE,
            0,
            parseNonNegativeIntOrHash(normalizedKey),
            0,
            rootCauseId,
            metaBytes
        );
    }

    @Override
    public boolean recordHangingBreak(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String entityTypeSpec,
        final long rootCauseId
    ) {
        if (!this.auditService.isActive()) {
            return false;
        }
        final String worldId = normalizeWorldId(worldName);
        final int actorId = this.auditService.resolveOrRegisterActor(actorUuid, actorName);
        final String normalizedKey = entityTypeSpec != null ? entityTypeSpec.trim() : "";
        final byte[] metaBytes = !normalizedKey.isEmpty()
            ? normalizedKey.getBytes(StandardCharsets.UTF_8)
            : null;
        return this.auditService.recordActionWithMetaOnRegionThread(
            worldId,
            resolveWorldTick(worldId),
            x,
            y,
            z,
            actorId,
            LcauArchiveFormat.ACTION_HANGING_BREAK,
            parseNonNegativeIntOrHash(normalizedKey),
            0,
            0,
            rootCauseId,
            metaBytes
        );
    }

    @Override
    public CompletableFuture<List<ActionRecord>> inspectBlockAsync(
        final String worldName,
        final int x,
        final int y,
        final int z,
        final long minTick,
        final long maxTick
    ) {
        if (!this.auditService.isActive()) {
            return CompletableFuture.completedFuture(List.of());
        }
        final String worldId = normalizeWorldId(worldName);
        return CompletableFuture.supplyAsync(() -> {
            try {
                final List<AuditEvent> events = this.auditService.inspectBlockOffTick(
                    worldId, x, y, z, minTick, maxTick, false
                ).events();
                return toActionRecords(events);
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<List<ActionRecord>> lookupRadiusAsync(
        final String worldName,
        final int cx,
        final int cy,
        final int cz,
        final int radius,
        final @Nullable String actorName,
        final long minTick,
        final long maxTick
    ) {
        if (!this.auditService.isActive()) {
            return CompletableFuture.completedFuture(List.of());
        }
        final String worldId = normalizeWorldId(worldName);
        return CompletableFuture.supplyAsync(() -> {
            try {
                final Integer actorId = actorName != null ? this.auditService.findActorIdByName(actorName) : null;
                if (actorName != null && actorId == null) {
                    return List.of();
                }
                final List<AuditEvent> events = this.auditService.lookupRadiusOffTick(
                    worldId, cx, cy, cz, radius, actorId, minTick, maxTick
                ).events();
                return toActionRecords(events);
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<List<ActionRecord>> lookupActorAsync(
        final String actorName,
        final long minTick,
        final long maxTick
    ) {
        if (!this.auditService.isActive()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                final Integer actorId = this.auditService.findActorIdByName(actorName);
                if (actorId == null) {
                    return List.of();
                }
                final List<AuditEvent> events = this.auditService.lookupActorOffTick(
                    actorId, minTick, maxTick
                ).events();
                return toActionRecords(events);
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<List<ActionRecord>> lookupRecentAsync(
        final String worldName,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final @Nullable String actorName,
        final long minTick,
        final long maxTick,
        final int limit
    ) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1, got " + limit);
        }
        if (!this.auditService.isActive()) {
            return CompletableFuture.completedFuture(List.of());
        }
        final String worldId = normalizeWorldId(worldName);
        return CompletableFuture.supplyAsync(() -> {
            try {
                final Integer actorId = actorName != null ? this.auditService.findActorIdByName(actorName) : null;
                if (actorName != null && actorId == null) {
                    return List.of();
                }
                final List<AuditEvent> events = this.auditService.lookupRecentOffTick(
                    worldId,
                    Math.min(minX, maxX),
                    Math.max(minX, maxX),
                    Math.min(minY, maxY),
                    Math.max(minY, maxY),
                    Math.min(minZ, maxZ),
                    Math.max(minZ, maxZ),
                    actorId,
                    minTick,
                    maxTick,
                    limit
                ).events();
                return toActionRecords(events);
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<List<SnapshotInfo>> listSnapshotsAsync() {
        if (!this.pitrService.isActive()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                final List<EpochSnapshot> snaps = this.pitrService.listSnapshots();
                final List<SnapshotInfo> out = new ArrayList<>(snaps.size());
                for (final EpochSnapshot s : snaps) {
                    out.add(new SnapshotInfo(s.epochId(), s.tier().name(), s.wallTimeMillis(), s.entries().size()));
                }
                return List.copyOf(out);
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<Long> createCheckpointAsync() {
        if (!this.pitrService.isActive()) {
            return CompletableFuture.completedFuture(-1L);
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                final EpochSnapshot committed = this.pitrService.flushStagedEpochNow(
                    System.currentTimeMillis(), EpochTier.HOT
                );
                return committed != null ? committed.epochId() : -1L;
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<RestoreOutcome> rollbackPlayerAsync(
        final String worldName,
        final String targetActorName,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final long minTick,
        final long maxTick,
        final String conflictPolicy,
        final String containerPolicy,
        final UUID requesterUuid,
        final String requesterName
    ) {
        final GoldLeafAuditRollbackCoordinator coord = this.auditCoordinator;
        if (!this.auditService.isActive() || coord == null) {
            return CompletableFuture.completedFuture(new RestoreOutcome(
                LshdHistoryRpcCodec.STATUS_POLICY_DISABLED,
                null, 0, 0, 0, 0,
                "GoldLeaf action history is not active"
            ));
        }
        final String worldId = normalizeWorldId(worldName);
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int maxBlocks = (cfg != null && cfg.history != null && cfg.history.actions != null)
            ? cfg.history.actions.rollbackMaxBlocks
            : 262_144;
        final String offlinePolicy = (cfg != null && cfg.history != null && cfg.history.commands != null)
            ? cfg.history.commands.offlineRegionPolicy
            : "reject";

        return CompletableFuture.supplyAsync(() -> {
            try {
                final Integer actorId = this.auditService.findActorIdByName(targetActorName);
                if (actorId == null) {
                    return new RestoreOutcome(
                        LshdHistoryRpcCodec.STATUS_NOT_FOUND,
                        null, 0, 0, 0, 0,
                        "Unknown actor: " + targetActorName
                    );
                }
                final ConflictPolicy cp = GoldLeafAuditService.parseConflictPolicy(conflictPolicy);
                final ContainerPolicy ctp = ContainerPolicy.parse(containerPolicy);
                final GoldLeafAuditRollbackCoordinator.PreparedRollback prepared = coord.planPlayerRollback(
                    worldId, actorId, minX, minY, minZ, maxX, maxY, maxZ, minTick, maxTick, cp, ctp, maxBlocks
                );
                final GoldLeafAuditRollbackCoordinator.RollbackExecutionReport rep = coord.executeRollback(
                    prepared, requesterUuid, requesterName, claimVerifierForActor(false), offlinePolicy, false
                ).join();
                return toRestoreOutcome(rep);
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<RestoreOutcome> rollbackCauseAsync(
        final String worldName,
        final long rootCauseId,
        final String conflictPolicy,
        final String containerPolicy,
        final UUID requesterUuid,
        final String requesterName
    ) {
        final GoldLeafAuditRollbackCoordinator coord = this.auditCoordinator;
        if (!this.auditService.isActive() || coord == null) {
            return CompletableFuture.completedFuture(new RestoreOutcome(
                LshdHistoryRpcCodec.STATUS_POLICY_DISABLED,
                null, 0, 0, 0, 0,
                "GoldLeaf action history is not active"
            ));
        }
        final String worldId = normalizeWorldId(worldName);
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int maxBlocks = (cfg != null && cfg.history != null && cfg.history.actions != null)
            ? cfg.history.actions.rollbackMaxBlocks
            : 262_144;
        final String offlinePolicy = (cfg != null && cfg.history != null && cfg.history.commands != null)
            ? cfg.history.commands.offlineRegionPolicy
            : "reject";

        return CompletableFuture.supplyAsync(() -> {
            try {
                final ConflictPolicy cp = GoldLeafAuditService.parseConflictPolicy(conflictPolicy);
                final ContainerPolicy ctp = ContainerPolicy.parse(containerPolicy);
                final GoldLeafAuditRollbackCoordinator.PreparedRollback prepared = coord.planCausalUndo(
                    worldId, rootCauseId, cp, ctp, maxBlocks
                );
                final GoldLeafAuditRollbackCoordinator.RollbackExecutionReport rep = coord.executeRollback(
                    prepared, requesterUuid, requesterName, claimVerifierForActor(false), offlinePolicy, false
                ).join();
                return toRestoreOutcome(rep);
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<RestoreOutcome> rewindBoxAsync(
        final String worldName,
        final long targetEpochId,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final String containerPolicy,
        final UUID requesterUuid,
        final String requesterName
    ) {
        final GoldLeafPitrRestoreCoordinator coord = this.pitrCoordinator;
        if (!this.pitrService.isActive() || coord == null) {
            return CompletableFuture.completedFuture(new RestoreOutcome(
                LshdHistoryRpcCodec.STATUS_POLICY_DISABLED,
                null, 0, 0, 0, 0,
                "GoldLeaf snapshots are not active"
            ));
        }
        final String worldId = normalizeWorldId(worldName);
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int maxBlocks = (cfg != null && cfg.history != null && cfg.history.snapshots != null)
            ? cfg.history.snapshots.liveRewindMaxBlocks
            : 262_144;
        final String offlinePolicy = (cfg != null && cfg.history != null && cfg.history.commands != null)
            ? cfg.history.commands.offlineRegionPolicy
            : "reject";

        return CompletableFuture.supplyAsync(() -> {
            try {
                final ContainerPolicy ctp = ContainerPolicy.parse(containerPolicy);
                final GoldLeafPitrRestoreCoordinator.RewindPlan plan = coord.planRewind(
                    worldId, targetEpochId, minX, minY, minZ, maxX, maxY, maxZ, ctp, List.of(), maxBlocks
                );
                final GoldLeafPitrRestoreCoordinator.RewindExecutionReport rep = coord.executeRewind(
                    plan, requesterUuid, requesterName, claimVerifierForActor(false), offlinePolicy, false
                ).join();
                return toRestoreOutcome(rep);
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    @Override
    public CompletableFuture<RestoreOutcome> undoAsync(
        final UUID undoId,
        final UUID requesterUuid,
        final String requesterName
    ) {
        final GoldLeafPitrRestoreCoordinator pitrCoord = this.pitrCoordinator;
        final GoldLeafAuditRollbackCoordinator auditCoord = this.auditCoordinator;
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int maxBlocks = (cfg != null && cfg.history != null && cfg.history.snapshots != null)
            ? cfg.history.snapshots.liveRewindMaxBlocks
            : 262_144;
        final String offlinePolicy = (cfg != null && cfg.history != null && cfg.history.commands != null)
            ? cfg.history.commands.offlineRegionPolicy
            : "reject";

        return CompletableFuture.supplyAsync(() -> {
            try {
                if (pitrCoord != null && pitrCoord.hasUndoScope(undoId)) {
                    return toRestoreOutcome(pitrCoord.executeUndo(
                        undoId, requesterUuid, requesterName, claimVerifierForActor(false), offlinePolicy, maxBlocks
                    ).join());
                }
                if (auditCoord != null && auditCoord.hasUndoBatch(undoId)) {
                    return toRestoreOutcome(auditCoord.executeUndo(
                        undoId, requesterUuid, requesterName, claimVerifierForActor(false)
                    ).join());
                }
                return new RestoreOutcome(
                    LshdHistoryRpcCodec.STATUS_NOT_FOUND,
                    null, 0, 0, 0, 0,
                    "Unknown undoId: " + undoId
                );
            } catch (final IOException ex) {
                throw new CompletionException(ex);
            }
        }, offTickExecutor());
    }

    // ---- Scoped Async Historical Read Views & ADR-044 Class 1 Sync Temporal Getters ----

    @Override
    public CompletableFuture<TemporalWorldView> openWorldViewAsync(
        final String worldName,
        final TemporalQuery query,
        final int layerMask,
        final ResolutionPolicy policy
    ) {
        Objects.requireNonNull(worldName, "worldName");
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(policy, "policy");
        final String worldId = normalizeWorldId(worldName);
        final int minSectionY = resolveMinSectionY(worldId);

        if (policy == ResolutionPolicy.RAM_ONLY) {
            final long tick = query.kind() == CoordinateKind.SERVER_TICK ? query.value() : -1L;
            final long wallMs = query.kind() == CoordinateKind.WALL_TIME_MILLIS ? query.value() : System.currentTimeMillis();
            final boolean hasRam = this.pitrService.isActive()
                || this.auditService.isActive()
                || isStatusPlaneActiveForView();
            final ResolutionQuality quality = hasRam ? ResolutionQuality.RAM_RING_ONLY : ResolutionQuality.UNAVAILABLE;
            final ViewProvenance prov = new ViewProvenance(
                quality,
                -1L,
                wallMs,
                tick,
                worldId,
                !hasRam,
                hasRam ? null : "No active RAM history or status rings available"
            );
            return CompletableFuture.completedFuture(new GoldLeafTemporalWorldView(
                worldId,
                prov,
                layerMask,
                policy,
                minSectionY,
                null,
                this.pitrService,
                this.auditService,
                this.statusProviderSupplier,
                this.tickThreadDetector,
                GoldLeafWorldHistoryService::decodeBlockStateSpec,
                this.auditService.isActive() && tick >= 0L,
                tick,
                wallMs
            ));
        }

        return CompletableFuture.supplyAsync(() -> openDiskBackedViewOffTick(worldId, query, layerMask, policy, minSectionY), offTickExecutor());
    }

    private TemporalWorldView openDiskBackedViewOffTick(
        final String worldId,
        final TemporalQuery query,
        final int layerMask,
        final ResolutionPolicy policy,
        final int minSectionY
    ) {
        if (!this.pitrService.isActive() && !this.auditService.isActive()) {
            final ViewProvenance prov = new ViewProvenance(
                ResolutionQuality.UNAVAILABLE,
                -1L,
                0L,
                -1L,
                worldId,
                true,
                this.storageDaemonClient != null
                    ? "Local standalone archive is inactive (clustered storage-daemon mode)"
                    : "GoldLeaf snapshot and action history services are disabled"
            );
            return new GoldLeafTemporalWorldView(
                worldId, prov, layerMask, policy, minSectionY, null,
                this.pitrService, this.auditService, this.statusProviderSupplier, this.tickThreadDetector,
                GoldLeafWorldHistoryService::decodeBlockStateSpec, false, -1L, 0L
            );
        }

        long pinnedEpochId = -1L;
        try {
            EpochSnapshot snap = null;
            if (this.pitrService.isActive()) {
                snap = resolveSnapshotForQuery(query);
            }
            if (snap != null) {
                this.pitrService.pinEpoch(snap.epochId());
                pinnedEpochId = snap.epochId();
            }
            final boolean replayAudit = policy == ResolutionPolicy.EXACT_IF_AVAILABLE
                && query.kind() == CoordinateKind.SERVER_TICK
                && this.auditService.isActive();
            final long targetTick = query.kind() == CoordinateKind.SERVER_TICK ? query.value() : -1L;
            final long resolvedWallMs = snap != null
                ? snap.wallTimeMillis()
                : (query.kind() == CoordinateKind.WALL_TIME_MILLIS ? query.value() : 0L);

            final ResolutionQuality quality;
            final boolean degraded;
            final @Nullable String diag;
            if (snap == null && !replayAudit) {
                quality = ResolutionQuality.UNAVAILABLE;
                degraded = true;
                diag = "No snapshot epoch matched " + query.kind() + "=" + query.value();
            } else if (replayAudit) {
                quality = ResolutionQuality.EXACT_TICK;
                degraded = snap == null;
                diag = snap == null ? "Resolved via ADR-055 action archive without base snapshot epoch" : null;
            } else {
                quality = ResolutionQuality.EPOCH_APPROXIMATED;
                degraded = false;
                diag = null;
            }

            final ViewProvenance prov = new ViewProvenance(
                quality,
                snap != null ? snap.epochId() : -1L,
                resolvedWallMs,
                targetTick,
                worldId,
                degraded,
                diag
            );
            return new GoldLeafTemporalWorldView(
                worldId,
                prov,
                layerMask,
                policy,
                minSectionY,
                snap,
                this.pitrService,
                this.auditService,
                this.statusProviderSupplier,
                this.tickThreadDetector,
                GoldLeafWorldHistoryService::decodeBlockStateSpec,
                replayAudit,
                targetTick,
                resolvedWallMs
            );
        } catch (final IOException | RuntimeException ex) {
            if (pinnedEpochId > 0L) {
                this.pitrService.unpinEpoch(pinnedEpochId);
            }
            if (ex instanceof IOException io) {
                throw new CompletionException(io);
            }
            throw (RuntimeException) ex;
        }
    }

    @Override
    public TemporalBlockResult getBlockStateAt(
        final String worldName,
        final int x,
        final int y,
        final int z,
        final TemporalQuery query
    ) {
        Objects.requireNonNull(worldName, "worldName");
        Objects.requireNonNull(query, "query");
        final boolean onTickThread = this.tickThreadDetector.getAsBoolean();
        if (onTickThread && PaperCompatLocalitySpi.isStrictLocalityMode()) {
            PaperCompatLocalitySpi.recordImplicitReadAudit("WorldHistoryService#getBlockStateAt");
            return new TemporalBlockResult(
                TemporalReadOutcome.REJECTED_STRICT_MODE,
                ResolutionQuality.UNAVAILABLE,
                null,
                -1L,
                -1L,
                0L,
                "Rejected under -Dgoldleaf.locality.strict=true on tick thread"
            );
        }
        if (!this.pitrService.isActive() && !this.auditService.isActive()) {
            return new TemporalBlockResult(
                TemporalReadOutcome.DISABLED,
                ResolutionQuality.UNAVAILABLE,
                null,
                -1L,
                -1L,
                0L,
                "GoldLeaf snapshot and action history services are disabled"
            );
        }

        final String worldId = normalizeWorldId(worldName);
        final int minSectionY = resolveMinSectionY(worldId);

        // Tier 1 (ADR-044 Class 1): Lock-free RAM ring + owning-region/staged voxel baseline (safe on ANY thread).
        if (query.kind() == CoordinateKind.SERVER_TICK && this.auditService.isActive()) {
            final RegionAuditRing.PeekResult peek =
                this.auditService.peekRecentBlockStateInRam(worldId, x, y, z, query.value());
            if (peek.status() == RegionAuditRing.PeekStatus.EXACT_STATE) {
                return new TemporalBlockResult(
                    TemporalReadOutcome.HIT,
                    ResolutionQuality.EXACT_TICK,
                    decodeBlockStateSpec(peek.blockStateId()),
                    -1L,
                    peek.resolvedTick(),
                    0L,
                    null
                );
            }
            if (peek.status() == RegionAuditRing.PeekStatus.UNMODIFIED_SINCE_TARGET) {
                final Integer ramState = readRamResidentBlockStateId(worldId, x, y, z, minSectionY, onTickThread);
                if (ramState != null) {
                    return new TemporalBlockResult(
                        TemporalReadOutcome.HIT,
                        ResolutionQuality.EXACT_TICK,
                        decodeBlockStateSpec(ramState),
                        -1L,
                        query.value(),
                        0L,
                        null
                    );
                }
            }
        }

        // Tier 2 (S-005 hard boundary): Never block a tick thread on cold disk or remote storage RPCs.
        if (onTickThread) {
            PaperCompatLocalitySpi.recordImplicitReadAudit("WorldHistoryService#getBlockStateAt[cold-rejected]");
            return new TemporalBlockResult(
                TemporalReadOutcome.REJECTED_COLD_ON_TICK_THREAD,
                ResolutionQuality.UNAVAILABLE,
                null,
                -1L,
                -1L,
                0L,
                "Target falls outside RAM-resident rings on a tick thread; use openWorldViewAsync off-tick (S-005)"
            );
        }

        // Tier 3 (Off-tick synchronous cold archive resolution): safe off-tick, zero S-005 violation.
        return resolveBlockStateFromColdArchiveOffTick(worldId, x, y, z, query, minSectionY);
    }

    @Override
    public TemporalEntityResult getEntityStatusAt(final UUID entityId, final TemporalQuery query) {
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(query, "query");
        final boolean onTickThread = this.tickThreadDetector.getAsBoolean();
        if (onTickThread && PaperCompatLocalitySpi.isStrictLocalityMode()) {
            PaperCompatLocalitySpi.recordImplicitReadAudit("WorldHistoryService#getEntityStatusAt");
            return new TemporalEntityResult(
                TemporalReadOutcome.REJECTED_STRICT_MODE,
                ResolutionQuality.UNAVAILABLE,
                null,
                "Rejected under -Dgoldleaf.locality.strict=true on tick thread"
            );
        }
        final PaperCompatStatusSpi.Provider status = this.statusProviderSupplier.get();
        if (status == null || !status.isStatusPlaneActive()) {
            return new TemporalEntityResult(
                TemporalReadOutcome.DISABLED,
                ResolutionQuality.UNAVAILABLE,
                null,
                "GlobalStatusPlane is inactive"
            );
        }
        final TimestampedEntityStatus found;
        final ResolutionQuality quality;
        switch (query.kind()) {
            case SERVER_TICK -> {
                found = status.getEntityStatusAtTick(entityId, query.value());
                quality = found != null && found.snapshot().publishedTick() == query.value()
                    ? ResolutionQuality.EXACT_TICK
                    : ResolutionQuality.RAM_RING_ONLY;
            }
            case WALL_TIME_MILLIS -> {
                found = status.getEntityStatusAtWallTime(entityId, query.value());
                quality = ResolutionQuality.RAM_RING_ONLY;
            }
            case EPOCH_ID -> {
                if (onTickThread) {
                    return new TemporalEntityResult(
                        TemporalReadOutcome.REJECTED_COLD_ON_TICK_THREAD,
                        ResolutionQuality.UNAVAILABLE,
                        null,
                        "Resolving EPOCH_ID wall-time from disk is prohibited on tick threads (S-005)"
                    );
                }
                final long epochWallMs = resolveEpochWallTimeOffTick(query.value());
                if (epochWallMs <= 0L) {
                    return new TemporalEntityResult(
                        TemporalReadOutcome.NOT_FOUND,
                        ResolutionQuality.UNAVAILABLE,
                        null,
                        "Epoch not found: " + query.value()
                    );
                }
                found = status.getEntityStatusAtWallTime(entityId, epochWallMs);
                quality = ResolutionQuality.RAM_RING_ONLY;
            }
            default -> {
                found = null;
                quality = ResolutionQuality.UNAVAILABLE;
            }
        }
        if (found == null) {
            return new TemporalEntityResult(
                TemporalReadOutcome.NOT_FOUND,
                ResolutionQuality.UNAVAILABLE,
                null,
                "No entity status sample retained for " + entityId + " at " + query.kind() + "=" + query.value()
            );
        }
        return new TemporalEntityResult(TemporalReadOutcome.HIT, quality, toTemporalEntityStatus(found), null);
    }

    @Override
    public TemporalMetricsResult getServerMetricsAt(final TemporalQuery query) {
        Objects.requireNonNull(query, "query");
        final boolean onTickThread = this.tickThreadDetector.getAsBoolean();
        if (onTickThread && PaperCompatLocalitySpi.isStrictLocalityMode()) {
            PaperCompatLocalitySpi.recordImplicitReadAudit("WorldHistoryService#getServerMetricsAt");
            return new TemporalMetricsResult(
                TemporalReadOutcome.REJECTED_STRICT_MODE,
                ResolutionQuality.UNAVAILABLE,
                null,
                "Rejected under -Dgoldleaf.locality.strict=true on tick thread"
            );
        }
        final PaperCompatStatusSpi.Provider status = this.statusProviderSupplier.get();
        if (status == null || !status.isStatusPlaneActive()) {
            return new TemporalMetricsResult(
                TemporalReadOutcome.DISABLED,
                ResolutionQuality.UNAVAILABLE,
                null,
                "GlobalStatusPlane is inactive"
            );
        }
        final long targetWallMs;
        if (query.kind() == CoordinateKind.WALL_TIME_MILLIS) {
            targetWallMs = query.value();
        } else if (query.kind() == CoordinateKind.EPOCH_ID) {
            if (onTickThread) {
                return new TemporalMetricsResult(
                    TemporalReadOutcome.REJECTED_COLD_ON_TICK_THREAD,
                    ResolutionQuality.UNAVAILABLE,
                    null,
                    "Resolving EPOCH_ID wall-time from disk is prohibited on tick threads (S-005)"
                );
            }
            targetWallMs = resolveEpochWallTimeOffTick(query.value());
            if (targetWallMs <= 0L) {
                return new TemporalMetricsResult(
                    TemporalReadOutcome.NOT_FOUND,
                    ResolutionQuality.UNAVAILABLE,
                    null,
                    "Epoch not found: " + query.value()
                );
            }
        } else {
            return new TemporalMetricsResult(
                TemporalReadOutcome.NOT_FOUND,
                ResolutionQuality.UNAVAILABLE,
                null,
                "Server metrics ring is indexed by WALL_TIME_MILLIS or EPOCH_ID"
            );
        }
        final TimestampedServerMetrics found = status.getServerMetricsAtWallTime(targetWallMs);
        if (found == null) {
            return new TemporalMetricsResult(
                TemporalReadOutcome.NOT_FOUND,
                ResolutionQuality.UNAVAILABLE,
                null,
                "No server metrics sample retained at or before wallTimeMillis=" + targetWallMs
            );
        }
        final ServerMetricsSnapshot s = found.snapshot();
        return new TemporalMetricsResult(
            TemporalReadOutcome.HIT,
            ResolutionQuality.RAM_RING_ONLY,
            new TemporalMetricsSnapshot(
                s.tps1m(),
                s.tps5m(),
                s.tps15m(),
                s.averageTickTimeMs(),
                s.activeRegionCount(),
                s.publishedEpochNanos(),
                found.publishedWallTimeMillis()
            ),
            null
        );
    }

    private @Nullable EpochSnapshot resolveSnapshotForQuery(final TemporalQuery query) throws IOException {
        return switch (query.kind()) {
            case EPOCH_ID -> this.pitrService.loadEpochIfPresent(query.value());
            case WALL_TIME_MILLIS -> this.pitrService.resolveSnapshotAtOrBefore(query.value());
            case SERVER_TICK -> {
                final EpochSnapshot byTick = this.pitrService.resolveSnapshotAtOrBeforeTick(query.value());
                if (byTick != null) {
                    yield byTick;
                }
                final List<EpochSnapshot> snaps = this.pitrService.listSnapshots();
                yield snaps.isEmpty() ? null : snaps.get(snaps.size() - 1);
            }
        };
    }

    private long resolveEpochWallTimeOffTick(final long epochId) {
        if (!this.pitrService.isActive()) {
            return -1L;
        }
        return this.pitrService.resolveEpochWallTime(epochId);
    }

    private TemporalBlockResult resolveBlockStateFromColdArchiveOffTick(
        final String worldId,
        final int x,
        final int y,
        final int z,
        final TemporalQuery query,
        final int minSectionY
    ) {
        try {
            final EpochSnapshot snap = this.pitrService.isActive() ? resolveSnapshotForQuery(query) : null;
            if (query.kind() == CoordinateKind.SERVER_TICK && this.auditService.isActive()) {
                final long minAuditTick =
                    (snap != null && snap.anchorTick() >= 0L && snap.anchorTick() <= query.value())
                        ? snap.anchorTick()
                        : 0L;
                final boolean useMerkleSkip = snap != null && minAuditTick > 0L;
                final List<AuditEvent> events = this.auditService.inspectBlockOffTick(
                    worldId, x, y, z, minAuditTick, query.value(), useMerkleSkip
                ).events();
                AuditEvent latest = null;
                for (final AuditEvent e : events) {
                    if (e.tick() > query.value()) {
                        continue;
                    }
                    if (e.action() != LcauArchiveFormat.ACTION_BLOCK_BREAK
                        && e.action() != LcauArchiveFormat.ACTION_BLOCK_PLACE
                        && e.action() != LcauArchiveFormat.ACTION_BLOCK_CHANGE) {
                        continue;
                    }
                    if (latest == null || e.tick() >= latest.tick()) {
                        latest = e;
                    }
                }
                if (latest != null) {
                    return new TemporalBlockResult(
                        TemporalReadOutcome.HIT,
                        ResolutionQuality.EXACT_TICK,
                        decodeBlockStateSpec(latest.newState()),
                        snap != null ? snap.epochId() : -1L,
                        latest.tick(),
                        snap != null ? snap.wallTimeMillis() : 0L,
                        null
                    );
                }
            }
            if (!this.pitrService.isActive()) {
                return new TemporalBlockResult(
                    TemporalReadOutcome.NOT_FOUND,
                    ResolutionQuality.UNAVAILABLE,
                    null,
                    -1L,
                    -1L,
                    0L,
                    "No matching audit event and snapshot archive is inactive"
                );
            }
            if (snap == null) {
                return new TemporalBlockResult(
                    TemporalReadOutcome.NOT_FOUND,
                    ResolutionQuality.UNAVAILABLE,
                    null,
                    -1L,
                    -1L,
                    0L,
                    "No snapshot epoch matched " + query.kind() + "=" + query.value()
                );
            }
            final int chunkX = Math.floorDiv(x, 16);
            final int chunkZ = Math.floorDiv(z, 16);
            final int[][] sections = this.pitrService.checkoutChunkVoxels(worldId, chunkX, chunkZ, snap);
            if (sections == null) {
                return new TemporalBlockResult(
                    TemporalReadOutcome.NOT_FOUND,
                    ResolutionQuality.UNAVAILABLE,
                    null,
                    snap.epochId(),
                    snap.anchorTick(),
                    snap.wallTimeMillis(),
                    "Chunk (" + chunkX + "," + chunkZ + ") absent in epoch " + snap.epochId()
                );
            }
            final int sectionIdx = Math.floorDiv(y, 16) - minSectionY;
            final int stateId;
            if (sectionIdx < 0 || sectionIdx >= sections.length || sections[sectionIdx] == null
                || sections[sectionIdx].length < 4096) {
                stateId = 0;
            } else {
                stateId = sections[sectionIdx][((y & 15) << 8) | ((z & 15) << 4) | (x & 15)];
            }
            final boolean exactFromBracketedSkipPoint =
                query.kind() == CoordinateKind.SERVER_TICK
                    && this.auditService.isActive()
                    && snap.anchorTick() >= 0L
                    && snap.anchorTick() <= query.value();
            return new TemporalBlockResult(
                TemporalReadOutcome.HIT,
                exactFromBracketedSkipPoint ? ResolutionQuality.EXACT_TICK : ResolutionQuality.EPOCH_APPROXIMATED,
                decodeBlockStateSpec(stateId),
                snap.epochId(),
                exactFromBracketedSkipPoint ? query.value() : snap.anchorTick(),
                snap.wallTimeMillis(),
                null
            );
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-History S-004] Cold historical block read failed for {} ({},{},{})", worldId, x, y, z, ex);
            return new TemporalBlockResult(
                TemporalReadOutcome.NOT_FOUND,
                ResolutionQuality.UNAVAILABLE,
                null,
                -1L,
                -1L,
                0L,
                "I/O failure: " + ex.getMessage()
            );
        }
    }

    /**
     * Reads a RAM-resident block-state ID without disk I/O. On a tick thread, only inspects a live
     * {@link LevelChunk} when the calling thread owns that region ({@code F-001}, {@code goldleaf-ADR-044}
     * §2 Hard Floor #1); off-region falls back to immutable {@code stagedVoxels}.
     */
    private @Nullable Integer readRamResidentBlockStateId(
        final String worldId,
        final int x,
        final int y,
        final int z,
        final int minSectionY,
        final boolean onTickThread
    ) {
        final int chunkX = Math.floorDiv(x, 16);
        final int chunkZ = Math.floorDiv(z, 16);
        final ServerLevel level = findServerLevel(worldId);
        if (level != null && (!onTickThread || TickThread.isTickThreadFor(level, chunkX, chunkZ))) {
            final ChunkAccess loaded = level.getChunkIfLoadedImmediately(chunkX, chunkZ);
            if (loaded != null) {
                final BlockState state = loaded.getBlockState(new BlockPos(x, y, z));
                return encodeBlockStateId(state);
            }
        }
        final int[][] staged = this.pitrService.peekStagedChunkVoxels(worldId, chunkX, chunkZ);
        if (staged != null) {
            final int sectionIdx = Math.floorDiv(y, 16) - minSectionY;
            if (sectionIdx < 0 || sectionIdx >= staged.length || staged[sectionIdx] == null
                || staged[sectionIdx].length < 4096) {
                return 0;
            }
            return staged[sectionIdx][((y & 15) << 8) | ((z & 15) << 4) | (x & 15)];
        }
        return null;
    }

    private boolean isStatusPlaneActiveForView() {
        final PaperCompatStatusSpi.Provider status = this.statusProviderSupplier.get();
        return status != null && status.isStatusPlaneActive();
    }

    static int resolveMinSectionY(final String worldId) {
        final ServerLevel level = findServerLevel(worldId);
        if (level != null) {
            return level.getMinSectionY();
        }
        if ("minecraft:the_nether".equals(worldId) || "minecraft:the_end".equals(worldId)) {
            return 0;
        }
        return -4;
    }

    static TemporalEntityStatus toTemporalEntityStatus(final TimestampedEntityStatus ts) {
        final EntityStatusSnapshot s = ts.snapshot();
        return new TemporalEntityStatus(
            s.entityId(),
            s.name(),
            s.worldName(),
            s.x(),
            s.y(),
            s.z(),
            s.yaw(),
            s.pitch(),
            s.health(),
            s.maxHealth(),
            s.foodLevel(),
            s.gameModeId(),
            s.expLevel(),
            s.alive(),
            s.player(),
            s.remoteReplica(),
            s.authoritativeShardId(),
            s.publishedTick(),
            ts.publishedWallTimeMillis()
        );
    }

    // ---- Shared Normalization, Live/Cold Chunk Voxel Provider & State Codec ----

    /** Normalizes Bukkit world names (e.g. {@code "world"}) to canonical dimension IDs ({@code "minecraft:overworld"}). */
    public static String normalizeWorldId(final @Nullable String rawWorld) {
        if (rawWorld == null || rawWorld.isBlank()) {
            return "minecraft:overworld";
        }
        final String trimmed = rawWorld.trim();
        if (trimmed.indexOf(':') >= 0) {
            return trimmed;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (server != null) {
            for (final ServerLevel level : server.getAllLevels()) {
                if (level != null && level.getWorld() != null && trimmed.equals(level.getWorld().getName())) {
                    return level.dimension().identifier().toString();
                }
            }
        }
        return switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "world" -> "minecraft:overworld";
            case "world_nether" -> "minecraft:the_nether";
            case "world_the_end" -> "minecraft:the_end";
            default -> trimmed;
        };
    }

    @SuppressWarnings("java:S2583") // MinecraftServer.getServer() is @NullMarked but null in unit tests/shutdown
    public static @Nullable ServerLevel findServerLevel(final String worldIdOrName) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return null;
        }
        for (final ServerLevel level : server.getAllLevels()) {
            if (level == null) {
                continue;
            }
            if (worldIdOrName.equals(level.dimension().identifier().toString())
                || (level.getWorld() != null && worldIdOrName.equals(level.getWorld().getName()))) {
                return level;
            }
        }
        return null;
    }

    static long resolveWorldTick(final String worldId) {
        final ServerLevel level = findServerLevel(worldId);
        return level != null ? level.getGameTime() : System.currentTimeMillis() / 50L;
    }

    /**
     * Reads current chunk block-state IDs for {@link GoldLeafPitrRestoreCoordinator} from either a
     * loaded {@link LevelChunk} or directly off-tick from cold {@code .lca} storage without
     * hydrating unloaded chunks ({@code S-005}).
     */
    public static int @Nullable [][] readLiveOrColdChunkVoxels(
        final String worldId,
        final int chunkX,
        final int chunkZ
    ) {
        final ServerLevel level = findServerLevel(worldId);
        if (level == null) {
            return null;
        }
        final ChunkAccess loaded = level.getChunkIfLoadedImmediately(chunkX, chunkZ);
        if (loaded != null) {
            final LevelChunkSection[] secs = loaded.getSections();
            final int[][] out = new int[secs.length][4096];
            for (int s = 0; s < secs.length; s++) {
                final LevelChunkSection sec = secs[s];
                if (sec == null || sec.hasOnlyAir()) {
                    continue;
                }
                final int[] dst = out[s];
                for (int y = 0; y < 16; y++) {
                    final int yBase = y << 8;
                    for (int z = 0; z < 16; z++) {
                        final int yzBase = yBase | (z << 4);
                        for (int x = 0; x < 16; x++) {
                            dst[yzBase | x] = Block.BLOCK_STATE_REGISTRY.getId(sec.getBlockState(x, y, z));
                        }
                    }
                }
            }
            return out;
        }
        // Cold .lca direct read off-tick (zero LevelChunk hydration, S-005)
        try {
            final LcaResidencyManager mgr = LcaResidencyManager.global();
            LcaRegionStorageProvider lcaProvider = mgr.getStorageProvider(level.dimension().identifier().toString());
            if (lcaProvider == null && level.getWorld() != null) {
                lcaProvider = mgr.getStorageProvider(level.getWorld().getName());
            }
            if (lcaProvider == null || lcaProvider.isClosed()) {
                return null;
            }
            final LcaRegionReader.DirectOffHeapChunkView view = lcaProvider.delegate().readDirectOffHeapChunkView(
                chunkX, chunkZ, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            if (view == null || view.sectionCount() <= 0) {
                return null;
            }
            final int[][] out = new int[view.sectionCount()][4096];
            for (int s = 0; s < view.sectionCount(); s++) {
                final int uniform = view.resolveUniformRuntimeStateId(s);
                if (uniform >= 0) {
                    if (uniform != 0) {
                        Arrays.fill(out[s], uniform);
                    }
                    continue;
                }
                final LcaBlockSection.OffHeapSectionSlice slice = view.trySliceOffHeapSection(s);
                if (slice != null) {
                    LcaSectionBacking.fromOffHeapSectionSlice(slice, id -> id != 0, id -> false, id -> false)
                        .materializeEphemeralStateIds(out[s], null);
                }
            }
            return out;
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed reading cold chunk voxels for {} ({},{})", worldId, chunkX, chunkZ, ex);
            return null;
        }
    }

    /**
     * Reads Layer 1 container/block-entity NBT for anti-dupe diffing from either a loaded
     * {@link LevelChunk} or cold {@code .lca} storage off-tick ({@code goldleaf-ADR-054}, {@code S-005}).
     */
    public static Map<String, byte[]> readLiveOrColdContainers(
        final String worldId,
        final int rx,
        final int rz,
        final int localChunkIdx
    ) {
        final ServerLevel level = findServerLevel(worldId);
        if (level == null) {
            return Map.of();
        }
        final int chunkX = (rx << 5) | (localChunkIdx & 31);
        final int chunkZ = (rz << 5) | ((localChunkIdx >>> 5) & 31);
        final ChunkAccess loaded = level.getChunkIfLoadedImmediately(chunkX, chunkZ);
        if (loaded instanceof LevelChunk lc) {
            final Map<BlockPos, BlockEntity> bes = lc.getBlockEntities();
            if (bes.isEmpty()) {
                return Map.of();
            }
            final Map<String, byte[]> out = new LinkedHashMap<>(bes.size());
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
            for (final Map.Entry<BlockPos, BlockEntity> entry : bes.entrySet()) {
                try {
                    final CompoundTag tag = entry.getValue().saveWithFullMetadata(level.registryAccess());
                    baos.reset();
                    try (DataOutputStream dos = new DataOutputStream(baos)) {
                        NbtIo.write(tag, dos);
                    }
                    final BlockPos bp = entry.getKey();
                    out.put(bp.getX() + "," + bp.getY() + "," + bp.getZ(), baos.toByteArray());
                } catch (final IOException | RuntimeException ex) {
                    LOGGER.warn("[GoldLeaf-PITR S-004] Failed serializing live block entity at {}", entry.getKey(), ex);
                }
            }
            return out;
        }
        try {
            final LcaResidencyManager mgr = LcaResidencyManager.global();
            LcaRegionStorageProvider lcaProvider = mgr.getStorageProvider(level.dimension().identifier().toString());
            if (lcaProvider == null && level.getWorld() != null) {
                lcaProvider = mgr.getStorageProvider(level.getWorld().getName());
            }
            if (lcaProvider == null || lcaProvider.isClosed()) {
                return Map.of();
            }
            final byte[] raw = lcaProvider.delegate().readChunkNbtBytes(chunkX, chunkZ);
            if (raw == null || raw.length == 0) {
                return Map.of();
            }
            return LcaRegionStorageProvider.extractBlockEntitiesForPitr(raw);
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed reading cold containers for {} ({},{})", worldId, chunkX, chunkZ, ex);
            return Map.of();
        }
    }

    /**
     * Restores Layer 1 container/block-entity NBT on the owning Folia region thread ({@code F-001})
     * when {@code containers:force-with-audit} or {@code containers:paired-playerdata} is executed.
     */
    @SuppressWarnings("java:S2583") // Bukkit.getServer() is @NullMarked but null in unit tests/shutdown
    public static void applyLiveContainersOnRegionThread(
        final String worldId,
        final int rx,
        final int rz,
        final int localChunkIdx,
        final Map<String, byte[]> targetContainers
    ) {
        if (targetContainers == null || targetContainers.isEmpty()) {
            return;
        }
        final ServerLevel level = findServerLevel(worldId);
        if (level == null || level.getWorld() == null) {
            return;
        }
        final int chunkX = (rx << 5) | (localChunkIdx & 31);
        final int chunkZ = (rz << 5) | ((localChunkIdx >>> 5) & 31);
        final Map<String, byte[]> snapshotCopy = new LinkedHashMap<>(targetContainers);
        final org.bukkit.Server bukkit = org.bukkit.Bukkit.getServer();
        if (bukkit == null) {
            return;
        }
        bukkit.getRegionScheduler().execute(
            dummyOwnerPlugin(),
            level.getWorld(),
            chunkX,
            chunkZ,
            () -> {
                final ChunkAccess loaded = level.getChunkIfLoadedImmediately(chunkX, chunkZ);
                if (!(loaded instanceof LevelChunk lc)) {
                    return;
                }
                for (final Map.Entry<String, byte[]> entry : snapshotCopy.entrySet()) {
                    try {
                        final CompoundTag tag = NbtIo.read(
                            new DataInputStream(new ByteArrayInputStream(entry.getValue())),
                            NbtAccounter.unlimitedHeap()
                        );
                        if (tag == null) {
                            continue;
                        }
                        final BlockPos pos = new BlockPos(
                            tag.getIntOr("x", 0),
                            tag.getIntOr("y", 0),
                            tag.getIntOr("z", 0)
                        );
                        final BlockEntity existing = lc.getBlockEntity(pos);
                        if (existing != null) {
                            existing.loadWithComponents(
                                TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag)
                            );
                            existing.setChanged();
                        }
                    } catch (final IOException | RuntimeException ex) {
                        LOGGER.warn("[GoldLeaf-PITR S-004] Failed restoring block entity {}", entry.getKey(), ex);
                    }
                }
            }
        );
    }

    /**
     * Replays selective per-item container deltas on owning Folia region threads ({@code F-001})
     * enforcing {@link ClaimVerifier} ({@code S-003}), non-blocking loaded-chunk access
     * ({@code S-005}), region-thread-scoped audit suppression, and exact applied inverse tracking.
     */
    public static CompletableFuture<GoldLeafAuditRollbackCoordinator.ContainerApplyResult>
        applyLiveContainerDeltasOnRegionThread(
            final String worldId,
            final @Nullable UUID actorUuid,
            final List<PlannedContainerDelta> deltas,
            final ClaimVerifier claimVerifier
        ) {
        if (deltas == null || deltas.isEmpty()) {
            return CompletableFuture.completedFuture(GoldLeafAuditRollbackCoordinator.ContainerApplyResult.EMPTY);
        }
        final ServerLevel level = findServerLevel(worldId);
        final org.bukkit.Server bukkit = org.bukkit.Bukkit.getServer();
        if (level == null || level.getWorld() == null || bukkit == null) {
            LOGGER.warn(
                "[GoldLeaf-Audit S-004] Cannot replay {} container delta(s): world '{}' or Bukkit server unavailable",
                deltas.size(), worldId
            );
            return CompletableFuture.completedFuture(new GoldLeafAuditRollbackCoordinator.ContainerApplyResult(
                0, 0, deltas.size(), List.of()
            ));
        }

        final Map<Long, List<PlannedContainerDelta>> byChunk = new LinkedHashMap<>();
        for (final PlannedContainerDelta delta : deltas) {
            if (delta.signedDelta() == 0) {
                continue;
            }
            final int cx = Math.floorDiv(delta.x(), 16);
            final int cz = Math.floorDiv(delta.z(), 16);
            final long chunkKey = (((long) cz) << 32) | (cx & 0xFFFFFFFFL);
            byChunk.computeIfAbsent(chunkKey, ignored -> new ArrayList<>()).add(delta);
        }
        if (byChunk.isEmpty()) {
            return CompletableFuture.completedFuture(GoldLeafAuditRollbackCoordinator.ContainerApplyResult.EMPTY);
        }

        final AtomicInteger applied = new AtomicInteger();
        final AtomicInteger skippedClaims = new AtomicInteger();
        final AtomicInteger skippedUnavailable = new AtomicInteger();
        final List<PlannedContainerDelta> inverses = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<Void>> futures = new ArrayList<>(byChunk.size());
        final org.bukkit.World bukkitWorld = level.getWorld();

        for (final Map.Entry<Long, List<PlannedContainerDelta>> entry : byChunk.entrySet()) {
            final int chunkX = (int) entry.getKey().longValue();
            final int chunkZ = (int) (entry.getKey().longValue() >>> 32);
            final List<PlannedContainerDelta> chunkDeltas = List.copyOf(entry.getValue());
            final CompletableFuture<Void> chunkFuture = new CompletableFuture<>();
            futures.add(chunkFuture);
            bukkit.getRegionScheduler().execute(
                dummyOwnerPlugin(),
                bukkitWorld,
                chunkX,
                chunkZ,
                () -> {
                    final boolean prevSuppress =
                        Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get());
                    GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(Boolean.TRUE);
                    try {
                        final ChunkAccess loaded = level.getChunkIfLoadedImmediately(chunkX, chunkZ);
                        if (!(loaded instanceof LevelChunk lc)) {
                            skippedUnavailable.addAndGet(chunkDeltas.size());
                            LOGGER.warn(
                                "[GoldLeaf-Audit S-004/S-005] Skipped {} container delta(s) in unloaded chunk ({},{})",
                                chunkDeltas.size(), chunkX, chunkZ
                            );
                            return;
                        }
                        for (final PlannedContainerDelta delta : chunkDeltas) {
                            if (claimVerifier != null
                                && !claimVerifier.canModifyBlock(actorUuid, worldId, delta.x(), delta.y(), delta.z())) {
                                skippedClaims.incrementAndGet();
                                continue;
                            }
                            final BlockEntity be = lc.getBlockEntity(new BlockPos(delta.x(), delta.y(), delta.z()));
                            if (!(be instanceof Container container)) {
                                skippedUnavailable.incrementAndGet();
                                continue;
                            }
                            final Item item = BuiltInRegistries.ITEM.byId(delta.itemStateId());
                            if (item == null || item == Items.AIR) {
                                skippedUnavailable.incrementAndGet();
                                continue;
                            }
                            final int requested = Math.abs(delta.signedDelta());
                            final int appliedCount = delta.signedDelta() > 0
                                ? addItemsToContainer(container, item, requested)
                                : removeItemsFromContainer(container, item, requested);
                            if (appliedCount > 0) {
                                container.setChanged();
                                applied.incrementAndGet();
                                inverses.add(new PlannedContainerDelta(
                                    delta.x(), delta.y(), delta.z(), delta.itemStateId(),
                                    delta.signedDelta() > 0 ? -appliedCount : appliedCount
                                ));
                            } else {
                                skippedUnavailable.incrementAndGet();
                            }
                            if (appliedCount < requested) {
                                LOGGER.warn(
                                    "[GoldLeaf-Audit S-004] Partial container delta at ({},{},{}) item={} applied={}/{}",
                                    delta.x(), delta.y(), delta.z(),
                                    BuiltInRegistries.ITEM.getKey(item), appliedCount, requested
                                );
                            }
                        }
                    } catch (final RuntimeException ex) {
                        LOGGER.warn(
                            "[GoldLeaf-Audit S-004] Failed replaying container deltas in chunk ({},{})",
                            chunkX, chunkZ, ex
                        );
                    } finally {
                        GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(prevSuppress);
                        chunkFuture.complete(null);
                    }
                }
            );
        }

        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).thenApply(ignored ->
            new GoldLeafAuditRollbackCoordinator.ContainerApplyResult(
                applied.get(),
                skippedClaims.get(),
                skippedUnavailable.get(),
                List.copyOf(inverses)
            )
        );
    }

    private static int addItemsToContainer(final Container container, final Item item, final int amount) {
        int remaining = amount;
        final int size = container.getContainerSize();
        final int containerMax = container.getMaxStackSize();
        for (int slot = 0; slot < size && remaining > 0; slot++) {
            final ItemStack existing = container.getItem(slot);
            if (!existing.isEmpty() && existing.is(item)) {
                final int max = Math.min(containerMax, existing.getMaxStackSize());
                final int space = max - existing.getCount();
                if (space > 0) {
                    final int add = Math.min(space, remaining);
                    existing.grow(add);
                    container.setItem(slot, existing);
                    remaining -= add;
                }
            }
        }
        for (int slot = 0; slot < size && remaining > 0; slot++) {
            if (container.getItem(slot).isEmpty()) {
                final ItemStack probe = new ItemStack(item, 1);
                if (!container.canPlaceItem(slot, probe)) {
                    continue;
                }
                final int max = Math.min(containerMax, probe.getMaxStackSize());
                final int add = Math.min(max, remaining);
                container.setItem(slot, new ItemStack(item, add));
                remaining -= add;
            }
        }
        return amount - remaining;
    }

    private static int removeItemsFromContainer(final Container container, final Item item, final int amount) {
        int remaining = amount;
        final int size = container.getContainerSize();
        for (int slot = 0; slot < size && remaining > 0; slot++) {
            final ItemStack existing = container.getItem(slot);
            if (!existing.isEmpty() && existing.is(item)) {
                final int take = Math.min(existing.getCount(), remaining);
                existing.shrink(take);
                container.setItem(slot, existing.isEmpty() ? ItemStack.EMPTY : existing);
                remaining -= take;
            }
        }
        return amount - remaining;
    }

    private static org.bukkit.plugin.Plugin dummyOwnerPlugin() {
        return (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.plugin.Plugin.class.getClassLoader(),
            new Class<?>[]{org.bukkit.plugin.Plugin.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> "GoldLeaf";
                case "isEnabled" -> Boolean.TRUE;
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "GoldLeafInternalPlugin";
                default -> null;
            }
        );
    }

    private GoldLeafPitrRestoreCoordinator.RegionLocality resolveRegionLocality(
        final String worldId,
        final int regionX,
        final int regionZ
    ) {
        final GoldLeafShardEngine engine = this.shardEngine;
        if (engine == null) {
            return new GoldLeafPitrRestoreCoordinator.RegionLocality(
                GoldLeafPitrRestoreCoordinator.RegionOwnership.LOCAL, null, 0L
            );
        }
        final GoldLeafShardLeaseTable leases = engine.leaseTable();
        final String remoteOwner = leases.resolveRemoteShardIdForWorld(worldId, regionX << 1, regionZ << 1);
        if (remoteOwner == null || remoteOwner.equals(engine.localNodeId())) {
            return new GoldLeafPitrRestoreCoordinator.RegionLocality(
                GoldLeafPitrRestoreCoordinator.RegionOwnership.LOCAL, engine.localNodeId(), 0L
            );
        }
        return new GoldLeafPitrRestoreCoordinator.RegionLocality(
            GoldLeafPitrRestoreCoordinator.RegionOwnership.REMOTE_LEASED, remoteOwner, 1L
        );
    }

    private CompletableFuture<GoldLeafPitrRestoreCoordinator.RemoteApplyOutcome> dispatchRemoteRegionApply(
        final String targetNodeId,
        final LshdHistoryRpcCodec.RegionApplyRequest request
    ) {
        final GoldLeafShardEngine engine = this.shardEngine;
        if (engine == null) {
            return CompletableFuture.completedFuture(new GoldLeafPitrRestoreCoordinator.RemoteApplyOutcome(
                LshdHistoryRpcCodec.STATUS_LEASE_FENCED, null, "Sharding engine unavailable for 0x28 apply"
            ));
        }
        final CompletableFuture<LshdHistoryRpcCodec.RegionApplyResponse> pending = new CompletableFuture<>();
        this.pendingRemoteApplies.put(request.txId(), pending);
        try {
            final byte[] payload = LshdHistoryRpcCodec.encodeRegionApplyRequest(request);
            final List<byte[]> frames = LshdHistoryRpcCodec.encodeFragmented(
                GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
                LshdHistoryRpcCodec.HA_OP_REGION_APPLY,
                request.txId(),
                engine.localNodeId(),
                targetNodeId,
                this.rpcFrameSeq.getAndAdd(Math.max(1L, (payload.length / LshdHistoryRpcCodec.WAN_CHUNK_PAYLOAD_BYTES) + 2L)),
                System.currentTimeMillis(),
                LshdHistoryRpcCodec.STATUS_OK,
                payload,
                LshdHistoryRpcCodec.WAN_CHUNK_PAYLOAD_BYTES,
                engine.clusterSecret()
            );
            for (final byte[] frame : frames) {
                if (!engine.sendHistoryRpcFrame(targetNodeId, frame)) {
                    this.pendingRemoteApplies.remove(request.txId(), pending);
                    return CompletableFuture.completedFuture(new GoldLeafPitrRestoreCoordinator.RemoteApplyOutcome(
                        LshdHistoryRpcCodec.STATUS_REGION_OFFLINE, null, "Peer shard unreachable: " + targetNodeId
                    ));
                }
            }
        } catch (final IOException ex) {
            this.pendingRemoteApplies.remove(request.txId(), pending);
            return CompletableFuture.completedFuture(new GoldLeafPitrRestoreCoordinator.RemoteApplyOutcome(
                LshdHistoryRpcCodec.STATUS_INTERNAL_ERROR, null, "0x28 encode/send failed: " + ex.getMessage()
            ));
        }
        return pending.orTimeout(10L, TimeUnit.SECONDS).handle((resp, err) -> {
            this.pendingRemoteApplies.remove(request.txId(), pending);
            if (err != null || resp == null) {
                return new GoldLeafPitrRestoreCoordinator.RemoteApplyOutcome(
                    LshdHistoryRpcCodec.STATUS_REGION_OFFLINE, null,
                    "0x28 apply timed out for peer " + targetNodeId
                );
            }
            return new GoldLeafPitrRestoreCoordinator.RemoteApplyOutcome(
                LshdHistoryRpcCodec.STATUS_OK, resp, resp.diagnosticMessage()
            );
        });
    }

    private CompletableFuture<GoldLeafPitrRestoreCoordinator.PlayerDataSyncOutcome> dispatchPlayerDataSync(
        final LshdHistoryRpcCodec.PlayerDataSyncRequest request
    ) {
        final int phase = request.phase();
        if (phase == LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO
            || phase == LshdHistoryRpcCodec.PD_PHASE_RELEASE_FENCE_ABORT) {
            final int state = phase == LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO
                ? LshdHistoryRpcCodec.PD_STATE_ONLINE_FENCED
                : LshdHistoryRpcCodec.PD_STATE_RELEASED;
            return CompletableFuture.completedFuture(new GoldLeafPitrRestoreCoordinator.PlayerDataSyncOutcome(
                LshdHistoryRpcCodec.STATUS_OK,
                new LshdHistoryRpcCodec.PlayerDataSyncResponse(
                    request.txId(), request.undoId(), request.targetPlayerUuid(), phase, state, 0, "ok"
                ),
                "ok"
            ));
        }
        if (phase == LshdHistoryRpcCodec.PD_PHASE_APPLY_PLAYERDATA && this.pitrService.isActive()) {
            try {
                final UUID playerId = request.targetPlayerUuid();
                final int localIdx = Math.floorMod(playerId.hashCode(), 1024);
                final Map<String, byte[]> layer = this.pitrService.checkoutLayerNbt(
                    LcpArchiveFormat.LAYER_PLAYERDATA,
                    "__global__", 0, 0, localIdx, request.targetSnapshotEpochId()
                );
                final byte[] dat = layer != null ? layer.get(playerId.toString()) : null;
                if (dat != null && dat.length > 0) {
                    final MinecraftServer server = MinecraftServer.getServer();
                    if (server != null) {
                        final Path pdDir = server.storageSource.getLevelPath(
                            net.minecraft.world.level.storage.LevelResource.PLAYER_DATA_DIR
                        );
                        Files.createDirectories(pdDir);
                        final Path tmp = pdDir.resolve(playerId + ".dat.pitr.tmp");
                        final Path dst = pdDir.resolve(playerId + ".dat");
                        Files.write(tmp, dat);
                        Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-PITR S-004] Failed restoring paired playerdata for {}", request.targetPlayerUuid(), ex);
                return CompletableFuture.completedFuture(new GoldLeafPitrRestoreCoordinator.PlayerDataSyncOutcome(
                    LshdHistoryRpcCodec.STATUS_INTERNAL_ERROR, null, ex.getMessage()
                ));
            }
        }
        return CompletableFuture.completedFuture(new GoldLeafPitrRestoreCoordinator.PlayerDataSyncOutcome(
            LshdHistoryRpcCodec.STATUS_OK,
            new LshdHistoryRpcCodec.PlayerDataSyncResponse(
                request.txId(), request.undoId(), request.targetPlayerUuid(),
                phase, LshdHistoryRpcCodec.PD_STATE_ONLINE_APPLIED, 0, "applied"
            ),
            "applied"
        ));
    }

    private void handleInboundHistoryQueryRpc(final String fromShardId, final byte[] frameBytes) {
        final GoldLeafShardEngine engine = this.shardEngine;
        if (engine == null) {
            return;
        }
        try {
            final LshdHistoryRpcCodec.RpcFragment frag = LshdHistoryRpcCodec.decodeFragment(
                frameBytes, GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC, engine.localNodeId(), engine.clusterSecret()
            );
            final LshdHistoryRpcCodec.FragmentReassembler.OfferOutcome offered = this.rpcReassembler.offer(
                frag, System.currentTimeMillis()
            );
            final LshdHistoryRpcCodec.ReassembledRpc rpc = offered.completed();
            if (rpc == null) {
                return;
            }
            if (rpc.op() == LshdHistoryRpcCodec.HQ_OP_CONFLICT_CHECK && this.auditService.isActive()) {
                final LshdHistoryRpcCodec.ConflictCheckRequest req =
                    LshdHistoryRpcCodec.decodeConflictCheckRequest(rpc.payload());
                final List<LshdHistoryRpcCodec.ConflictEntry> conflicts = new ArrayList<>();
                for (final LshdHistoryRpcCodec.ConflictCheckCoord c : req.coords()) {
                    final List<AuditEvent> later = this.auditService.inspectBlockOffTick(
                        req.worldId(), c.x(), c.y(), c.z(), c.lastTargetMs() + 1L, Long.MAX_VALUE, false
                    ).events();
                    if (!later.isEmpty()) {
                        final AuditEvent latest = later.get(later.size() - 1);
                        conflicts.add(new LshdHistoryRpcCodec.ConflictEntry(
                            c.x(), c.y(), c.z(),
                            new UUID(0L, latest.actorId()),
                            this.auditService.resolveActorName(latest.actorId()),
                            latest.tick(),
                            latest.action()
                        ));
                    }
                }
                final LshdHistoryRpcCodec.ConflictCheckResponse resp = new LshdHistoryRpcCodec.ConflictCheckResponse(
                    LshdHistoryRpcCodec.COVERAGE_COMPLETE, 0, 0, this.auditService.latestRecordedTick(), conflicts
                );
                final byte[] respPayload = LshdHistoryRpcCodec.encodeConflictCheckResponse(resp);
                for (final byte[] outFrame : LshdHistoryRpcCodec.encodeFragmented(
                    GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC,
                    LshdHistoryRpcCodec.HQ_OP_CONFLICT_CHECK_RESP,
                    rpc.requestId(),
                    engine.localNodeId(),
                    fromShardId,
                    this.rpcFrameSeq.getAndAdd(Math.max(1L, (respPayload.length / LshdHistoryRpcCodec.WAN_CHUNK_PAYLOAD_BYTES) + 2L)),
                    System.currentTimeMillis(),
                    LshdHistoryRpcCodec.STATUS_OK,
                    respPayload,
                    LshdHistoryRpcCodec.WAN_CHUNK_PAYLOAD_BYTES,
                    engine.clusterSecret()
                )) {
                    engine.sendHistoryRpcFrame(fromShardId, outFrame);
                }
            }
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-History S-004] Failed handling inbound 0x27 RPC from '{}'", fromShardId, ex);
        }
    }

    private void handleInboundHistoryApplyRpc(final String fromShardId, final byte[] frameBytes) {
        final GoldLeafShardEngine engine = this.shardEngine;
        if (engine == null) {
            return;
        }
        try {
            final LshdHistoryRpcCodec.RpcFragment frag = LshdHistoryRpcCodec.decodeFragment(
                frameBytes, GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC, engine.localNodeId(), engine.clusterSecret()
            );
            final LshdHistoryRpcCodec.FragmentReassembler.OfferOutcome offered = this.rpcReassembler.offer(
                frag, System.currentTimeMillis()
            );
            final LshdHistoryRpcCodec.ReassembledRpc rpc = offered.completed();
            if (rpc == null) {
                return;
            }
            if (rpc.op() == LshdHistoryRpcCodec.HA_OP_REGION_APPLY) {
                final LshdHistoryRpcCodec.RegionApplyRequest req =
                    LshdHistoryRpcCodec.decodeRegionApplyRequest(rpc.payload());
                final List<String> palette = req.statePalette();
                final List<BlockEditOp> ops = new ArrayList<>(req.voxelOps().size());
                for (final LshdHistoryRpcCodec.PackedVoxelOp pOp : req.voxelOps()) {
                    final int chunkX = (req.rx() << 5) | (pOp.localChunkIdx() & 31);
                    final int chunkZ = (req.rz() << 5) | ((pOp.localChunkIdx() >>> 5) & 31);
                    final int x = (chunkX << 4) | (pOp.localYzx() & 15);
                    final int z = (chunkZ << 4) | ((pOp.localYzx() >>> 4) & 15);
                    final int y = (pOp.sectionY() << 4) | ((pOp.localYzx() >>> 8) & 15);
                    final String spec = pOp.paletteIdx() < palette.size()
                        ? palette.get(pOp.paletteIdx())
                        : "minecraft:air";
                    ops.add(new BlockEditOp(x, y, z, spec));
                }
                final BulkEditBatch batch = new BulkEditBatch(req.worldId(), req.actorUuid(), ops, true, true);
                final BulkEditResult res;
                final boolean prevSuppress = Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get());
                GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(Boolean.TRUE);
                try {
                    res = this.bulkEditService.submitBulkEdit(batch, claimVerifierForActor(false)).join();
                } finally {
                    GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(prevSuppress);
                }
                final LshdHistoryRpcCodec.RegionApplyResponse resp = new LshdHistoryRpcCodec.RegionApplyResponse(
                    req.txId(), req.undoId(), req.worldId(), req.rx(), req.rz(), req.batchSeq(),
                    req.expectedLeaseEpoch(), res.appliedBlocks(), res.claimDeniedBlocks(),
                    0, 0, 0, 0, 0, "applied"
                );
                final byte[] respPayload = LshdHistoryRpcCodec.encodeRegionApplyResponse(resp);
                for (final byte[] outFrame : LshdHistoryRpcCodec.encodeFragmented(
                    GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
                    LshdHistoryRpcCodec.HA_OP_REGION_APPLY_RESP,
                    rpc.requestId(),
                    engine.localNodeId(),
                    fromShardId,
                    this.rpcFrameSeq.getAndAdd(Math.max(1L, (respPayload.length / LshdHistoryRpcCodec.WAN_CHUNK_PAYLOAD_BYTES) + 2L)),
                    System.currentTimeMillis(),
                    LshdHistoryRpcCodec.STATUS_OK,
                    respPayload,
                    LshdHistoryRpcCodec.WAN_CHUNK_PAYLOAD_BYTES,
                    engine.clusterSecret()
                )) {
                    engine.sendHistoryRpcFrame(fromShardId, outFrame);
                }
            } else if (rpc.op() == LshdHistoryRpcCodec.HA_OP_REGION_APPLY_RESP) {
                final LshdHistoryRpcCodec.RegionApplyResponse resp =
                    LshdHistoryRpcCodec.decodeRegionApplyResponse(rpc.payload());
                final var future = this.pendingRemoteApplies.remove(resp.txId());
                if (future != null) {
                    future.complete(resp);
                }
            } else if (rpc.op() == LshdHistoryRpcCodec.HA_OP_PLAYERDATA_SYNC_RESP) {
                final LshdHistoryRpcCodec.PlayerDataSyncResponse resp =
                    LshdHistoryRpcCodec.decodePlayerDataSyncResponse(rpc.payload());
                final var future = this.pendingPlayerSyncs.remove(resp.txId());
                if (future != null) {
                    future.complete(resp);
                }
            }
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-History S-004] Failed handling inbound 0x28 RPC from '{}'", fromShardId, ex);
        }
    }

    public static int encodeBlockStateId(final @Nullable BlockState state) {
        if (state == null || state.isAir()) {
            return 0;
        }
        final int id = Block.BLOCK_STATE_REGISTRY.getId(state);
        return Math.max(0, id);
    }

    public static String decodeBlockStateSpec(final int stateId) {
        if (stateId <= 0) {
            return "minecraft:air";
        }
        if (Block.BLOCK_STATE_REGISTRY.size() > 0) {
            final BlockState st = Block.BLOCK_STATE_REGISTRY.byId(stateId);
            if (st != null) {
                return formatBlockStateSpec(st);
            }
        }
        return "state#" + stateId;
    }

    private static String formatBlockStateSpec(final BlockState state) {
        final Identifier key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        final String base = key.toString();
        final java.util.Collection<Property<?>> props = state.getProperties();
        if (props.isEmpty()) {
            return base;
        }
        final StringBuilder sb = new StringBuilder(base.length() + props.size() * 16);
        sb.append(base).append('[');
        boolean first = true;
        for (final Property<?> prop : props) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(prop.getName()).append('=').append(formatPropertyValue(prop, state.getValue(prop)));
        }
        sb.append(']');
        return sb.toString();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String formatPropertyValue(final Property property, final Comparable value) {
        return property.getName(value);
    }

    public static final GoldLeafCoreProtectApiBridge.StateSpecCodec LIVE_STATE_CODEC =
        new GoldLeafCoreProtectApiBridge.StateSpecCodec() {
            @Override
            public int encodeBlockState(final @Nullable String stateSpec) {
                if (stateSpec == null || stateSpec.isBlank() || "minecraft:air".equalsIgnoreCase(stateSpec.trim())) {
                    return 0;
                }
                final String trimmed = stateSpec.trim();
                if (Block.BLOCK_STATE_REGISTRY.size() > 0) {
                    final Function<String, Integer> lookup = LcaDirectSectionSerializer.canonicalToRuntimeStateLookup();
                    final Integer found = lookup.apply(trimmed);
                    if (found != null && found >= 0) {
                        return found;
                    }
                    final Identifier id = Identifier.tryParse(trimmed);
                    if (id != null && BuiltInRegistries.BLOCK.containsKey(id)) {
                        final Block blk = BuiltInRegistries.BLOCK.getValue(id);
                        return Math.max(0, Block.BLOCK_STATE_REGISTRY.getId(blk.defaultBlockState()));
                    }
                }
                return parseNonNegativeIntOrHash(trimmed);
            }

            @Override
            public String decodeBlockState(final int stateId) {
                return decodeBlockStateSpec(stateId);
            }

            @Override
            public int encodeItem(final @Nullable String itemSpec) {
                if (itemSpec == null || itemSpec.isBlank()) {
                    return 0;
                }
                final String trimmed = itemSpec.trim();
                if (Block.BLOCK_STATE_REGISTRY.size() > 0 && BuiltInRegistries.ITEM.size() > 0) {
                    final Identifier id = Identifier.tryParse(trimmed);
                    if (id != null && BuiltInRegistries.ITEM.containsKey(id)) {
                        final Item item = BuiltInRegistries.ITEM.getValue(id);
                        return Math.max(0, BuiltInRegistries.ITEM.getId(item));
                    }
                }
                return parseNonNegativeIntOrHash(trimmed);
            }

            @Override
            public String decodeItem(final int itemId) {
                if (itemId <= 0) {
                    return "minecraft:air";
                }
                if (Block.BLOCK_STATE_REGISTRY.size() > 0 && BuiltInRegistries.ITEM.size() > 0) {
                    final Item item = BuiltInRegistries.ITEM.byId(itemId);
                    if (item != null) {
                        return BuiltInRegistries.ITEM.getKey(item).toString();
                    }
                }
                return "item#" + itemId;
            }
        };

    private static int parseNonNegativeIntOrHash(final String trimmed) {
        if (!trimmed.isEmpty() && trimmed.length() <= 9) {
            int acc = 0;
            boolean allDigits = true;
            for (int i = 0; i < trimmed.length(); i++) {
                final char c = trimmed.charAt(i);
                if (c < '0' || c > '9') {
                    allDigits = false;
                    break;
                }
                acc = acc * 10 + (c - '0');
            }
            if (allDigits) {
                return acc;
            }
        }
        return trimmed.hashCode() & 0x7FFF_FFFF;
    }

    private List<ActionRecord> toActionRecords(final List<AuditEvent> events) {
        final List<ActionRecord> out = new ArrayList<>(events.size());
        for (final AuditEvent e : events) {
            final int act = e.action();
            final String meta = (e.metaBytes() != null && e.metaBytes().length > 0)
                ? new String(e.metaBytes(), StandardCharsets.UTF_8)
                : "";
            final String oldSpec;
            final String newSpec;
            if (act == LcauArchiveFormat.ACTION_CONTAINER_ADD
                || act == LcauArchiveFormat.ACTION_CONTAINER_REMOVE) {
                oldSpec = LIVE_STATE_CODEC.decodeItem(e.oldState());
                newSpec = "";
            } else if (act == LcauArchiveFormat.ACTION_CHAT || act == LcauArchiveFormat.ACTION_COMMAND) {
                oldSpec = "";
                newSpec = "";
            } else if (act == LcauArchiveFormat.ACTION_SIGN_EDIT) {
                oldSpec = LIVE_STATE_CODEC.decodeBlockState(e.oldState());
                newSpec = "";
            } else if (act == LcauArchiveFormat.ACTION_ENTITY_KILL
                || act == LcauArchiveFormat.ACTION_HANGING_BREAK) {
                oldSpec = !meta.isEmpty() ? meta : Integer.toString(e.oldState());
                newSpec = "";
            } else if (act == LcauArchiveFormat.ACTION_HANGING_PLACE) {
                oldSpec = "";
                newSpec = !meta.isEmpty() ? meta : Integer.toString(e.newState());
            } else {
                oldSpec = LIVE_STATE_CODEC.decodeBlockState(e.oldState());
                newSpec = LIVE_STATE_CODEC.decodeBlockState(e.newState());
            }
            out.add(new ActionRecord(
                e.worldId(),
                e.tick(),
                e.x(),
                e.y(),
                e.z(),
                e.actorId(),
                this.auditService.resolveActorName(e.actorId()),
                ActionType.fromCode(act),
                oldSpec,
                newSpec,
                e.amount(),
                e.rootCauseId(),
                meta
            ));
        }
        return List.copyOf(out);
    }

    private static List<String> normalizeRedactedCommandPrefixes(final @Nullable List<String> configured) {
        if (configured == null) {
            return List.of(
                "/login", "/l", "/register", "/reg", "/changepassword", "/changepw",
                "/passwd", "/2fa", "/totp", "/auth", "/email", "/recovery"
            );
        }
        final List<String> normalized = new ArrayList<>(configured.size());
        for (final String entry : configured) {
            if (entry == null) {
                continue;
            }
            final String trimmed = entry.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                normalized.add(trimmed.startsWith("/") ? trimmed : "/" + trimmed);
            }
        }
        return List.copyOf(normalized);
    }

    /** Redacts command arguments for prefixes configured in {@code history.actions.redact-commands} ({@code AUDIT-04}). */
    @Nullable String redactCommandLine(final @Nullable String commandLine) {
        if (commandLine == null || commandLine.isEmpty()) {
            return commandLine;
        }
        final String trimmed = commandLine.trim();
        if (trimmed.isEmpty()) {
            return trimmed;
        }
        final String withSlash = trimmed.startsWith("/") ? trimmed : "/" + trimmed;
        final String lower = withSlash.toLowerCase(Locale.ROOT);
        for (final String prefix : this.redactedCommandPrefixes) {
            if (lower.equals(prefix)
                || (lower.startsWith(prefix) && lower.length() > prefix.length()
                    && Character.isWhitespace(lower.charAt(prefix.length())))) {
                final String head = trimmed.startsWith("/")
                    ? withSlash.substring(0, prefix.length())
                    : trimmed.substring(0, Math.min(trimmed.length(), prefix.length() - 1));
                return head + " <redacted>";
            }
        }
        return commandLine;
    }

    private static RestoreOutcome toRestoreOutcome(
        final GoldLeafAuditRollbackCoordinator.RollbackExecutionReport rep
    ) {
        return new RestoreOutcome(
            rep.statusCode(),
            rep.undoId(),
            rep.appliedLocalBlocks() + rep.appliedRemoteBlocks(),
            rep.skippedConflictBlocks(),
            rep.skippedClaimBlocks(),
            rep.quarantinedContainers(),
            rep.diagnosticMessage()
        );
    }

    private static RestoreOutcome toRestoreOutcome(
        final GoldLeafPitrRestoreCoordinator.RewindExecutionReport rep
    ) {
        return new RestoreOutcome(
            rep.statusCode(),
            rep.undoId(),
            rep.appliedLocalBlocks() + rep.appliedRemoteBlocks(),
            0,
            rep.skippedClaimBlocks(),
            rep.quarantinedContainers(),
            rep.diagnosticMessage()
        );
    }

    private final class CoreProtectCompatViewImpl implements CoreProtectCompatView {

        @Override
        public int apiVersion() {
            return GoldLeafWorldHistoryService.this.coreProtectBridge.apiVersion();
        }

        @Override
        public boolean isEnabled() {
            return GoldLeafWorldHistoryService.this.coreProtectBridge.isEnabled();
        }

        @Override
        public boolean testApi() {
            return GoldLeafWorldHistoryService.this.coreProtectBridge.testApi();
        }

        @Override
        public boolean logPlacement(
            final String actorName,
            final String worldName,
            final int x,
            final int y,
            final int z,
            final @Nullable String oldStateSpec,
            final String newStateSpec
        ) {
            final String worldId = normalizeWorldId(worldName);
            return GoldLeafWorldHistoryService.this.coreProtectBridge.logPlacementSpec(
                actorName, worldId, x, y, z, oldStateSpec, newStateSpec, resolveWorldTick(worldId)
            );
        }

        @Override
        public boolean logRemoval(
            final String actorName,
            final String worldName,
            final int x,
            final int y,
            final int z,
            final String oldStateSpec,
            final @Nullable String newStateSpec
        ) {
            final String worldId = normalizeWorldId(worldName);
            return GoldLeafWorldHistoryService.this.coreProtectBridge.logRemovalSpec(
                actorName, worldId, x, y, z, oldStateSpec, newStateSpec, resolveWorldTick(worldId)
            );
        }

        @Override
        public boolean logContainerTransaction(
            final String actorName,
            final String worldName,
            final int x,
            final int y,
            final int z,
            final String itemSpec,
            final int signedDelta
        ) {
            final String worldId = normalizeWorldId(worldName);
            return GoldLeafWorldHistoryService.this.coreProtectBridge.logContainerTransactionSpec(
                actorName, worldId, x, y, z, itemSpec, signedDelta, resolveWorldTick(worldId)
            );
        }

        @Override
        public CompletableFuture<List<String[]>> blockLookupAsync(
            final String worldName,
            final int x,
            final int y,
            final int z,
            final long minTick,
            final long maxTick
        ) {
            if (!isEnabled()) {
                return CompletableFuture.completedFuture(List.of());
            }
            final String worldId = normalizeWorldId(worldName);
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return GoldLeafWorldHistoryService.this.coreProtectBridge.blockLookup(
                        worldId, x, y, z, minTick, maxTick
                    );
                } catch (final IOException ex) {
                    throw new CompletionException(ex);
                }
            }, offTickExecutor());
        }

        @Override
        public CompletableFuture<List<String[]>> performLookupAsync(
            final String worldName,
            final int cx,
            final int cy,
            final int cz,
            final int radius,
            final @Nullable String actorName,
            final long minTick,
            final long maxTick
        ) {
            if (!isEnabled()) {
                return CompletableFuture.completedFuture(List.of());
            }
            final String worldId = normalizeWorldId(worldName);
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return GoldLeafWorldHistoryService.this.coreProtectBridge.performLookup(
                        worldId, cx, cy, cz, radius, actorName, minTick, maxTick
                    );
                } catch (final IOException ex) {
                    throw new CompletionException(ex);
                }
            }, offTickExecutor());
        }

        @Override
        public CompletableFuture<Boolean> hasPlacedAsync(
            final String actorName,
            final String worldName,
            final int x,
            final int y,
            final int z,
            final long minTick,
            final long maxTick
        ) {
            if (!isEnabled()) {
                return CompletableFuture.completedFuture(Boolean.FALSE);
            }
            final String worldId = normalizeWorldId(worldName);
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return GoldLeafWorldHistoryService.this.coreProtectBridge.hasPlaced(
                        actorName, worldId, x, y, z, minTick, maxTick
                    );
                } catch (final IOException ex) {
                    throw new CompletionException(ex);
                }
            }, offTickExecutor());
        }

        @Override
        public CompletableFuture<Boolean> hasRemovedAsync(
            final String actorName,
            final String worldName,
            final int x,
            final int y,
            final int z,
            final long minTick,
            final long maxTick
        ) {
            if (!isEnabled()) {
                return CompletableFuture.completedFuture(Boolean.FALSE);
            }
            final String worldId = normalizeWorldId(worldName);
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return GoldLeafWorldHistoryService.this.coreProtectBridge.hasRemoved(
                        actorName, worldId, x, y, z, minTick, maxTick
                    );
                } catch (final IOException ex) {
                    throw new CompletionException(ex);
                }
            }, offTickExecutor());
        }
    }
}
