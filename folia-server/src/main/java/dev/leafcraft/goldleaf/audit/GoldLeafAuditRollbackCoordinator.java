package dev.leafcraft.goldleaf.audit;

import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator.RegionLocality;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator.RegionLocalityResolver;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator.RegionOwnership;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator.RemoteApplyOutcome;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator.RemoteRegionApplyDispatcher;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator.StateSpecResolver;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedContainerDelta;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedEntityRevert;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedVoxelRevert;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine.RollbackPlan;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy;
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
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Off-tick conflict-aware selective player and causal-root ({@code cause:<rootCauseId>}) rollback
 * coordinator for {@code goldleaf-ADR-055} ({@code AUDIT-06}, {@code AUDIT-08}).
 *
 * <p>Enforces {@code preserve-newer} conflict checks (including fail-closed refusal with
 * {@link LshdHistoryRpcCodec#STATUS_CONFLICT_UNVERIFIED} whenever an {@code S_storage} peer holding
 * post-target epochs is offline with no reachable replica), routes local reverts through
 * {@link GoldLeafBulkBlockEditService} ({@code S-003} {@link ClaimVerifier}, {@code F-001..F-003}),
 * routes remote-leased partitions via {@code 0x28} {@code HA_OP_REGION_APPLY} fenced by
 * {@code expectedLeaseEpoch}, and honors {@code offline-region-policy}.</p>
 *
 * @governedBy goldleaf-ADR-055, goldleaf-ADR-054, goldleaf-ADR-044
 * @trace REQ-GL-STOR-011, S-002, S-003, S-004, S-005, F-001, F-002, F-003
 */
public final class GoldLeafAuditRollbackCoordinator {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafAuditRollbackCoordinator.class);
    private static final String UNDO_BATCHES_FILE_NAME = "undo-batches.tsv";
    private static final int MAX_RETAINED_ROLLBACK_UNDOS = 128;

    private record InverseRollbackBatch(
        String worldId,
        List<BlockEditOp> ops,
        List<PlannedContainerDelta> containerDeltas,
        List<PlannedVoxelRevert> blockEntityReverts,
        List<PlannedEntityRevert> entityReverts
    ) {
        private InverseRollbackBatch(final String worldId, final List<BlockEditOp> ops) {
            this(worldId, ops, List.of(), List.of(), List.of());
        }

        private InverseRollbackBatch(
            final String worldId,
            final List<BlockEditOp> ops,
            final List<PlannedContainerDelta> containerDeltas
        ) {
            this(worldId, ops, containerDeltas, List.of(), List.of());
        }
    }

    /** Result of restoring serialized {@code BlockEntity} NBT on owning Folia region threads. */
    public record BlockEntityApplyResult(
        int appliedBlockEntities,
        int skippedClaimBlockEntities,
        int quarantinedContainers,
        List<PlannedVoxelRevert> inverseBlockEntities
    ) {
        public static final BlockEntityApplyResult EMPTY = new BlockEntityApplyResult(0, 0, 0, List.of());
    }

    /** Optional region-safe live {@code BlockEntity} NBT applier invoked after block state reverts. */
    @FunctionalInterface
    public interface LiveBlockEntityApplier {
        CompletableFuture<BlockEntityApplyResult> applyBlockEntities(
            String worldId,
            @Nullable UUID actorUuid,
            List<PlannedVoxelRevert> blockEntities,
            ContainerPolicy containerPolicy,
            ClaimVerifier claimVerifier
        );
    }

    /** Result of respawning/removing entities on owning Folia region threads. */
    public record EntityRevertApplyResult(
        int appliedEntities,
        int skippedClaimEntities,
        int quarantinedContainerEntities,
        List<PlannedEntityRevert> inverseEntityReverts
    ) {
        public static final EntityRevertApplyResult EMPTY = new EntityRevertApplyResult(0, 0, 0, List.of());
    }

    /** Optional region-safe live entity respawn/removal applier for selective audit rollback/undo. */
    @FunctionalInterface
    public interface LiveEntityRevertApplier {
        CompletableFuture<EntityRevertApplyResult> applyEntityReverts(
            String worldId,
            @Nullable UUID actorUuid,
            List<PlannedEntityRevert> entityReverts,
            ContainerPolicy containerPolicy,
            ClaimVerifier claimVerifier
        );
    }

    /** Result of applying per-item container deltas on owning Folia region threads ({@code F-001}). */
    public record ContainerApplyResult(
        int appliedDeltas,
        int skippedClaimDeltas,
        int skippedUnavailableDeltas,
        List<PlannedContainerDelta> inverseDeltas
    ) {
        public static final ContainerApplyResult EMPTY = new ContainerApplyResult(0, 0, 0, List.of());
    }

    /**
     * Optional region-safe live container delta applier for selective audit rollback/undo
     * ({@code goldleaf-ADR-055} {@code AUDIT-06}, {@code S-003}, {@code F-001}).
     */
    @FunctionalInterface
    public interface LiveContainerDeltaApplier {
        CompletableFuture<ContainerApplyResult> applyContainerDeltas(
            String worldId,
            @Nullable UUID actorUuid,
            List<PlannedContainerDelta> deltas,
            ClaimVerifier claimVerifier
        );
    }

    private final Map<PreparedRollback, List<BlockEditOp>> inverseOpsByPlan =
        Collections.synchronizedMap(new WeakHashMap<>());
    private final ConcurrentHashMap<UUID, InverseRollbackBatch> undoBatches = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<UUID> undoBatchOrder = new ConcurrentLinkedQueue<>();

    /**
     * Optional multi-shard {@code 0x27} {@code HQ_OP_CONFLICT_CHECK} verifier across remote
     * {@code S_storage} peers ({@code goldleaf-ADR-055} §4.2, §4.3).
     */
    @FunctionalInterface
    public interface RemoteConflictCheckVerifier {
        LshdHistoryRpcCodec.ConflictCheckResponse checkPostTargetConflicts(
            LshdHistoryRpcCodec.ConflictCheckRequest request
        );
    }

    /** Planned selective rollback ready for preview confirmation or direct execution. */
    public record PreparedRollback(
        String worldId,
        @Nullable Integer targetActorId,
        @Nullable Long rootCauseId,
        ConflictPolicy conflictPolicy,
        ContainerPolicy containerPolicy,
        List<BlockEditOp> edits,
        int skippedNewerConflicts,
        int matchedContainerEvents,
        boolean coverageComplete,
        List<Long> remoteRegionKeys,
        List<Long> offlineRegionKeys,
        List<PlannedContainerDelta> containerDeltas,
        List<PlannedVoxelRevert> blockEntityReverts,
        List<PlannedEntityRevert> entityReverts
    ) {
        /** Backwards-compatible constructor without container or entity replay deltas. */
        public PreparedRollback(
            final String worldId,
            final @Nullable Integer targetActorId,
            final @Nullable Long rootCauseId,
            final ConflictPolicy conflictPolicy,
            final ContainerPolicy containerPolicy,
            final List<BlockEditOp> edits,
            final int skippedNewerConflicts,
            final int matchedContainerEvents,
            final boolean coverageComplete,
            final List<Long> remoteRegionKeys,
            final List<Long> offlineRegionKeys
        ) {
            this(
                worldId, targetActorId, rootCauseId, conflictPolicy, containerPolicy, edits,
                skippedNewerConflicts, matchedContainerEvents, coverageComplete,
                remoteRegionKeys, offlineRegionKeys, List.of(), List.of(), List.of()
            );
        }

        /** Backwards-compatible constructor without block-entity or entity replay lists. */
        public PreparedRollback(
            final String worldId,
            final @Nullable Integer targetActorId,
            final @Nullable Long rootCauseId,
            final ConflictPolicy conflictPolicy,
            final ContainerPolicy containerPolicy,
            final List<BlockEditOp> edits,
            final int skippedNewerConflicts,
            final int matchedContainerEvents,
            final boolean coverageComplete,
            final List<Long> remoteRegionKeys,
            final List<Long> offlineRegionKeys,
            final List<PlannedContainerDelta> containerDeltas
        ) {
            this(
                worldId, targetActorId, rootCauseId, conflictPolicy, containerPolicy, edits,
                skippedNewerConflicts, matchedContainerEvents, coverageComplete,
                remoteRegionKeys, offlineRegionKeys, containerDeltas, List.of(), List.of()
            );
        }
    }

    /** Structured outcome returned by {@link #executeRollback}. */
    public record RollbackExecutionReport(
        int statusCode,
        @Nullable UUID undoId,
        int appliedLocalBlocks,
        int appliedRemoteBlocks,
        int skippedClaimBlocks,
        int skippedConflictBlocks,
        int remoteFencedBlocks,
        int quarantinedContainers,
        String diagnosticMessage,
        int appliedContainerDeltas
    ) {
        /** Backwards-compatible constructor without live container delta replay counts. */
        public RollbackExecutionReport(
            final int statusCode,
            final @Nullable UUID undoId,
            final int appliedLocalBlocks,
            final int appliedRemoteBlocks,
            final int skippedClaimBlocks,
            final int skippedConflictBlocks,
            final int remoteFencedBlocks,
            final int quarantinedContainers,
            final String diagnosticMessage
        ) {
            this(
                statusCode, undoId, appliedLocalBlocks, appliedRemoteBlocks, skippedClaimBlocks,
                skippedConflictBlocks, remoteFencedBlocks, quarantinedContainers, diagnosticMessage, 0
            );
        }
    }

    private final GoldLeafAuditService auditService;
    private final GoldLeafBulkBlockEditService bulkEditService;
    private final StateSpecResolver stateSpecResolver;
    private final RegionLocalityResolver localityResolver;
    private final @Nullable RemoteRegionApplyDispatcher remoteApplyDispatcher;
    private final @Nullable RemoteConflictCheckVerifier remoteConflictVerifier;
    private volatile @Nullable LiveContainerDeltaApplier liveContainerDeltaApplier;
    private volatile @Nullable LiveBlockEntityApplier liveBlockEntityApplier;
    private volatile @Nullable LiveEntityRevertApplier liveEntityRevertApplier;

    public GoldLeafAuditRollbackCoordinator(
        final GoldLeafAuditService auditService,
        final GoldLeafBulkBlockEditService bulkEditService,
        final StateSpecResolver stateSpecResolver
    ) {
        this(auditService, bulkEditService, stateSpecResolver, defaultLocalityResolver(), null, null);
    }

    public GoldLeafAuditRollbackCoordinator(
        final GoldLeafAuditService auditService,
        final GoldLeafBulkBlockEditService bulkEditService,
        final StateSpecResolver stateSpecResolver,
        final RegionLocalityResolver localityResolver,
        final @Nullable RemoteRegionApplyDispatcher remoteApplyDispatcher,
        final @Nullable RemoteConflictCheckVerifier remoteConflictVerifier
    ) {
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.bulkEditService = Objects.requireNonNull(bulkEditService, "bulkEditService");
        this.stateSpecResolver = Objects.requireNonNull(stateSpecResolver, "stateSpecResolver");
        this.localityResolver = Objects.requireNonNull(localityResolver, "localityResolver");
        this.remoteApplyDispatcher = remoteApplyDispatcher;
        this.remoteConflictVerifier = remoteConflictVerifier;
        loadUndoBatches();
    }

    /** Registers the region-safe live container delta applier for selective rollback/undo. */
    public void setLiveContainerDeltaApplier(final @Nullable LiveContainerDeltaApplier applier) {
        this.liveContainerDeltaApplier = applier;
    }

    /** Registers the region-safe live block-entity NBT applier for broken block-entity rollback/undo. */
    public void setLiveBlockEntityApplier(final @Nullable LiveBlockEntityApplier applier) {
        this.liveBlockEntityApplier = applier;
    }

    /** Registers the region-safe live entity respawn/removal applier for entity/hanging rollback/undo. */
    public void setLiveEntityRevertApplier(final @Nullable LiveEntityRevertApplier applier) {
        this.liveEntityRevertApplier = applier;
    }

    /** Plans a conflict-aware selective player rollback inside a bounding box off-tick. */
    public PreparedRollback planPlayerRollback(
        final String worldId,
        final int targetActorId,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final long minTick,
        final long maxTick,
        final ConflictPolicy conflictPolicy,
        final ContainerPolicy containerPolicy,
        final int rollbackMaxBlocks
    ) throws IOException {
        final RollbackPlan raw = this.auditService.planPlayerRollbackOffTick(
            worldId, targetActorId, minX, minY, minZ, maxX, maxY, maxZ, minTick, maxTick, conflictPolicy
        );
        return finalizePlan(worldId, targetActorId, null, raw, minTick, conflictPolicy, containerPolicy, rollbackMaxBlocks);
    }

    /**
     * Plans a conflict-aware selective rollback with multi-actor inclusion/exclusion, action bitmask,
     * and block/item state predicates inside a bounding box off-tick ({@code AUDIT-06}).
     */
    public PreparedRollback planFilteredRollback(
        final String worldId,
        final Set<Integer> includeActorIds,
        final Set<Integer> excludeActorIds,
        final int actionMask,
        final @Nullable Predicate<AuditEvent> extraFilter,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final long minTick,
        final long maxTick,
        final ConflictPolicy conflictPolicy,
        final ContainerPolicy containerPolicy,
        final int rollbackMaxBlocks
    ) throws IOException {
        final RollbackPlan raw = this.auditService.planFilteredRollbackOffTick(
            worldId, includeActorIds, excludeActorIds, actionMask, extraFilter,
            minX, minY, minZ, maxX, maxY, maxZ, minTick, maxTick, conflictPolicy
        );
        final Integer singleActor = (includeActorIds != null && includeActorIds.size() == 1)
            ? includeActorIds.iterator().next()
            : null;
        return finalizePlan(worldId, singleActor, null, raw, minTick, conflictPolicy, containerPolicy, rollbackMaxBlocks);
    }

    /** Plans a conflict-aware causal-root ({@code cause:<rootCauseId>}) rollback off-tick. */
    public PreparedRollback planCausalUndo(
        final String worldId,
        final long rootCauseId,
        final ConflictPolicy conflictPolicy,
        final ContainerPolicy containerPolicy,
        final int rollbackMaxBlocks
    ) throws IOException {
        final RollbackPlan raw = this.auditService.planCausalUndoOffTick(worldId, rootCauseId, conflictPolicy);
        return finalizePlan(worldId, null, rootCauseId, raw, 0L, conflictPolicy, containerPolicy, rollbackMaxBlocks);
    }

    /**
     * Executes a prepared selective rollback enforcing {@code preserve-newer} offline-peer
     * fail-closed verification ({@code STATUS_CONFLICT_UNVERIFIED}), {@code ClaimVerifier}
     * ({@code S-003}), {@code RegionShardFence}, {@code offline-region-policy}, and privileged
     * override RBAC.
     */
    public CompletableFuture<RollbackExecutionReport> executeRollback(
        final PreparedRollback prepared,
        final @Nullable UUID actorUuid,
        final String actorName,
        final ClaimVerifier claimVerifier,
        final String offlineRegionPolicy,
        final boolean hasOverridePermission
    ) {
        Objects.requireNonNull(prepared, "prepared");
        Objects.requireNonNull(claimVerifier, "claimVerifier");

        if (prepared.conflictPolicy() == ConflictPolicy.OVERWRITE_ALL && !hasOverridePermission) {
            return CompletableFuture.completedFuture(new RollbackExecutionReport(
                LshdHistoryRpcCodec.STATUS_POLICY_DISABLED,
                null, 0, 0, 0, prepared.skippedNewerConflicts(), 0, 0,
                "conflicts:overwrite-with-audit requires goldleaf.history.override"
            ));
        }
        if (prepared.containerPolicy() == ContainerPolicy.FORCE_WITH_AUDIT && !hasOverridePermission) {
            return CompletableFuture.completedFuture(new RollbackExecutionReport(
                LshdHistoryRpcCodec.STATUS_POLICY_DISABLED,
                null, 0, 0, 0, prepared.skippedNewerConflicts(), 0, 0,
                "containers:force-with-audit requires goldleaf.history.override"
            ));
        }
        if (prepared.conflictPolicy() == ConflictPolicy.PRESERVE_NEWER && !prepared.coverageComplete()) {
            return CompletableFuture.completedFuture(new RollbackExecutionReport(
                LshdHistoryRpcCodec.STATUS_CONFLICT_UNVERIFIED,
                null, 0, 0, 0, prepared.skippedNewerConflicts(), 0, 0,
                "Refused preserve-newer rollback: post-target S_storage peer offline/unverified (S-004)"
            ));
        }
        if (!prepared.offlineRegionKeys().isEmpty() && "reject".equalsIgnoreCase(offlineRegionPolicy)) {
            return CompletableFuture.completedFuture(new RollbackExecutionReport(
                LshdHistoryRpcCodec.STATUS_REGION_OFFLINE,
                null, 0, 0, 0, prepared.skippedNewerConflicts(), 0, 0,
                "Target includes " + prepared.offlineRegionKeys().size()
                    + " offline/hibernated region(s) and offline-region-policy=reject"
            ));
        }

        final UUID txId = UUID.randomUUID();
        final UUID undoId = UUID.randomUUID();
        final UUID effectiveActor = actorUuid != null ? actorUuid : new UUID(0L, 0L);

        final List<BlockEditOp> inverseOps = this.inverseOpsByPlan.get(prepared);

        if (prepared.conflictPolicy() == ConflictPolicy.OVERWRITE_ALL) {
            LOGGER.warn(
                "[GoldLeaf-Audit S-004] conflicts:overwrite-with-audit executed by {} ({}) in {} edits={} undoId={}",
                actorName, effectiveActor, prepared.worldId(), prepared.edits().size(), undoId
            );
        }
        if (prepared.containerPolicy() == ContainerPolicy.FORCE_WITH_AUDIT) {
            LOGGER.warn(
                "[GoldLeaf-Audit S-004] containers:force-with-audit executed by {} ({}) in {} containerDeltas={} undoId={}",
                actorName, effectiveActor, prepared.worldId(), prepared.containerDeltas().size(), undoId
            );
        }

        final List<BlockEditOp> localOps = new ArrayList<>();
        final Map<Long, List<BlockEditOp>> remoteOpsByRegion = new LinkedHashMap<>();
        for (final BlockEditOp op : prepared.edits()) {
            final int rx = Math.floorDiv(op.chunkX(), 32);
            final int rz = Math.floorDiv(op.chunkZ(), 32);
            final RegionLocality loc = this.localityResolver.resolve(prepared.worldId(), rx, rz);
            if (loc.ownership() == RegionOwnership.REMOTE_LEASED) {
                remoteOpsByRegion.computeIfAbsent(packCoords(rx, rz), ignored -> new ArrayList<>()).add(op);
            } else {
                localOps.add(op);
            }
        }

        final List<PlannedContainerDelta> localContainerDeltas = new ArrayList<>();
        final boolean allowContainerReplay = (prepared.containerPolicy() == ContainerPolicy.FORCE_WITH_AUDIT
            || prepared.containerPolicy() == ContainerPolicy.PAIRED_PLAYERDATA)
            && !prepared.containerDeltas().isEmpty()
            && this.liveContainerDeltaApplier != null;
        if (allowContainerReplay) {
            for (final PlannedContainerDelta delta : prepared.containerDeltas()) {
                final int rx = Math.floorDiv(Math.floorDiv(delta.x(), 16), 32);
                final int rz = Math.floorDiv(Math.floorDiv(delta.z(), 16), 32);
                final RegionLocality loc = this.localityResolver.resolve(prepared.worldId(), rx, rz);
                if (loc.ownership() != RegionOwnership.REMOTE_LEASED) {
                    localContainerDeltas.add(delta);
                }
            }
        }

        int appliedRemote = 0;
        int skippedRemoteClaims = 0;
        if (!remoteOpsByRegion.isEmpty()) {
            if (this.remoteApplyDispatcher == null) {
                return CompletableFuture.completedFuture(new RollbackExecutionReport(
                    LshdHistoryRpcCodec.STATUS_LEASE_FENCED,
                    undoId, 0, 0, 0, prepared.skippedNewerConflicts(), prepared.edits().size(), 0,
                    "Remote-leased regions require 0x28 dispatcher", 0
                ));
            }
            for (final Map.Entry<Long, List<BlockEditOp>> e : remoteOpsByRegion.entrySet()) {
                final int rx = (int) e.getKey().longValue();
                final int rz = (int) (e.getKey().longValue() >>> 32);
                final RegionLocality loc = this.localityResolver.resolve(prepared.worldId(), rx, rz);
                final LshdHistoryRpcCodec.RegionApplyRequest req = buildRemoteRequest(
                    txId, undoId, effectiveActor, actorName, prepared, rx, rz, loc.leaseEpoch(), e.getValue()
                );
                final RemoteApplyOutcome out = this.remoteApplyDispatcher.dispatch(
                    loc.ownerNodeId() != null ? loc.ownerNodeId() : "", req
                ).join();
                if (out.statusCode() != LshdHistoryRpcCodec.STATUS_OK) {
                    return CompletableFuture.completedFuture(new RollbackExecutionReport(
                        out.statusCode(),
                        undoId, 0, appliedRemote, skippedRemoteClaims, prepared.skippedNewerConflicts(),
                        e.getValue().size(), 0,
                        "Remote 0x28 rollback failed for (" + rx + "," + rz + "): " + out.message(), 0
                    ));
                }
                if (out.response() != null) {
                    appliedRemote += out.response().appliedBlocks();
                    skippedRemoteClaims += out.response().skippedClaimBlocks();
                }
            }
        }

        final int quarantined = prepared.containerPolicy() == ContainerPolicy.QUARANTINE_DIFF
            ? prepared.matchedContainerEvents()
            : 0;
        final int finalAppliedRemote = appliedRemote;
        final int finalSkippedRemoteClaims = skippedRemoteClaims;
        final List<BlockEditOp> capturedInverseOps = inverseOps != null ? inverseOps : List.of();

        final CompletableFuture<ContainerApplyResult> containerFuture = (!localContainerDeltas.isEmpty())
            ? this.liveContainerDeltaApplier.applyContainerDeltas(
                prepared.worldId(), effectiveActor, List.copyOf(localContainerDeltas), claimVerifier
            )
            : CompletableFuture.completedFuture(ContainerApplyResult.EMPTY);

        final List<PlannedEntityRevert> localEntityReverts = new ArrayList<>();
        if (!prepared.entityReverts().isEmpty() && this.liveEntityRevertApplier != null) {
            for (final PlannedEntityRevert er : prepared.entityReverts()) {
                final int rx = Math.floorDiv(Math.floorDiv(er.x(), 16), 32);
                final int rz = Math.floorDiv(Math.floorDiv(er.z(), 16), 32);
                final RegionLocality loc = this.localityResolver.resolve(prepared.worldId(), rx, rz);
                if (loc.ownership() != RegionOwnership.REMOTE_LEASED) {
                    localEntityReverts.add(er);
                }
            }
        }
        final CompletableFuture<EntityRevertApplyResult> entityFuture = (!localEntityReverts.isEmpty())
            ? this.liveEntityRevertApplier.applyEntityReverts(
                prepared.worldId(), effectiveActor, List.copyOf(localEntityReverts),
                prepared.containerPolicy(), claimVerifier
            )
            : CompletableFuture.completedFuture(EntityRevertApplyResult.EMPTY);

        final List<PlannedVoxelRevert> localBlockEntities = new ArrayList<>();
        if (!prepared.blockEntityReverts().isEmpty() && this.liveBlockEntityApplier != null) {
            for (final PlannedVoxelRevert beRev : prepared.blockEntityReverts()) {
                final int rx = Math.floorDiv(Math.floorDiv(beRev.x(), 16), 32);
                final int rz = Math.floorDiv(Math.floorDiv(beRev.z(), 16), 32);
                final RegionLocality loc = this.localityResolver.resolve(prepared.worldId(), rx, rz);
                if (loc.ownership() != RegionOwnership.REMOTE_LEASED) {
                    localBlockEntities.add(beRev);
                }
            }
        }

        if (localOps.isEmpty()) {
            return containerFuture.thenCombine(entityFuture, (final ContainerApplyResult cRes, final EntityRevertApplyResult eRes) -> {
                final List<PlannedContainerDelta> cInv = cRes != null ? cRes.inverseDeltas() : List.of();
                final List<PlannedEntityRevert> eInv = eRes != null ? eRes.inverseEntityReverts() : List.of();
                if (!capturedInverseOps.isEmpty() || !cInv.isEmpty() || !eInv.isEmpty()) {
                    rememberUndoBatch(undoId, new InverseRollbackBatch(
                        prepared.worldId(), capturedInverseOps, cInv, List.of(), eInv
                    ));
                }
                final int qTotal = quarantined + (eRes != null ? eRes.quarantinedContainerEntities() : 0);
                return new RollbackExecutionReport(
                    LshdHistoryRpcCodec.STATUS_OK,
                    undoId, 0, finalAppliedRemote,
                    finalSkippedRemoteClaims
                        + (cRes != null ? cRes.skippedClaimDeltas() : 0)
                        + (eRes != null ? eRes.skippedClaimEntities() : 0),
                    prepared.skippedNewerConflicts(), 0, qTotal,
                    "Rollback completed",
                    cRes != null ? cRes.appliedDeltas() : 0
                );
            });
        }

        final BulkEditBatch batch = new BulkEditBatch(prepared.worldId(), actorUuid, localOps, true, true);
        final CompletableFuture<BulkEditResult> bulkFuture;
        final boolean prevSuppress = Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get());
        GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(Boolean.TRUE);
        try {
            bulkFuture = this.bulkEditService.submitBulkEdit(batch, claimVerifier);
        } finally {
            GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(prevSuppress);
        }
        // Apply BlockEntity NBT AFTER bulk block states are restored so LevelChunk owns the BlockEntity
        final CompletableFuture<BlockEntityApplyResult> beFuture = (!localBlockEntities.isEmpty())
            ? bulkFuture.thenCompose(ignored -> this.liveBlockEntityApplier.applyBlockEntities(
                prepared.worldId(), effectiveActor, List.copyOf(localBlockEntities),
                prepared.containerPolicy(), claimVerifier
            ))
            : CompletableFuture.completedFuture(BlockEntityApplyResult.EMPTY);

        return CompletableFuture.allOf(bulkFuture, containerFuture, beFuture, entityFuture).thenApply(ignored -> {
            final BulkEditResult res = bulkFuture.join();
            final ContainerApplyResult cRes = containerFuture.join();
            final BlockEntityApplyResult bRes = beFuture.join();
            final EntityRevertApplyResult eRes = entityFuture.join();
            final List<PlannedContainerDelta> cInv = cRes != null ? cRes.inverseDeltas() : List.of();
            final List<PlannedVoxelRevert> bInv = bRes != null ? bRes.inverseBlockEntities() : List.of();
            final List<PlannedEntityRevert> eInv = eRes != null ? eRes.inverseEntityReverts() : List.of();
            if (!capturedInverseOps.isEmpty() || !cInv.isEmpty() || !bInv.isEmpty() || !eInv.isEmpty()) {
                rememberUndoBatch(undoId, new InverseRollbackBatch(
                    prepared.worldId(), capturedInverseOps, cInv, bInv, eInv
                ));
            }
            final int qTotal = quarantined
                + (bRes != null ? bRes.quarantinedContainers() : 0)
                + (eRes != null ? eRes.quarantinedContainerEntities() : 0);
            return new RollbackExecutionReport(
                LshdHistoryRpcCodec.STATUS_OK,
                undoId,
                res.appliedBlocks(),
                finalAppliedRemote,
                res.claimDeniedBlocks()
                    + finalSkippedRemoteClaims
                    + (cRes != null ? cRes.skippedClaimDeltas() : 0)
                    + (bRes != null ? bRes.skippedClaimBlockEntities() : 0)
                    + (eRes != null ? eRes.skippedClaimEntities() : 0),
                prepared.skippedNewerConflicts(),
                res.remoteFencedBlocks(),
                qTotal,
                "Rollback completed",
                cRes != null ? cRes.appliedDeltas() : 0
            );
        });
    }

    private PreparedRollback finalizePlan(
        final String worldId,
        final @Nullable Integer targetActorId,
        final @Nullable Long rootCauseId,
        final RollbackPlan raw,
        final long earliestTargetMs,
        final ConflictPolicy conflictPolicy,
        final ContainerPolicy containerPolicy,
        final int rollbackMaxBlocks
    ) {
        if (raw.voxelReverts().size() > rollbackMaxBlocks) {
            throw new IllegalStateException(
                "Rollback exceeds rollback-max-blocks=" + rollbackMaxBlocks + " (S-004)"
            );
        }

        int skippedConflicts = raw.skippedNewerConflicts();
        boolean coverageComplete = true;
        final Set<String> remoteConflictedCoords = new LinkedHashSet<>();

        // Optional 0x27 HQ_OP_CONFLICT_CHECK across remote S_storage peers (ADR-055 §4.2, §4.3)
        if (this.remoteConflictVerifier != null && !raw.voxelReverts().isEmpty()) {
            final Map<Long, List<LshdHistoryRpcCodec.ConflictCheckCoord>> byRegion = new LinkedHashMap<>();
            for (final PlannedVoxelRevert rev : raw.voxelReverts()) {
                final int rx = Math.floorDiv(rev.x() >> 4, 32);
                final int rz = Math.floorDiv(rev.z() >> 4, 32);
                byRegion.computeIfAbsent(packCoords(rx, rz), ignored -> new ArrayList<>())
                    .add(new LshdHistoryRpcCodec.ConflictCheckCoord(rev.x(), rev.y(), rev.z(), earliestTargetMs, 1L, 0));
            }
            for (final Map.Entry<Long, List<LshdHistoryRpcCodec.ConflictCheckCoord>> e : byRegion.entrySet()) {
                final int rx = (int) e.getKey().longValue();
                final int rz = (int) (e.getKey().longValue() >>> 32);
                final LshdHistoryRpcCodec.ConflictCheckResponse resp =
                    this.remoteConflictVerifier.checkPostTargetConflicts(new LshdHistoryRpcCodec.ConflictCheckRequest(
                        worldId, rx, rz, earliestTargetMs, System.currentTimeMillis(), e.getValue()
                    ));
                if (!resp.isCoverageComplete()) {
                    coverageComplete = false;
                }
                for (final LshdHistoryRpcCodec.ConflictEntry c : resp.conflicts()) {
                    remoteConflictedCoords.add(c.x() + "," + c.y() + "," + c.z());
                }
            }
        }

        final List<BlockEditOp> edits = new ArrayList<>(raw.voxelReverts().size());
        final List<BlockEditOp> inverseOps = new ArrayList<>(raw.voxelReverts().size());
        final List<PlannedVoxelRevert> blockEntityReverts = new ArrayList<>();
        final Set<Long> remoteRegions = new LinkedHashSet<>();
        final Set<Long> offlineRegions = new LinkedHashSet<>();
        for (final PlannedVoxelRevert rev : raw.voxelReverts()) {
            final String coordKey = rev.x() + "," + rev.y() + "," + rev.z();
            if (conflictPolicy == ConflictPolicy.PRESERVE_NEWER && remoteConflictedCoords.contains(coordKey)) {
                skippedConflicts++;
                continue;
            }
            edits.add(new BlockEditOp(
                rev.x(), rev.y(), rev.z(), this.stateSpecResolver.resolveBlockStateSpec(rev.targetState())
            ));
            inverseOps.add(new BlockEditOp(
                rev.x(), rev.y(), rev.z(), this.stateSpecResolver.resolveBlockStateSpec(rev.expectedCurrentState())
            ));
            if (rev.restoreBlockEntityNbt() != null && rev.restoreBlockEntityNbt().length > 0) {
                blockEntityReverts.add(rev);
            }
            final int rx = Math.floorDiv(rev.x() >> 4, 32);
            final int rz = Math.floorDiv(rev.z() >> 4, 32);
            final RegionLocality loc = this.localityResolver.resolve(worldId, rx, rz);
            if (loc.ownership() == RegionOwnership.REMOTE_LEASED) {
                remoteRegions.add(packCoords(rx, rz));
            } else if (loc.ownership() == RegionOwnership.OFFLINE_UNLEASED) {
                offlineRegions.add(packCoords(rx, rz));
            }
        }

        final List<PlannedContainerDelta> filteredContainerDeltas = new ArrayList<>(raw.containerDeltas().size());
        for (final PlannedContainerDelta delta : raw.containerDeltas()) {
            final String coordKey = delta.x() + "," + delta.y() + "," + delta.z();
            if (conflictPolicy == ConflictPolicy.PRESERVE_NEWER && remoteConflictedCoords.contains(coordKey)) {
                skippedConflicts++;
                continue;
            }
            filteredContainerDeltas.add(delta);
        }

        final PreparedRollback prepared = new PreparedRollback(
            worldId,
            targetActorId,
            rootCauseId,
            conflictPolicy,
            containerPolicy,
            List.copyOf(edits),
            skippedConflicts,
            raw.matchedContainerEvents(),
            coverageComplete,
            List.copyOf(remoteRegions),
            List.copyOf(offlineRegions),
            List.copyOf(filteredContainerDeltas),
            List.copyOf(blockEntityReverts),
            raw.entityReverts() != null ? List.copyOf(raw.entityReverts()) : List.of()
        );
        this.inverseOpsByPlan.put(prepared, List.copyOf(inverseOps));
        return prepared;
    }

    public boolean hasUndoBatch(final UUID undoId) {
        return this.undoBatches.containsKey(undoId);
    }

    /** Reverses a prior selective rollback using its captured pre-operation inverse block ops. */
    public CompletableFuture<RollbackExecutionReport> executeUndo(
        final UUID targetUndoId,
        final @Nullable UUID actorUuid,
        final String actorName,
        final ClaimVerifier claimVerifier
    ) {
        Objects.requireNonNull(targetUndoId, "targetUndoId");
        Objects.requireNonNull(claimVerifier, "claimVerifier");
        final InverseRollbackBatch inverse = this.undoBatches.get(targetUndoId);
        if (inverse == null) {
            return CompletableFuture.completedFuture(new RollbackExecutionReport(
                LshdHistoryRpcCodec.STATUS_NOT_FOUND,
                null, 0, 0, 0, 0, 0, 0,
                "Unknown rollback undoId: " + targetUndoId
            ));
        }
        final CompletableFuture<ContainerApplyResult> containerFuture =
            (!inverse.containerDeltas().isEmpty() && this.liveContainerDeltaApplier != null)
                ? this.liveContainerDeltaApplier.applyContainerDeltas(
                    inverse.worldId(), actorUuid, inverse.containerDeltas(), claimVerifier
                )
                : CompletableFuture.completedFuture(ContainerApplyResult.EMPTY);

        final CompletableFuture<EntityRevertApplyResult> entityFuture =
            (!inverse.entityReverts().isEmpty() && this.liveEntityRevertApplier != null)
                ? this.liveEntityRevertApplier.applyEntityReverts(
                    inverse.worldId(), actorUuid, inverse.entityReverts(), ContainerPolicy.FORCE_WITH_AUDIT, claimVerifier
                )
                : CompletableFuture.completedFuture(EntityRevertApplyResult.EMPTY);

        if (inverse.ops().isEmpty()) {
            return containerFuture.thenCombine(entityFuture, (final ContainerApplyResult cRes, final EntityRevertApplyResult eRes) ->
                new RollbackExecutionReport(
                    LshdHistoryRpcCodec.STATUS_OK,
                    targetUndoId,
                    0,
                    0,
                    (cRes != null ? cRes.skippedClaimDeltas() : 0)
                        + (eRes != null ? eRes.skippedClaimEntities() : 0),
                    0,
                    0,
                    0,
                    "Rollback undo completed by " + actorName,
                    cRes != null ? cRes.appliedDeltas() : 0
                )
            );
        }

        final BulkEditBatch batch = new BulkEditBatch(inverse.worldId(), actorUuid, inverse.ops(), true, true);
        final CompletableFuture<BulkEditResult> bulkFuture;
        final boolean prevSuppress = Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get());
        GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(Boolean.TRUE);
        try {
            bulkFuture = this.bulkEditService.submitBulkEdit(batch, claimVerifier);
        } finally {
            GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.set(prevSuppress);
        }
        final CompletableFuture<BlockEntityApplyResult> beFuture =
            (!inverse.blockEntityReverts().isEmpty() && this.liveBlockEntityApplier != null)
                ? bulkFuture.thenCompose(ignored -> this.liveBlockEntityApplier.applyBlockEntities(
                    inverse.worldId(), actorUuid, inverse.blockEntityReverts(),
                    ContainerPolicy.FORCE_WITH_AUDIT, claimVerifier
                ))
                : CompletableFuture.completedFuture(BlockEntityApplyResult.EMPTY);
        return CompletableFuture.allOf(bulkFuture, containerFuture, beFuture, entityFuture).thenApply(ignored -> {
            final BulkEditResult res = bulkFuture.join();
            final ContainerApplyResult cRes = containerFuture.join();
            final BlockEntityApplyResult bRes = beFuture.join();
            final EntityRevertApplyResult eRes = entityFuture.join();
            return new RollbackExecutionReport(
                LshdHistoryRpcCodec.STATUS_OK,
                targetUndoId,
                res.appliedBlocks(),
                0,
                res.claimDeniedBlocks()
                    + (cRes != null ? cRes.skippedClaimDeltas() : 0)
                    + (bRes != null ? bRes.skippedClaimBlockEntities() : 0)
                    + (eRes != null ? eRes.skippedClaimEntities() : 0),
                0,
                res.remoteFencedBlocks(),
                0,
                "Rollback undo completed by " + actorName,
                cRes != null ? cRes.appliedDeltas() : 0
            );
        });
    }

    private void rememberUndoBatch(final UUID undoId, final InverseRollbackBatch batch) {
        this.undoBatches.put(undoId, batch);
        this.undoBatchOrder.add(undoId);
        while (this.undoBatches.size() > MAX_RETAINED_ROLLBACK_UNDOS) {
            final UUID oldest = this.undoBatchOrder.poll();
            if (oldest == null) {
                break;
            }
            this.undoBatches.remove(oldest);
        }
        persistUndoBatches();
    }

    private void loadUndoBatches() {
        final Path root = this.auditService.archiveRoot();
        if (root == null) {
            return;
        }
        final Path file = root.resolve(UNDO_BATCHES_FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            final Map<UUID, String> worldById = new LinkedHashMap<>();
            final Map<UUID, List<BlockEditOp>> opsById = new LinkedHashMap<>();
            final Map<UUID, List<PlannedContainerDelta>> containerDeltasById = new LinkedHashMap<>();
            final Map<UUID, List<PlannedVoxelRevert>> beRevertsById = new LinkedHashMap<>();
            final Map<UUID, List<PlannedEntityRevert>> entityRevertsById = new LinkedHashMap<>();
            for (final String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("C\t")) {
                    final String[] cols = line.split("\t", 9);
                    if (cols.length < 8) {
                        continue;
                    }
                    try {
                        final UUID id = UUID.fromString(cols[1].trim());
                        worldById.putIfAbsent(id, cols[2].trim());
                        final byte[] meta = (cols.length >= 9 && !cols[8].isEmpty())
                            ? java.util.Base64.getDecoder().decode(cols[8].trim())
                            : null;
                        containerDeltasById.computeIfAbsent(id, ignored -> new ArrayList<>()).add(
                            new PlannedContainerDelta(
                                Integer.parseInt(cols[3].trim()),
                                Integer.parseInt(cols[4].trim()),
                                Integer.parseInt(cols[5].trim()),
                                Integer.parseInt(cols[6].trim()),
                                Integer.parseInt(cols[7].trim()),
                                meta
                            )
                        );
                    } catch (final IllegalArgumentException ex) {
                        LOGGER.warn("[GoldLeaf-Audit S-004] Ignoring malformed container undo line in {}", file, ex);
                    }
                    continue;
                }
                if (line.startsWith("B\t")) {
                    final String[] cols = line.split("\t", 9);
                    if (cols.length < 9) {
                        continue;
                    }
                    try {
                        final UUID id = UUID.fromString(cols[1].trim());
                        worldById.putIfAbsent(id, cols[2].trim());
                        final byte[] nbt = !cols[8].isEmpty()
                            ? java.util.Base64.getDecoder().decode(cols[8].trim())
                            : null;
                        beRevertsById.computeIfAbsent(id, ignored -> new ArrayList<>()).add(
                            new PlannedVoxelRevert(
                                Integer.parseInt(cols[3].trim()),
                                Integer.parseInt(cols[4].trim()),
                                Integer.parseInt(cols[5].trim()),
                                Integer.parseInt(cols[6].trim()),
                                Integer.parseInt(cols[7].trim()),
                                nbt
                            )
                        );
                    } catch (final IllegalArgumentException ex) {
                        LOGGER.warn("[GoldLeaf-Audit S-004] Ignoring malformed block-entity undo line in {}", file, ex);
                    }
                    continue;
                }
                if (line.startsWith("E\t")) {
                    final String[] cols = line.split("\t", 11);
                    if (cols.length < 10) {
                        continue;
                    }
                    try {
                        final UUID id = UUID.fromString(cols[1].trim());
                        worldById.putIfAbsent(id, cols[2].trim());
                        final byte[] nbt = (cols.length >= 11 && !cols[10].isEmpty())
                            ? java.util.Base64.getDecoder().decode(cols[10].trim())
                            : null;
                        entityRevertsById.computeIfAbsent(id, ignored -> new ArrayList<>()).add(
                            new PlannedEntityRevert(
                                Integer.parseInt(cols[3].trim()),
                                Integer.parseInt(cols[4].trim()),
                                Integer.parseInt(cols[5].trim()),
                                Integer.parseInt(cols[6].trim()),
                                Integer.parseInt(cols[7].trim()),
                                cols[8].trim(),
                                Integer.parseInt(cols[9].trim()),
                                nbt
                            )
                        );
                    } catch (final IllegalArgumentException ex) {
                        LOGGER.warn("[GoldLeaf-Audit S-004] Ignoring malformed entity undo line in {}", file, ex);
                    }
                    continue;
                }
                final String[] cols = line.split("\t", 6);
                if (cols.length < 6) {
                    continue;
                }
                try {
                    final UUID id = UUID.fromString(cols[0].trim());
                    worldById.putIfAbsent(id, cols[1].trim());
                    opsById.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new BlockEditOp(
                        Integer.parseInt(cols[2].trim()),
                        Integer.parseInt(cols[3].trim()),
                        Integer.parseInt(cols[4].trim()),
                        cols[5].trim()
                    ));
                } catch (final IllegalArgumentException ex) {
                    LOGGER.warn("[GoldLeaf-Audit S-004] Ignoring malformed undo-batch line in {}", file, ex);
                }
            }
            for (final Map.Entry<UUID, String> e : worldById.entrySet()) {
                final UUID id = e.getKey();
                this.undoBatches.put(
                    id,
                    new InverseRollbackBatch(
                        e.getValue(),
                        List.copyOf(opsById.getOrDefault(id, List.of())),
                        List.copyOf(containerDeltasById.getOrDefault(id, List.of())),
                        List.copyOf(beRevertsById.getOrDefault(id, List.of())),
                        List.copyOf(entityRevertsById.getOrDefault(id, List.of()))
                    )
                );
                this.undoBatchOrder.add(id);
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Audit S-004] Failed loading persisted undo batches from {}", file, ex);
        }
    }

    private void persistUndoBatches() {
        final Path root = this.auditService.archiveRoot();
        if (root == null) {
            return;
        }
        try {
            Files.createDirectories(root);
            final StringBuilder sb = new StringBuilder();
            for (final Map.Entry<UUID, InverseRollbackBatch> e : this.undoBatches.entrySet()) {
                final String world = e.getValue().worldId().replace('\t', ' ');
                for (final BlockEditOp op : e.getValue().ops()) {
                    sb.append(e.getKey()).append('\t')
                        .append(world).append('\t')
                        .append(op.x()).append('\t')
                        .append(op.y()).append('\t')
                        .append(op.z()).append('\t')
                        .append(op.blockStateSpec().replace('\t', ' ').replace('\n', ' '))
                        .append('\n');
                }
                for (final PlannedContainerDelta c : e.getValue().containerDeltas()) {
                    sb.append("C\t").append(e.getKey()).append('\t')
                        .append(world).append('\t')
                        .append(c.x()).append('\t')
                        .append(c.y()).append('\t')
                        .append(c.z()).append('\t')
                        .append(c.itemStateId()).append('\t')
                        .append(c.signedDelta()).append('\t')
                        .append(c.metaBytes() != null && c.metaBytes().length > 0
                            ? java.util.Base64.getEncoder().encodeToString(c.metaBytes())
                            : "")
                        .append('\n');
                }
                for (final PlannedVoxelRevert b : e.getValue().blockEntityReverts()) {
                    sb.append("B\t").append(e.getKey()).append('\t')
                        .append(world).append('\t')
                        .append(b.x()).append('\t')
                        .append(b.y()).append('\t')
                        .append(b.z()).append('\t')
                        .append(b.targetState()).append('\t')
                        .append(b.expectedCurrentState()).append('\t')
                        .append(b.restoreBlockEntityNbt() != null && b.restoreBlockEntityNbt().length > 0
                            ? java.util.Base64.getEncoder().encodeToString(b.restoreBlockEntityNbt())
                            : "")
                        .append('\n');
                }
                for (final PlannedEntityRevert er : e.getValue().entityReverts()) {
                    sb.append("E\t").append(e.getKey()).append('\t')
                        .append(world).append('\t')
                        .append(er.x()).append('\t')
                        .append(er.y()).append('\t')
                        .append(er.z()).append('\t')
                        .append(er.action()).append('\t')
                        .append(er.entityTypeId()).append('\t')
                        .append(er.entityTypeSpec().replace('\t', ' ').replace('\n', ' ')).append('\t')
                        .append(er.count()).append('\t')
                        .append(er.entityNbt() != null && er.entityNbt().length > 0
                            ? java.util.Base64.getEncoder().encodeToString(er.entityNbt())
                            : "")
                        .append('\n');
                }
            }
            final Path tmp = root.resolve(UNDO_BATCHES_FILE_NAME + ".tmp");
            final Path dest = root.resolve(UNDO_BATCHES_FILE_NAME);
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final IOException fallback) {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Audit S-004] Failed persisting undo batches under {}", root, ex);
        }
    }

    private static LshdHistoryRpcCodec.RegionApplyRequest buildRemoteRequest(
        final UUID txId,
        final UUID undoId,
        final UUID actorUuid,
        final String actorName,
        final PreparedRollback prepared,
        final int rx,
        final int rz,
        final long expectedLeaseEpoch,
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
            txId, undoId, actorUuid, actorName, LshdHistoryRpcCodec.SOURCE_ROLLBACK,
            prepared.worldId(), rx, rz, Math.max(1L, expectedLeaseEpoch),
            LshdHistoryRpcCodec.FLAG_COMMIT_PRE_OP_UNDO | LshdHistoryRpcCodec.FLAG_ENFORCE_CLAIMS_S003,
            prepared.containerPolicy().ordinal(), prepared.conflictPolicy().ordinal(),
            0x03, 0, 1, 0, 0, palette, packed
        );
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
}
