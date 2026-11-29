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
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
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

    private record StoredPendingHandoff(RegionMigrationHook.PendingPlayerHandoff target, long expiresAtMs) {
    }

    private record StoredPendingPlayerState(byte[] compressedNbt, long expiresAtMs) {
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
    private final ConcurrentHashMap<UUID, StoredPendingHandoff> pendingInboundHandoffs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, StoredPendingPlayerState> pendingInboundPlayerStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, FragmentAssembly> inboundFragmentAssemblies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, OutboundPlayerStateTransfer> unackedOutboundTransfers = new ConcurrentHashMap<>();
    private final AtomicLong transferIdSeq = new AtomicLong(1L);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile @Nullable LshdRemoteShardRpcClient attachedRpcClient;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.HaloVoxelBatch> haloBatchListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.SeamScheduledTick> seamTickListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.CombatArbitration> combatListener;
    private volatile @Nullable Consumer<GoldLeafShardPeerTransport.PlayerHandoff> handoffListener;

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
        final byte[] frame = GoldLeafShardPeerTransport.encodeHaloVoxelBatch(
            worldId,
            regionId,
            chunkKeys,
            sectionYs,
            packedCells,
            count
        );
        if (this.transport.broadcastFrame(frame) > 0) {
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

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        this.inFlightHandoffUntilMs.clear();
        this.pendingInboundHandoffs.clear();
        this.transport.close();
    }
}
