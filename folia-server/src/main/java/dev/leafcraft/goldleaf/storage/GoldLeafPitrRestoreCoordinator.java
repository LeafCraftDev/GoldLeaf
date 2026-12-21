package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditBatch;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditResult;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Off-tick surgical rewind and undo coordinator for {@code goldleaf-ADR-054} ({@code PITR-07}).
 *
 * <p>Resolves target {@code LCP-ICD-1.0} epochs off-tick ({@code S-005}), computes exact voxel and
 * container diffs inside the requested bounding box, enforces {@code live-rewind-max-blocks},
 * commits an automatic pre-operation undo checkpoint ({@code undoId}), enforces container and
 * playerdata anti-dupe policies (including 2-phase cross-shard {@code HA_OP_PLAYERDATA_SYNC}
 * fencing), dispatches local edits through {@link GoldLeafBulkBlockEditService}
 * ({@link RegionShardFence}, {@link ClaimVerifier} {@code S-003}, {@code F-001..F-003}), and routes
 * remote-leased partitions via {@code 0x28} {@code HA_OP_REGION_APPLY} fenced by
 * {@code expectedLeaseEpoch}.</p>
 *
 * @governedBy goldleaf-ADR-054, goldleaf-ADR-044
 * @trace REQ-GL-STOR-010, S-002, S-003, S-004, S-005, F-001, F-002, F-003
 */
public final class GoldLeafPitrRestoreCoordinator {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafPitrRestoreCoordinator.class);
    private static final String UNDO_SCOPES_FILE_NAME = "undo-scopes.tsv";
    private static final int DEFAULT_MIN_SECTION_Y = -4;
    private static final int MAX_RETAINED_UNDO_SCOPES = 128;

    private record UndoScope(String worldId, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
    }

    private final ConcurrentHashMap<UUID, UndoScope> undoScopes = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<UUID> undoScopeOrder = new ConcurrentLinkedQueue<>();

    /** Supplies current live chunk voxel sections for diff planning and pre-op undo capture. */
    @FunctionalInterface
    public interface LiveChunkVoxelProvider {
        int @Nullable [][] readLiveChunkVoxels(String worldId, int chunkX, int chunkZ);
    }

    /** Maps canonical integer state IDs stored in {@code .lcp} to Minecraft block state specs. */
    @FunctionalInterface
    public interface StateSpecResolver {
        String resolveBlockStateSpec(int stateId);
    }

    /** Supplies live container NBT entries for container anti-dupe diffing ({@code layer 1}). */
    @FunctionalInterface
    public interface LiveContainerProvider {
        Map<String, byte[]> readLiveContainers(String worldId, int rx, int rz, int localChunkIdx);
    }

    /** Restores Layer 1 container/block-entity NBT when policy permits ({@code force-with-audit} / {@code paired-playerdata}). */
    @FunctionalInterface
    public interface LiveContainerApplier {
        void applyContainers(String worldId, int rx, int rz, int localChunkIdx, Map<String, byte[]> targetContainers);
    }

    /** Restores Layer 2 chunk entities inside a rewind bounding box on the owning Folia region thread ({@code F-001}). */
    @FunctionalInterface
    public interface LiveEntityChunkApplier {
        void applyChunkEntities(
            String worldId,
            int rx,
            int rz,
            int localChunkIdx,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            Map<String, byte[]> targetLayer2
        );
    }

    /** Classifies whether a region is locally owned, remotely leased, or unleased/hibernated. */
    @FunctionalInterface
    public interface RegionLocalityResolver {
        RegionLocality resolve(String worldId, int regionX, int regionZ);
    }

    public enum RegionOwnership {
        LOCAL,
        REMOTE_LEASED,
        OFFLINE_UNLEASED
    }

    public record RegionLocality(RegionOwnership ownership, @Nullable String ownerNodeId, long leaseEpoch) {
    }

    /** Dispatches {@code 0x28} {@code HA_OP_REGION_APPLY} to a remote owning primary shard. */
    @FunctionalInterface
    public interface RemoteRegionApplyDispatcher {
        CompletableFuture<RemoteApplyOutcome> dispatch(
            String targetNodeId,
            LshdHistoryRpcCodec.RegionApplyRequest request
        );
    }

    public record RemoteApplyOutcome(
        int statusCode,
        LshdHistoryRpcCodec.@Nullable RegionApplyResponse response,
        String message
    ) {
    }

    /** Dispatches 2-phase {@code 0x28} {@code HA_OP_PLAYERDATA_SYNC} to a player's hosting shard. */
    @FunctionalInterface
    public interface PlayerDataSyncDispatcher {
        CompletableFuture<PlayerDataSyncOutcome> dispatch(
            LshdHistoryRpcCodec.PlayerDataSyncRequest request
        );
    }

    public record PlayerDataSyncOutcome(
        int statusCode,
        LshdHistoryRpcCodec.@Nullable PlayerDataSyncResponse response,
        String message
    ) {
    }

    /** Itemized container diff entry surfaced under {@code containers:quarantine-diff}. */
    public record ContainerDiffSummary(String containerKey, boolean presentLive, boolean presentTarget) {
    }

    /** Immutable off-tick rewind plan produced by {@link #planRewind}. */
    public record RewindPlan(
        String worldId,
        long targetEpochId,
        long targetWallTimeMillis,
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        ContainerPolicy containerPolicy,
        List<UUID> pairedPlayerUuids,
        List<BlockEditOp> blockEdits,
        Map<Long, int[][]> preOpLiveChunks,
        List<ContainerDiffSummary> containerDiffs,
        int touchedChunks,
        int touchedRegions,
        List<Long> remoteRegionKeys,
        List<Long> offlineRegionKeys
    ) {
    }

    /** Structured outcome returned by {@link #executeRewind} and {@link #executeUndo}. */
    public record RewindExecutionReport(
        int statusCode,
        @Nullable UUID undoId,
        long undoCheckpointEpochId,
        int appliedLocalBlocks,
        int appliedRemoteBlocks,
        int skippedClaimBlocks,
        int remoteFencedBlocks,
        int quarantinedContainers,
        int appliedPlayerDataCount,
        List<ContainerDiffSummary> quarantineSummaries,
        String diagnosticMessage
    ) {
    }

    private final GoldLeafPitrService pitrService;
    private final GoldLeafBulkBlockEditService bulkEditService;
    private final LiveChunkVoxelProvider liveVoxelProvider;
    private final LiveContainerProvider liveContainerProvider;
    private final StateSpecResolver stateSpecResolver;
    private final RegionLocalityResolver localityResolver;
    private final @Nullable RemoteRegionApplyDispatcher remoteApplyDispatcher;
    private final @Nullable PlayerDataSyncDispatcher playerDataSyncDispatcher;
    private final int minSectionY;
    private volatile @Nullable LiveContainerApplier liveContainerApplier;
    private volatile @Nullable LiveEntityChunkApplier liveEntityChunkApplier;

    public GoldLeafPitrRestoreCoordinator(
        final GoldLeafPitrService pitrService,
        final GoldLeafBulkBlockEditService bulkEditService,
        final LiveChunkVoxelProvider liveVoxelProvider,
        final StateSpecResolver stateSpecResolver
    ) {
        this(
            pitrService,
            bulkEditService,
            liveVoxelProvider,
            (w, rx, rz, idx) -> Map.of(),
            stateSpecResolver,
            defaultLocalityResolver(),
            null,
            null,
            DEFAULT_MIN_SECTION_Y
        );
    }

    public GoldLeafPitrRestoreCoordinator(
        final GoldLeafPitrService pitrService,
        final GoldLeafBulkBlockEditService bulkEditService,
        final LiveChunkVoxelProvider liveVoxelProvider,
        final LiveContainerProvider liveContainerProvider,
        final StateSpecResolver stateSpecResolver,
        final RegionLocalityResolver localityResolver,
        final @Nullable RemoteRegionApplyDispatcher remoteApplyDispatcher,
        final @Nullable PlayerDataSyncDispatcher playerDataSyncDispatcher,
        final int minSectionY
    ) {
        this.pitrService = Objects.requireNonNull(pitrService, "pitrService");
        this.bulkEditService = Objects.requireNonNull(bulkEditService, "bulkEditService");
        this.liveVoxelProvider = Objects.requireNonNull(liveVoxelProvider, "liveVoxelProvider");
        this.liveContainerProvider = Objects.requireNonNull(liveContainerProvider, "liveContainerProvider");
        this.stateSpecResolver = Objects.requireNonNull(stateSpecResolver, "stateSpecResolver");
        this.localityResolver = Objects.requireNonNull(localityResolver, "localityResolver");
        this.remoteApplyDispatcher = remoteApplyDispatcher;
        this.playerDataSyncDispatcher = playerDataSyncDispatcher;
        this.minSectionY = minSectionY;
        loadUndoScopes();
    }

    public void setLiveContainerApplier(final @Nullable LiveContainerApplier applier) {
        this.liveContainerApplier = applier;
    }

    public void setLiveEntityChunkApplier(final @Nullable LiveEntityChunkApplier applier) {
        this.liveEntityChunkApplier = applier;
    }

    /**
     * Plans a surgical rewind off-tick by diffing target epoch {@code targetEpochId} against current
     * live chunks inside {@code [minX..maxX] x [minY..maxY] x [minZ..maxZ]}.
     */
    public RewindPlan planRewind(
        final String worldId,
        final long targetEpochId,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final ContainerPolicy containerPolicy,
        final List<UUID> pairedPlayerUuids,
        final int liveRewindMaxBlocks
    ) throws IOException {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(containerPolicy, "containerPolicy");
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            throw new IllegalArgumentException("Invalid bounding box: min > max");
        }
        final List<EpochSnapshot> snaps = this.pitrService.listSnapshots();
        EpochSnapshot targetSnap = null;
        for (final EpochSnapshot s : snaps) {
            if (s.epochId() == targetEpochId) {
                targetSnap = s;
                break;
            }
        }
        if (targetSnap == null) {
            throw new IOException("Snapshot epoch not found: " + targetEpochId);
        }

        final int minCx = Math.floorDiv(minX, 16);
        final int maxCx = Math.floorDiv(maxX, 16);
        final int minCz = Math.floorDiv(minZ, 16);
        final int maxCz = Math.floorDiv(maxZ, 16);

        final List<BlockEditOp> edits = new ArrayList<>();
        final Map<Long, int[][]> preOpLive = new LinkedHashMap<>();
        final List<ContainerDiffSummary> containerDiffs = new ArrayList<>();
        final Set<Long> touchedRegions = new LinkedHashSet<>();
        final Set<Long> remoteRegions = new LinkedHashSet<>();
        final Set<Long> offlineRegions = new LinkedHashSet<>();
        int touchedChunks = 0;

        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                final int[][] targetChunk = this.pitrService.checkoutChunkVoxelsResolved(
                    worldId, cx, cz, targetSnap, this.minSectionY
                );
                if (targetChunk == null) {
                    continue;
                }
                final int[][] liveChunk = this.liveVoxelProvider.readLiveChunkVoxels(worldId, cx, cz);
                final int rx = Math.floorDiv(cx, 32);
                final int rz = Math.floorDiv(cz, 32);
                final int localIdx = ((cz & 31) << 5) | (cx & 31);
                final long regKey = packCoords(rx, rz);

                final int bx0 = Math.max(minX, cx << 4);
                final int bx1 = Math.min(maxX, (cx << 4) + 15);
                final int bz0 = Math.max(minZ, cz << 4);
                final int bz1 = Math.min(maxZ, (cz << 4) + 15);

                boolean chunkChanged = false;
                for (int s = 0; s < targetChunk.length; s++) {
                    final int secY = this.minSectionY + s;
                    final int sy0 = Math.max(minY, secY << 4);
                    final int sy1 = Math.min(maxY, (secY << 4) + 15);
                    if (sy0 > sy1) {
                        continue;
                    }
                    final int[] targetSec = targetChunk[s];
                    final int[] liveSec = (liveChunk != null && s < liveChunk.length) ? liveChunk[s] : null;
                    for (int y = sy0; y <= sy1; y++) {
                        final int ly = y & 15;
                        for (int z = bz0; z <= bz1; z++) {
                            final int lz = z & 15;
                            for (int x = bx0; x <= bx1; x++) {
                                final int lx = x & 15;
                                final int yzx = (ly << 8) | (lz << 4) | lx;
                                final int targetState = targetSec[yzx];
                                final int liveState = liveSec != null ? liveSec[yzx] : 0;
                                if (targetState != liveState) {
                                    if (edits.size() >= liveRewindMaxBlocks) {
                                        throw new IllegalStateException(
                                            "Rewind diff exceeds live-rewind-max-blocks=" + liveRewindMaxBlocks
                                                + " (S-004)"
                                        );
                                    }
                                    edits.add(new BlockEditOp(
                                        x, y, z, this.stateSpecResolver.resolveBlockStateSpec(targetState)
                                    ));
                                    chunkChanged = true;
                                }
                            }
                        }
                    }
                }

                // Layer 1 container diff inspection for anti-dupe policy enforcement
                final Map<String, byte[]> targetBe = this.pitrService.checkoutLayerNbt(
                    LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK, worldId, rx, rz, localIdx, targetEpochId
                );
                final Map<String, byte[]> liveBe = this.liveContainerProvider.readLiveContainers(
                    worldId, rx, rz, localIdx
                );
                collectContainerDiffs(liveBe, targetBe, containerDiffs);

                if (chunkChanged) {
                    touchedChunks++;
                    touchedRegions.add(regKey);
                    if (liveChunk != null) {
                        preOpLive.put(packCoords(cx, cz), deepCopy(liveChunk));
                    }
                    final RegionLocality loc = this.localityResolver.resolve(worldId, rx, rz);
                    if (loc.ownership() == RegionOwnership.REMOTE_LEASED) {
                        remoteRegions.add(regKey);
                    } else if (loc.ownership() == RegionOwnership.OFFLINE_UNLEASED) {
                        offlineRegions.add(regKey);
                    }
                }
            }
        }

        return new RewindPlan(
            worldId,
            targetEpochId,
            targetSnap.wallTimeMillis(),
            minX, minY, minZ, maxX, maxY, maxZ,
            containerPolicy,
            pairedPlayerUuids == null ? List.of() : List.copyOf(pairedPlayerUuids),
            List.copyOf(edits),
            preOpLive,
            List.copyOf(containerDiffs),
            touchedChunks,
            touchedRegions.size(),
            List.copyOf(remoteRegions),
            List.copyOf(offlineRegions)
        );
    }

    /**
     * Executes a planned surgical rewind with automatic pre-operation undo checkpointing,
     * {@link ClaimVerifier} enforcement ({@code S-003}), container anti-dupe guards, and
     * {@code offline-region-policy} / {@code expectedLeaseEpoch} fail-closed fencing.
     */
    public CompletableFuture<RewindExecutionReport> executeRewind(
        final RewindPlan plan,
        final @Nullable UUID actorUuid,
        final String actorName,
        final ClaimVerifier claimVerifier,
        final String offlineRegionPolicy,
        final boolean hasOverridePermission
    ) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(claimVerifier, "claimVerifier");

        if (plan.containerPolicy() == ContainerPolicy.FORCE_WITH_AUDIT && !hasOverridePermission) {
            return CompletableFuture.completedFuture(new RewindExecutionReport(
                LshdHistoryRpcCodec.STATUS_POLICY_DISABLED,
                null, 0L, 0, 0, 0, 0, 0, 0, List.of(),
                "containers:force-with-audit requires goldleaf.history.override"
            ));
        }
        if (!plan.offlineRegionKeys().isEmpty() && "reject".equalsIgnoreCase(offlineRegionPolicy)) {
            return CompletableFuture.completedFuture(new RewindExecutionReport(
                LshdHistoryRpcCodec.STATUS_REGION_OFFLINE,
                null, 0L, 0, 0, 0, 0, 0, 0, List.of(),
                "Target includes " + plan.offlineRegionKeys().size()
                    + " unleased/hibernated region(s) and offline-region-policy=reject"
            ));
        }

        final UUID txId = UUID.randomUUID();
        final UUID undoId = UUID.randomUUID();
        final UUID effectiveActor = actorUuid != null ? actorUuid : new UUID(0L, 0L);

        // 2-Phase cross-shard paired-playerdata fence BEFORE any container or block mutation (ADR-054 §5.4.6)
        final List<UUID> fencedPlayers = new ArrayList<>();
        if (plan.containerPolicy() == ContainerPolicy.PAIRED_PLAYERDATA && !plan.pairedPlayerUuids().isEmpty()) {
            if (this.playerDataSyncDispatcher == null) {
                return CompletableFuture.completedFuture(new RewindExecutionReport(
                    LshdHistoryRpcCodec.STATUS_POLICY_DISABLED,
                    null, 0L, 0, 0, 0, 0, 0, 0, List.of(),
                    "paired-playerdata dispatcher unavailable"
                ));
            }
            for (final UUID targetPlayer : plan.pairedPlayerUuids()) {
                final PlayerDataSyncOutcome fenceResp = this.playerDataSyncDispatcher.dispatch(
                    new LshdHistoryRpcCodec.PlayerDataSyncRequest(
                        txId,
                        undoId,
                        effectiveActor,
                        actorName,
                        LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO,
                        targetPlayer,
                        (int) plan.targetEpochId(),
                        plan.targetWallTimeMillis(),
                        new byte[0]
                    )
                ).join();
                if (fenceResp.statusCode() != LshdHistoryRpcCodec.STATUS_OK
                    || (fenceResp.response() != null
                        && fenceResp.response().playerState() == LshdHistoryRpcCodec.PD_STATE_MID_HANDOFF_ABORT)) {
                    // Abort rollback: release already-fenced players and abort with 0 container mutations!
                    for (final UUID alreadyFenced : fencedPlayers) {
                        this.playerDataSyncDispatcher.dispatch(new LshdHistoryRpcCodec.PlayerDataSyncRequest(
                            txId, undoId, effectiveActor, actorName,
                            LshdHistoryRpcCodec.PD_PHASE_RELEASE_FENCE_ABORT,
                            alreadyFenced, (int) plan.targetEpochId(), plan.targetWallTimeMillis(), new byte[0]
                        )).join();
                    }
                    return CompletableFuture.completedFuture(new RewindExecutionReport(
                        LshdHistoryRpcCodec.STATUS_PLAYER_IN_HANDOFF,
                        null, 0L, 0, 0, 0, 0, 0, 0, List.of(),
                        "Aborted paired-playerdata rewind: player " + targetPlayer + " in handoff (" + fenceResp.message() + ")"
                    ));
                }
                fencedPlayers.add(targetPlayer);
            }
        }

        // Commit automatic pre-operation undo checkpoint (PITR-07)
        long undoEpochId = 0L;
        try {
            if (!plan.preOpLiveChunks().isEmpty()) {
                undoEpochId = this.pitrService.commitUndoCheckpoint(
                    undoId, plan.worldId(), plan.preOpLiveChunks(), System.currentTimeMillis()
                ).epochId();
                rememberUndoScope(
                    undoId,
                    new UndoScope(
                        plan.worldId(),
                        plan.minX(), plan.minY(), plan.minZ(),
                        plan.maxX(), plan.maxY(), plan.maxZ()
                    )
                );
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed committing pre-op undo checkpoint", ex);
            releasePlayerFences(txId, undoId, effectiveActor, actorName, plan, fencedPlayers);
            return CompletableFuture.completedFuture(new RewindExecutionReport(
                LshdHistoryRpcCodec.STATUS_INTERNAL_ERROR,
                null, 0L, 0, 0, 0, 0, 0, 0, List.of(),
                "Failed to commit pre-op undo checkpoint: " + ex.getMessage()
            ));
        }

        // Partition edits into local vs remote-leased regions
        final List<BlockEditOp> localOps = new ArrayList<>();
        final Map<Long, List<BlockEditOp>> remoteOpsByRegion = new LinkedHashMap<>();
        for (final BlockEditOp op : plan.blockEdits()) {
            final int rx = Math.floorDiv(op.chunkX(), 32);
            final int rz = Math.floorDiv(op.chunkZ(), 32);
            final long regKey = packCoords(rx, rz);
            final RegionLocality loc = this.localityResolver.resolve(plan.worldId(), rx, rz);
            if (loc.ownership() == RegionOwnership.REMOTE_LEASED) {
                remoteOpsByRegion.computeIfAbsent(regKey, ignored -> new ArrayList<>()).add(op);
            } else {
                localOps.add(op);
            }
        }

        int appliedRemote = 0;
        int skippedRemoteClaims = 0;
        if (!remoteOpsByRegion.isEmpty()) {
            if (this.remoteApplyDispatcher == null) {
                releasePlayerFences(txId, undoId, effectiveActor, actorName, plan, fencedPlayers);
                return CompletableFuture.completedFuture(new RewindExecutionReport(
                    LshdHistoryRpcCodec.STATUS_LEASE_FENCED,
                    undoId, undoEpochId, 0, 0, 0, plan.blockEdits().size(), 0, 0, List.of(),
                    "Remote-leased regions require 0x28 dispatcher"
                ));
            }
            for (final Map.Entry<Long, List<BlockEditOp>> entry : remoteOpsByRegion.entrySet()) {
                final int rx = (int) entry.getKey().longValue();
                final int rz = (int) (entry.getKey().longValue() >>> 32);
                final RegionLocality loc = this.localityResolver.resolve(plan.worldId(), rx, rz);
                final LshdHistoryRpcCodec.RegionApplyRequest req = buildRegionApplyRequest(
                    txId, undoId, effectiveActor, actorName, LshdHistoryRpcCodec.SOURCE_REWIND,
                    plan.worldId(), rx, rz, loc.leaseEpoch(), plan.containerPolicy().ordinal(), 0,
                    entry.getValue()
                );
                final RemoteApplyOutcome outcome = this.remoteApplyDispatcher.dispatch(
                    loc.ownerNodeId() != null ? loc.ownerNodeId() : "", req
                ).join();
                if (outcome.statusCode() != LshdHistoryRpcCodec.STATUS_OK) {
                    releasePlayerFences(txId, undoId, effectiveActor, actorName, plan, fencedPlayers);
                    return CompletableFuture.completedFuture(new RewindExecutionReport(
                        outcome.statusCode(),
                        undoId, undoEpochId, 0, appliedRemote, skippedRemoteClaims, entry.getValue().size(),
                        0, 0, List.of(),
                        "Remote 0x28 region apply failed for (" + rx + "," + rz + "): " + outcome.message()
                    ));
                }
                if (outcome.response() != null) {
                    appliedRemote += outcome.response().appliedBlocks();
                    skippedRemoteClaims += outcome.response().skippedClaimBlocks();
                }
            }
        }

        // Handle container anti-dupe policies (global paired 4-layer rewinds conserve items without quarantine)
        int quarantinedContainers = 0;
        final List<ContainerDiffSummary> quarantineSummaries = new ArrayList<>();
        final boolean globalConsistentRewind = isGlobalConsistentScope(plan)
            && plan.containerPolicy() == ContainerPolicy.PAIRED_PLAYERDATA
            && !fencedPlayers.isEmpty();
        if (plan.containerPolicy() == ContainerPolicy.QUARANTINE_DIFF && !plan.containerDiffs().isEmpty()) {
            quarantinedContainers = plan.containerDiffs().size();
            quarantineSummaries.addAll(plan.containerDiffs());
        } else if (plan.containerPolicy() == ContainerPolicy.FORCE_WITH_AUDIT) {
            if (!plan.containerDiffs().isEmpty()) {
                LOGGER.warn(
                    "[GoldLeaf-PITR AUDIT S-004] containers:force-with-audit executed by {} ({}) across {} container(s) in {} undoId={}",
                    actorName, effectiveActor, plan.containerDiffs().size(), plan.worldId(), undoId
                );
                applyTargetContainersIfConfigured(plan);
            }
            applyTargetEntitiesIfConfigured(plan);
        } else if ((plan.containerPolicy() == ContainerPolicy.PAIRED_PLAYERDATA || globalConsistentRewind)
            && (!plan.containerDiffs().isEmpty() || this.liveEntityChunkApplier != null)) {
            if (!plan.containerDiffs().isEmpty()) {
                applyTargetContainersIfConfigured(plan);
            }
            applyTargetEntitiesIfConfigured(plan);
        }

        // Apply pass for paired-playerdata
        int appliedPlayers = 0;
        if (plan.containerPolicy() == ContainerPolicy.PAIRED_PLAYERDATA
            && this.playerDataSyncDispatcher != null
            && !fencedPlayers.isEmpty()) {
            for (final UUID targetPlayer : fencedPlayers) {
                this.playerDataSyncDispatcher.dispatch(new LshdHistoryRpcCodec.PlayerDataSyncRequest(
                    txId, undoId, effectiveActor, actorName,
                    LshdHistoryRpcCodec.PD_PHASE_APPLY_PLAYERDATA,
                    targetPlayer, (int) plan.targetEpochId(), plan.targetWallTimeMillis(), new byte[0]
                )).join();
                appliedPlayers++;
            }
        }

        final long finalUndoEpochId = undoEpochId;
        final int finalAppliedRemote = appliedRemote;
        final int finalSkippedRemoteClaims = skippedRemoteClaims;
        final int finalQuarantined = quarantinedContainers;
        final int finalAppliedPlayers = appliedPlayers;

        if (localOps.isEmpty()) {
            return CompletableFuture.completedFuture(new RewindExecutionReport(
                LshdHistoryRpcCodec.STATUS_OK,
                undoId, finalUndoEpochId, 0, finalAppliedRemote, finalSkippedRemoteClaims, 0,
                finalQuarantined, finalAppliedPlayers, List.copyOf(quarantineSummaries),
                "Rewind completed"
            ));
        }

        final BulkEditBatch batch = new BulkEditBatch(plan.worldId(), actorUuid, localOps, true, true);
        final CompletableFuture<BulkEditResult> bulkFuture;
        final boolean prevSuppress = Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get());
        GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(Boolean.TRUE);
        try {
            bulkFuture = this.bulkEditService.submitBulkEdit(batch, claimVerifier);
        } finally {
            GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(prevSuppress);
        }
        return bulkFuture.thenApply((final BulkEditResult res) ->
            new RewindExecutionReport(
                LshdHistoryRpcCodec.STATUS_OK,
                undoId,
                finalUndoEpochId,
                res.appliedBlocks(),
                finalAppliedRemote,
                res.claimDeniedBlocks() + finalSkippedRemoteClaims,
                res.remoteFencedBlocks(),
                finalQuarantined,
                finalAppliedPlayers,
                List.copyOf(quarantineSummaries),
                "Rewind completed"
            )
        );
    }

    /** Reverses a prior {@code rewind} or {@code rollback} using its auto-committed {@code undoId}. */
    public CompletableFuture<RewindExecutionReport> executeUndo(
        final UUID targetUndoId,
        final String worldId,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final @Nullable UUID actorUuid,
        final String actorName,
        final ClaimVerifier claimVerifier,
        final String offlineRegionPolicy,
        final int liveRewindMaxBlocks
    ) throws IOException {
        final Long undoEpochId = this.pitrService.resolveUndoEpochId(targetUndoId);
        if (undoEpochId == null) {
            return CompletableFuture.completedFuture(new RewindExecutionReport(
                LshdHistoryRpcCodec.STATUS_NOT_FOUND,
                null, 0L, 0, 0, 0, 0, 0, 0, List.of(),
                "Unknown undoId: " + targetUndoId
            ));
        }
        final RewindPlan plan = planRewind(
            worldId, undoEpochId, minX, minY, minZ, maxX, maxY, maxZ,
            ContainerPolicy.QUARANTINE_DIFF, List.of(), liveRewindMaxBlocks
        );
        return executeRewind(plan, actorUuid, actorName, claimVerifier, offlineRegionPolicy, false);
    }

    /** Reverses a prior {@code rewind} using the bounding box captured when {@code targetUndoId} was committed. */
    public CompletableFuture<RewindExecutionReport> executeUndo(
        final UUID targetUndoId,
        final @Nullable UUID actorUuid,
        final String actorName,
        final ClaimVerifier claimVerifier,
        final String offlineRegionPolicy,
        final int liveRewindMaxBlocks
    ) throws IOException {
        final UndoScope scope = this.undoScopes.get(targetUndoId);
        if (scope == null) {
            return CompletableFuture.completedFuture(new RewindExecutionReport(
                LshdHistoryRpcCodec.STATUS_NOT_FOUND,
                null, 0L, 0, 0, 0, 0, 0, 0, List.of(),
                "Unknown rewind undoId scope: " + targetUndoId
            ));
        }
        return executeUndo(
            targetUndoId,
            scope.worldId(),
            scope.minX(), scope.minY(), scope.minZ(),
            scope.maxX(), scope.maxY(), scope.maxZ(),
            actorUuid, actorName, claimVerifier, offlineRegionPolicy, liveRewindMaxBlocks
        );
    }

    public boolean hasUndoScope(final UUID undoId) {
        return this.undoScopes.containsKey(undoId);
    }

    private void rememberUndoScope(final UUID undoId, final UndoScope scope) {
        this.undoScopes.put(undoId, scope);
        this.undoScopeOrder.add(undoId);
        while (this.undoScopes.size() > MAX_RETAINED_UNDO_SCOPES) {
            final UUID oldest = this.undoScopeOrder.poll();
            if (oldest == null) {
                break;
            }
            this.undoScopes.remove(oldest);
        }
        persistUndoScopes();
    }

    static boolean isGlobalConsistentScope(final RewindPlan plan) {
        return plan.minX() <= -29_999_984 && plan.maxX() >= 29_999_984
            && plan.minZ() <= -29_999_984 && plan.maxZ() >= 29_999_984;
    }

    private void applyTargetEntitiesIfConfigured(final RewindPlan plan) {
        final LiveEntityChunkApplier applier = this.liveEntityChunkApplier;
        if (applier == null) {
            return;
        }
        final int minCx = Math.floorDiv(plan.minX(), 16);
        final int maxCx = Math.floorDiv(plan.maxX(), 16);
        final int minCz = Math.floorDiv(plan.minZ(), 16);
        final int maxCz = Math.floorDiv(plan.maxZ(), 16);
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                final int rx = Math.floorDiv(cx, 32);
                final int rz = Math.floorDiv(cz, 32);
                final int localIdx = ((cz & 31) << 5) | (cx & 31);
                try {
                    final Map<String, byte[]> targetEnt = this.pitrService.checkoutLayerNbt(
                        LcpArchiveFormat.LAYER_ENTITY_POI,
                        plan.worldId(), rx, rz, localIdx, plan.targetEpochId()
                    );
                    if (targetEnt != null && targetEnt.containsKey("entities")) {
                        applier.applyChunkEntities(
                            plan.worldId(), rx, rz, localIdx,
                            plan.minX(), plan.minY(), plan.minZ(),
                            plan.maxX(), plan.maxY(), plan.maxZ(),
                            targetEnt
                        );
                    }
                } catch (final IOException ex) {
                    LOGGER.warn(
                        "[GoldLeaf-PITR S-004] Failed restoring Layer 2 entities for {} ({},{})",
                        plan.worldId(), cx, cz, ex
                    );
                }
            }
        }
    }

    private void applyTargetContainersIfConfigured(final RewindPlan plan) {
        final LiveContainerApplier applier = this.liveContainerApplier;
        if (applier == null) {
            return;
        }
        final int minCx = Math.floorDiv(plan.minX(), 16);
        final int maxCx = Math.floorDiv(plan.maxX(), 16);
        final int minCz = Math.floorDiv(plan.minZ(), 16);
        final int maxCz = Math.floorDiv(plan.maxZ(), 16);
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                final int rx = Math.floorDiv(cx, 32);
                final int rz = Math.floorDiv(cz, 32);
                final int localIdx = ((cz & 31) << 5) | (cx & 31);
                try {
                    final Map<String, byte[]> targetBe = this.pitrService.checkoutLayerNbt(
                        LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK,
                        plan.worldId(), rx, rz, localIdx, plan.targetEpochId()
                    );
                    if (targetBe != null && !targetBe.isEmpty()) {
                        applier.applyContainers(plan.worldId(), rx, rz, localIdx, targetBe);
                    }
                } catch (final IOException ex) {
                    LOGGER.warn(
                        "[GoldLeaf-PITR S-004] Failed restoring Layer 1 containers for {} ({},{})",
                        plan.worldId(), cx, cz, ex
                    );
                }
            }
        }
    }

    private void loadUndoScopes() {
        final Path root = this.pitrService.archiveRoot();
        if (root == null) {
            return;
        }
        final Path file = root.resolve(UNDO_SCOPES_FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            for (final String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                final String[] cols = line.split("\t");
                if (cols.length < 8) {
                    continue;
                }
                try {
                    final UUID id = UUID.fromString(cols[0].trim());
                    final UndoScope scope = new UndoScope(
                        cols[1].trim(),
                        Integer.parseInt(cols[2].trim()),
                        Integer.parseInt(cols[3].trim()),
                        Integer.parseInt(cols[4].trim()),
                        Integer.parseInt(cols[5].trim()),
                        Integer.parseInt(cols[6].trim()),
                        Integer.parseInt(cols[7].trim())
                    );
                    this.undoScopes.put(id, scope);
                    this.undoScopeOrder.add(id);
                } catch (final IllegalArgumentException ex) {
                    LOGGER.warn("[GoldLeaf-PITR S-004] Ignoring malformed undo-scope line in {}", file, ex);
                }
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed loading persisted undo scopes from {}", file, ex);
        }
    }

    private void persistUndoScopes() {
        final Path root = this.pitrService.archiveRoot();
        if (root == null) {
            return;
        }
        try {
            Files.createDirectories(root);
            final StringBuilder sb = new StringBuilder(this.undoScopes.size() * 64);
            for (final Map.Entry<UUID, UndoScope> e : this.undoScopes.entrySet()) {
                final UndoScope s = e.getValue();
                sb.append(e.getKey()).append('\t')
                    .append(s.worldId().replace('\t', ' ')).append('\t')
                    .append(s.minX()).append('\t')
                    .append(s.minY()).append('\t')
                    .append(s.minZ()).append('\t')
                    .append(s.maxX()).append('\t')
                    .append(s.maxY()).append('\t')
                    .append(s.maxZ()).append('\n');
            }
            final Path tmp = root.resolve(UNDO_SCOPES_FILE_NAME + ".tmp");
            final Path dest = root.resolve(UNDO_SCOPES_FILE_NAME);
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final IOException fallback) {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed persisting undo scopes under {}", root, ex);
        }
    }

    private void releasePlayerFences(
        final UUID txId,
        final UUID undoId,
        final UUID actorUuid,
        final String actorName,
        final RewindPlan plan,
        final List<UUID> fencedPlayers
    ) {
        if (this.playerDataSyncDispatcher == null || fencedPlayers.isEmpty()) {
            return;
        }
        for (final UUID p : fencedPlayers) {
            this.playerDataSyncDispatcher.dispatch(new LshdHistoryRpcCodec.PlayerDataSyncRequest(
                txId, undoId, actorUuid, actorName,
                LshdHistoryRpcCodec.PD_PHASE_RELEASE_FENCE_ABORT,
                p, (int) plan.targetEpochId(), plan.targetWallTimeMillis(), new byte[0]
            )).join();
        }
    }

    private static LshdHistoryRpcCodec.RegionApplyRequest buildRegionApplyRequest(
        final UUID txId,
        final UUID undoId,
        final UUID actorUuid,
        final String actorName,
        final int sourceKind,
        final String worldId,
        final int rx,
        final int rz,
        final long expectedLeaseEpoch,
        final int containerPolicy,
        final int conflictPolicy,
        final List<BlockEditOp> ops
    ) {
        final Map<String, Integer> paletteIdxMap = new LinkedHashMap<>();
        final List<String> palette = new ArrayList<>();
        final List<LshdHistoryRpcCodec.PackedVoxelOp> packed = new ArrayList<>(ops.size());
        for (final BlockEditOp op : ops) {
            final int pIdx = paletteIdxMap.computeIfAbsent(op.blockStateSpec(), spec -> {
                palette.add(spec);
                return palette.size() - 1;
            });
            final int localChunkIdx = ((op.chunkZ() & 31) << 5) | (op.chunkX() & 31);
            final int localYzx = ((op.y() & 15) << 8) | ((op.z() & 15) << 4) | (op.x() & 15);
            final int sectionY = Math.floorDiv(op.y(), 16);
            packed.add(new LshdHistoryRpcCodec.PackedVoxelOp(localChunkIdx, localYzx, sectionY, pIdx));
        }
        return new LshdHistoryRpcCodec.RegionApplyRequest(
            txId, undoId, actorUuid, actorName, sourceKind, worldId, rx, rz,
            Math.max(1L, expectedLeaseEpoch),
            LshdHistoryRpcCodec.FLAG_COMMIT_PRE_OP_UNDO | LshdHistoryRpcCodec.FLAG_ENFORCE_CLAIMS_S003,
            containerPolicy, conflictPolicy, 0x03, 0, 1, 0, 0, palette, packed
        );
    }

    private static void collectContainerDiffs(
        final Map<String, byte[]> liveBe,
        final @Nullable Map<String, byte[]> targetBe,
        final List<ContainerDiffSummary> out
    ) {
        final Set<String> keys = new LinkedHashSet<>();
        if (liveBe != null) {
            keys.addAll(liveBe.keySet());
        }
        if (targetBe != null) {
            keys.addAll(targetBe.keySet());
        }
        for (final String key : keys) {
            if (io.github.dailystruggle.anvil.pitr.LcaPitrCli.BIOMES_METADATA_KEY.equals(key)) {
                continue;
            }
            final byte[] a = liveBe != null ? liveBe.get(key) : null;
            final byte[] b = targetBe != null ? targetBe.get(key) : null;
            if (!java.util.Arrays.equals(a, b)) {
                out.add(new ContainerDiffSummary(key, a != null, b != null));
            }
        }
    }

    private static RegionLocalityResolver defaultLocalityResolver() {
        return (worldId, rx, rz) -> {
            final RegionShardFence fence = RegionShardFence.get();
            if (fence != null && fence.isRemoteLeasedSection(null, rx << 1, rz << 1)) {
                return new RegionLocality(RegionOwnership.REMOTE_LEASED, "remote", 1L);
            }
            return new RegionLocality(RegionOwnership.LOCAL, "local", 1L);
        };
    }

    private static long packCoords(final int a, final int b) {
        return (((long) b) << 32) | (a & 0xFFFFFFFFL);
    }

    private static int[][] deepCopy(final int[][] src) {
        final int[][] copy = new int[src.length][];
        for (int i = 0; i < src.length; i++) {
            copy[i] = src[i] != null ? java.util.Arrays.copyOf(src[i], src[i].length) : null;
        }
        return copy;
    }
}
