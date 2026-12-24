package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.zip.Deflater;
import net.minecraft.network.CipherEncoder;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 shared-buffer broadcast implementation for {@link BroadcastPacketEncoder}
 * ({@code goldleaf-ADR-009} §1.2, §2.2, §3.2; {@code goldleaf-ADR-039}).
 *
 * <p>Guarantees:
 * <ul>
 *   <li><strong>Mixed-interceptor safety ({@code S-004}):</strong> Any viewer flagged by
 *       {@link ConnectionInterceptorGuard} bypasses the shared buffer and receives the
 *       packet via per-player fallback so rewritten payloads never leak across connections.</li>
 *   <li><strong>Bit-exact wire pre-framing &amp; encryption parity ({@code S-001}):</strong>
 *       Eligible packets are serialized and wire-framed once per tick into a shared read-only
 *       byte slab and coalesced per Netty EventLoop via {@link EventLoopBroadcastWave},
 *       allocating one unshared ({@code refCnt == 1}) direct buffer per viewer so in-place
 *       {@code CipherEncoder} encryption never aliases shared memory.</li>
 *   <li><strong>Zero {@link ByteBuf} leaks ({@code S-002}):</strong> All {@link ByteBuf}
 *       allocations are strictly balanced on normal, inactive-channel, exception, and
 *       EventLoop-shutdown paths.</li>
 * </ul>
 * </p>
 *
 * @governedBy goldleaf-ADR-009, goldleaf-ADR-039
 * @trace S-001, S-002, S-004
 */
public final class SharedBroadcastPacketEncoder implements BroadcastPacketEncoder {

    private static final Logger LOGGER = LoggerFactory.getLogger(SharedBroadcastPacketEncoder.class);
    private static final AttributeKey<ChannelBroadcastState> BROADCAST_STATE_KEY =
        AttributeKey.valueOf("goldleaf.sharedBroadcastState");
    private static final AtomicLong NEXT_BATCH_EPOCH = new AtomicLong();
    private static final AtomicInteger NEXT_BROADCAST_STATE_HASH = new AtomicInteger();
    private static final AtomicLong GLOBAL_STATE_CHANGE_EPOCH = new AtomicLong(1L);
    private static final AtomicLong TOTAL_FRAMED_SLAB_BYTES = new AtomicLong();
    private static final LongAdder TOTAL_WAVE_OUTBOUND_BYTES = new LongAdder();
    private static final AtomicLong TOTAL_LOD_DROPPED_DELIVERIES = new AtomicLong();
    private static final ThreadLocal<TrackerBatchState> TRACKER_BATCH =
        ThreadLocal.withInitial(TrackerBatchState::new);

    /**
     * Releases the calling thread's cached {@link TrackerBatchState} scratch ({@code S-002}).
     */
    public static void clearThreadLocalScratch() {
        TRACKER_BATCH.remove();
    }
    private static final @Nullable Class<?> NETTY_ABSTRACT_CTX_CLASS;
    private static final @Nullable VarHandle NETTY_CTX_NEXT_VH;

    static {
        Class<?> ctxCls = null;
        VarHandle nextVh = null;
        try {
            ctxCls = Class.forName("io.netty.channel.AbstractChannelHandlerContext");
            final MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(ctxCls, MethodHandles.lookup());
            nextVh = lookup.findVarHandle(ctxCls, "next", ctxCls);
        } catch (final Throwable t) {
            LOGGER.debug("Zero-alloc Netty pipeline walker unavailable; falling back to pipeline.names()", t);
            ctxCls = null;
            nextVh = null;
        }
        NETTY_ABSTRACT_CTX_CLASS = ctxCls;
        NETTY_CTX_NEXT_VH = nextVh;
    }

    public static long totalFramedSlabBytes() {
        return TOTAL_FRAMED_SLAB_BYTES.get();
    }

    public static long totalWaveOutboundBytes() {
        return TOTAL_WAVE_OUTBOUND_BYTES.sum();
    }

    public static long totalLodDroppedDeliveries() {
        return TOTAL_LOD_DROPPED_DELIVERIES.get();
    }

    public static void setActiveTickLodContext(final @Nullable BroadcastLodController lod, final long gameTime) {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        batch.activeLod = lod;
        batch.activeGameTime = gameTime;
        batch.hasAnyPerClientThrottledViewer = refreshRegionPlayerQosTiers();
    }

    /**
     * Refreshes region-confined per-player predictive QoS tiers ({@code T0..T3}, {@code goldleaf-ADR-063})
     * on the owning Folia region {@code TickThread} ({@code F-001}). Inert (returns {@code false} in
     * {@code O(1)}) when neither {@code network.uplink-budget-mbps} nor {@code network.per-player-max-kbps}
     * is active.
     */
    @SuppressWarnings("java:S2583") // Folia @NullMarked region accessors return null off-region or during shutdown
    private static boolean refreshRegionPlayerQosTiers() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final GoldLeafConfig.Network net = cfg != null ? cfg.network : null;
        if (net == null || !net.predictivePerClientQos) {
            return false;
        }
        final OutboundBandwidthTelemetry.UplinkSnapshot snap = OutboundBandwidthTelemetry.global().snapshot();
        if (net.perPlayerMaxKbps <= 0 && snap.effectiveWanBudgetMbps() <= 0.0D) {
            return false;
        }
        final var curRegion = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion();
        if (curRegion == null) {
            return false;
        }
        final var regionData = curRegion.getData();
        final var pacer = regionData != null ? regionData.getRegionChunkPacer() : null;
        if (pacer == null) {
            return false;
        }
        final var worldData = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegionizedWorldData();
        if (worldData == null) {
            return false;
        }
        final List<ServerPlayer> localPlayers = worldData.getLocalPlayers();
        final int localCount = localPlayers.size();
        if (localCount == 0) {
            return false;
        }
        final int regionTrackedEntities = Math.max(0, worldData.trackerEntities.size() - 1);
        final ServerPlayer firstPlayer = localPlayers.get(0);
        final int totalPlayers = (firstPlayer != null && firstPlayer.level().getServer() != null)
            ? Math.max(localCount, firstPlayer.level().getServer().getPlayerCount())
            : localCount;
        final NearbyPlayers nearbyPlayersIndex = worldData.world != null
            ? worldData.world.moonrise$getNearbyPlayers()
            : null;
        final RegionBandwidthLimiter limiter = pacer.bandwidthLimiter();
        final long nowNanos = System.nanoTime();
        boolean anyThrottled = false;
        for (int i = 0; i < localCount; i++) {
            final ServerPlayer sp = localPlayers.get(i);
            if (sp == null || sp.connection == null || sp.connection.connection == null) {
                continue;
            }
            final Object rawState = sp.connection.connection.goldleaf$broadcastState;
            final ChannelBroadcastState st = rawState instanceof ChannelBroadcastState existing ? existing : null;
            final boolean negotiated = DictEntityWaveCodec.isNegotiated(sp.getUUID());
            final byte tier;
            if (limiter.isQosSampleDue(sp, nowNanos)) {
                final long deliveredBytes = st != null ? st.accumulatedBroadcastBytes : 0L;
                int localCrowdEstimate = regionTrackedEntities;
                if (nearbyPlayersIndex != null) {
                    final var near = nearbyPlayersIndex.getPlayersByChunk(
                        sp.chunkPosition().x(),
                        sp.chunkPosition().z(),
                        NearbyPlayers.NearbyMapType.GENERAL_SMALL
                    );
                    if (near != null) {
                        localCrowdEstimate = Math.min(regionTrackedEntities, Math.max(0, near.size() - 1));
                    }
                }
                tier = limiter.evaluatePlayerQosTierWithConfig(
                    sp,
                    negotiated,
                    deliveredBytes,
                    localCrowdEstimate,
                    totalPlayers,
                    snap,
                    net.perPlayerMaxKbps,
                    net.uplinkControlReservePct,
                    true,
                    nowNanos
                );
                if (st != null) {
                    st.accumulatedBroadcastBytes = 0L;
                    st.qosTier = tier;
                }
            } else {
                tier = limiter.cachedPlayerQosTier(sp);
                if (st != null) {
                    st.qosTier = tier;
                }
            }
            if (tier > RegionBandwidthLimiter.TIER_0_FULL) {
                anyThrottled = true;
            }
        }
        return anyThrottled;
    }

    /**
     * Fast pre-send short-circuit allowing {@code ServerEntity#sendChanges} to skip allocating
     * stateless cosmetic packets when {@link BroadcastLodController} proves zero viewers are due
     * this tick (all viewers in a verified group outside lossless Ring 1, zero fallback/interceptor
     * viewers, off-stride for Ring 2 and Ring 3; {@code goldleaf-ADR-063}, {@code S-001}, {@code S-004}).
     */
    public static boolean canSkipStatelessCosmeticForEntity(final Entity entity) {
        if (entity == null) {
            return false;
        }
        final TrackerBatchState batch = TRACKER_BATCH.get();
        final BroadcastLodController lod = batch.activeLod;
        if (batch.depth <= 0 || batch.hasAnyPerClientThrottledViewer || lod == null || lod.mode() != BroadcastLodController.Mode.CROWD_LOD) {
            return false;
        }
        final int entityId = entity.getId();
        final long gameTime = batch.activeGameTime;
        if (lod.shouldDeliverToRing(BroadcastLodController.RING_2, entityId, gameTime)
            || lod.shouldDeliverToRing(BroadcastLodController.RING_3, entityId, gameTime)) {
            return false;
        }
        final ChunkMap.TrackedEntity tracker =
            ((ca.spottedleaf.moonrise.patches.entity_tracker.EntityTrackerEntity) entity).moonrise$getTrackedEntity();
        if (tracker == null || !(tracker.seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy)) {
            return false;
        }
        final NearbyPlayers.TrackedChunk verifiedChunk = versionedSeenBy.goldleaf$getVerifiedChunkIfCurrent();
        if (verifiedChunk == null) {
            return false;
        }
        final WaveViewerGroup group = batch.findGroupForChunk(verifiedChunk);
        if (group == null || !group.hasZeroFallbackViewers()) {
            return false;
        }
        final boolean combatPinned = BroadcastLodController.isCombatOrVehiclePinned(entity);
        final double losslessRadiusSq = combatPinned ? lod.combatPinRadiusSq() : lod.ring1RadiusSq();
        if (!group.isOutsideHorizontalRadiusSq(entity.getX(), entity.getZ(), losslessRadiusSq)) {
            return false;
        }
        if (group.totalEligibleCount > 0) {
            TOTAL_LOD_DROPPED_DELIVERIES.addAndGet(group.totalEligibleCount);
        }
        return true;
    }

    static final int INELIGIBLE_COMPRESSION_THRESHOLD = -2;
    static final int UNCOMPRESSED_THRESHOLD = -1;
    static final int MAX_UNCOMPRESSED_PACKET_BYTES = 8_388_608;
    static final int MAX_VARINT21_BYTES = Varint21LengthFieldPrepender.MAX_VARINT21_BYTES;
    private static final int INITIAL_SLAB_CAPACITY = 16_384;
    private static final int MAX_RETAINED_SLAB_CAPACITY = 1_048_576;
    private static final int INITIAL_SCRATCH_CAPACITY = 4_096;
    private static final int MAX_RETAINED_SCRATCH_CAPACITY = 65_536;
    private static final int MAX_RETAINED_DELIVERY_IDS = 262_144;

    /**
     * Per-channel cached Netty pipeline context and pre-framing eligibility stored directly on
     * {@link Connection#goldleaf$broadcastState} (with {@link Channel#attr} fallback for
     * raw-channel callers; automatically GC'd on disconnect, {@code S-002}). Per-tick wave
     * registration ({@code eventLoopSlot}, {@code localViewerId}) is strictly thread-confined
     * inside {@link TrackerBatchState} so concurrent region ticks touching a transitioning
     * connection can never corrupt each other's {@link EventLoopBucket} indices.
     */
    static final class ChannelBroadcastState {
        final int stateHash = mixStateHash(NEXT_BROADCAST_STATE_HASH.incrementAndGet());
        @Nullable ChannelHandlerContext encoderCtx;
        @Nullable ChannelHandlerContext prependerCtx;
        @Nullable ChannelHandlerContext batchEncryptCtx;
        @Nullable ChannelHandlerContext compressCtx;
        @Nullable CompressionEncoder compressEncoder;
        boolean hasInterceptor;
        boolean canPreFrame;
        boolean encrypted;
        boolean activeInEpoch;
        int compressionThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int pipelineEpoch = Integer.MIN_VALUE;
        int pipelineHandlerCount = -1;
        long pipelineIdentityXor;
        long pipelineIdentitySum;
        long checkedEpoch = Long.MIN_VALUE;
        long lastFlushedBatchEpoch;
        volatile byte qosTier;
        long accumulatedBroadcastBytes;

        private static int mixStateHash(int x) {
            x ^= x >>> 16;
            x *= 0x7FEB352D;
            x ^= x >>> 15;
            x *= 0x846CA68B;
            x ^= x >>> 16;
            return x;
        }

        @Nullable ChannelHandlerContext getEncoderCtx() {
            return this.encoderCtx;
        }

        @Nullable ChannelHandlerContext getPrependerCtx() {
            return this.prependerCtx;
        }

        boolean isIntercepted() {
            return this.hasInterceptor;
        }

        boolean isPreFrameEligible() {
            return this.canPreFrame;
        }

        boolean isEncrypted() {
            return this.encrypted;
        }

        int getCompressionThreshold() {
            return this.compressionThreshold;
        }
    }

    /**
     * Dense resolved viewer snapshot cached on {@link ChunkMap.VersionedSeenBySet#goldleaf$broadcastCache}
     * for partial-crowd (non-verified) entities, eliminating hash-set iterator allocation and 4-hop
     * {@code viewer -> player -> listener -> connection -> channel} pointer chases across ticks.
     * Cleared immediately by {@link ChunkMap.VersionedSeenBySet} on any mutation ({@code S-002}).
     */
    private static final class SeenByBroadcastCache {
        final int seenByEpoch;
        final int count;
        final ServerPlayerConnection[] viewers;
        final @Nullable ServerPlayer[] players;
        final @Nullable Connection[] connections;
        final @Nullable Channel[] channels;
        final @Nullable Channel[] eligibleChannels;
        final @Nullable ChannelBroadcastState[] eligibleStates;
        long resolvedBatchEpoch = Long.MIN_VALUE;
        long resolvedGlobalEpoch = Long.MIN_VALUE;
        int eligibleCount;
        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int preFrameCount;
        long dictResolvedBatchEpoch = Long.MIN_VALUE;
        boolean dictAllNegotiated;
        boolean dictAnyNegotiated;

        SeenByBroadcastCache(
            final int seenByEpoch,
            final int count,
            final ServerPlayerConnection[] viewers,
            final @Nullable ServerPlayer[] players,
            final @Nullable Connection[] connections,
            final @Nullable Channel[] channels
        ) {
            this.seenByEpoch = seenByEpoch;
            this.count = count;
            this.viewers = viewers;
            this.players = players;
            this.connections = connections;
            this.channels = channels;
            this.eligibleChannels = new Channel[count];
            this.eligibleStates = new ChannelBroadcastState[count];
        }

        void ensureStatesResolved(final long currentEpoch, final long refreshedPlayersEpoch) {
            if (currentEpoch != Long.MIN_VALUE && this.resolvedBatchEpoch == currentEpoch) {
                return;
            }
            final long globalEpoch = GLOBAL_STATE_CHANGE_EPOCH.get();
            if (currentEpoch != Long.MIN_VALUE
                && refreshedPlayersEpoch == currentEpoch
                && this.resolvedGlobalEpoch == globalEpoch) {
                this.resolvedBatchEpoch = currentEpoch;
                return;
            }
            this.resolvedBatchEpoch = currentEpoch;
            int elig = 0;
            int primThresh = INELIGIBLE_COMPRESSION_THRESHOLD;
            int preFrame = 0;
            for (int i = 0; i < this.count; i++) {
                Channel ch = null;
                ChannelBroadcastState st = null;
                final Connection conn = this.connections[i];
                final Channel candidate = this.channels[i];
                if (conn != null && candidate != null) {
                    try {
                        final Object rawState = conn.goldleaf$broadcastState;
                        final ChannelBroadcastState resolved = (currentEpoch != Long.MIN_VALUE
                            && rawState instanceof ChannelBroadcastState existing
                            && existing.checkedEpoch == currentEpoch)
                            ? existing
                            : resolveConnectionState(conn, candidate, currentEpoch);
                        if (resolved.activeInEpoch && !resolved.hasInterceptor && resolved.encoderCtx != null) {
                            ch = candidate;
                            st = resolved;
                            elig++;
                            if (resolved.canPreFrame && resolved.prependerCtx != null) {
                                if (primThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                    primThresh = resolved.compressionThreshold;
                                }
                                if (resolved.compressionThreshold == primThresh) {
                                    preFrame++;
                                }
                            }
                        }
                    } catch (final Throwable t) {
                        if (t instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("Falling back to per-player packet send after channel inspection error", t);
                    }
                }
                this.eligibleChannels[i] = ch;
                this.eligibleStates[i] = st;
            }
            this.eligibleCount = elig;
            this.primaryThreshold = primThresh;
            this.preFrameCount = preFrame;
            this.resolvedGlobalEpoch = GLOBAL_STATE_CHANGE_EPOCH.get();
        }
    }

    /**
     * Tick-scoped resolved proxy fan-out group per verified chunk so {@link #tryBroadcastChunkProxyFanOut}
     * resolves viewer connection states and capabilities once per chunk per tick instead of once per
     * entity packet. Cleared unconditionally in {@link TrackerBatchState#clearGroups()} ({@code S-002}).
     */
    private static final class ChunkProxyFanOutGroup {
        final boolean eligible;
        final java.util.UUID @Nullable [] capableUuids;
        final int capableCount;
        final @Nullable ServerPlayerConnection carrier;
        final int minMaxWaveBytes;
        final @Nullable ServerPlayer @Nullable [] fallbackPlayers;
        final @Nullable ServerPlayerConnection @Nullable [] fallbackConns;
        final int fallbackCount;

        static final ChunkProxyFanOutGroup INELIGIBLE =
            new ChunkProxyFanOutGroup(false, null, 0, null, 0, null, null, 0);

        ChunkProxyFanOutGroup(
            final boolean eligible,
            final java.util.UUID @Nullable [] capableUuids,
            final int capableCount,
            final @Nullable ServerPlayerConnection carrier,
            final int minMaxWaveBytes,
            final @Nullable ServerPlayer @Nullable [] fallbackPlayers,
            final @Nullable ServerPlayerConnection @Nullable [] fallbackConns,
            final int fallbackCount
        ) {
            this.eligible = eligible;
            this.capableUuids = capableUuids;
            this.capableCount = capableCount;
            this.carrier = carrier;
            this.minMaxWaveBytes = minMaxWaveBytes;
            this.fallbackPlayers = fallbackPlayers;
            this.fallbackConns = fallbackConns;
            this.fallbackCount = fallbackCount;
        }
    }

    /**
     * Tick-scoped deduplicated viewer group for verified full-chunk crowds ({@code O(1)} per-EventLoop
     * dispatch on the region tick thread). All references are cleared in {@link #endTrackerTickBatch()}
     * {@code finally} ({@code S-002}).
     */
    static final class WaveViewerGroup {
        int totalEligibleCount;
        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int bucketCount;
        int[] eventLoopSlots = EventLoopBroadcastWave.EMPTY_INTS;
        int[] bucketGroupIds = EventLoopBroadcastWave.EMPTY_INTS;
        int[][] sortedMembers = EventLoopBroadcastWave.EMPTY_INT_MATRIX;
        long[][] memberBitsets = new long[0][];
        long fingerprintXor;
        long fingerprintSum;
        int fallbackCount;
        @Nullable ServerPlayerConnection @Nullable [] fallbackViewers;
        @Nullable Channel @Nullable [] fallbackChannels;
        @Nullable ChannelBroadcastState @Nullable [] fallbackStates;
        boolean hasViewerBounds;
        double minViewerX;
        double maxViewerX;
        double minViewerZ;
        double maxViewerZ;

        boolean isWithinHorizontalRadiusSq(final double ex, final double ez, final double radiusSq) {
            if (!this.hasViewerBounds) {
                return false;
            }
            final double dxMin = Math.abs(ex - this.minViewerX);
            final double dxMax = Math.abs(this.maxViewerX - ex);
            final double maxDx = dxMin >= dxMax ? dxMin : dxMax;
            final double dzMin = Math.abs(ez - this.minViewerZ);
            final double dzMax = Math.abs(this.maxViewerZ - ez);
            final double maxDz = dzMin >= dzMax ? dzMin : dzMax;
            return (maxDx * maxDx + maxDz * maxDz) <= radiusSq;
        }

        /**
         * Returns {@code true} only when EVERY viewer inside this verified chunk crowd lies
         * strictly outside {@code radiusSq} horizontally from {@code (ex, ez)} (fail-closed when
         * viewer bounds are absent, {@code S-001}).
         */
        boolean isOutsideHorizontalRadiusSq(final double ex, final double ez, final double radiusSq) {
            if (!this.hasViewerBounds) {
                return false;
            }
            final double dx = ex < this.minViewerX ? (this.minViewerX - ex) : (ex > this.maxViewerX ? (ex - this.maxViewerX) : 0.0D);
            final double dz = ez < this.minViewerZ ? (this.minViewerZ - ez) : (ez > this.maxViewerZ ? (ez - this.maxViewerZ) : 0.0D);
            return (dx * dx + dz * dz) > radiusSq;
        }

        boolean hasZeroFallbackViewers() {
            return this.fallbackCount == 0;
        }

        boolean containsMember(final int eventLoopSlot, final int localViewerId) {
            if (localViewerId < 0) {
                return false;
            }
            for (int s = 0; s < this.bucketCount; s++) {
                if (this.eventLoopSlots[s] == eventLoopSlot) {
                    final long[] bits = this.memberBitsets[s];
                    final int word = localViewerId >>> 6;
                    return word < bits.length && (bits[word] & (1L << localViewerId)) != 0L;
                }
            }
            return false;
        }

        boolean matchesPureGroup(
            final int totalEligible,
            final int threshold,
            final int bCount,
            final long xorFp,
            final long sumFp,
            final int[] slots,
            final int[][] members
        ) {
            if (this.fallbackCount != 0
                || this.totalEligibleCount != totalEligible
                || this.primaryThreshold != threshold
                || this.bucketCount != bCount
                || this.fingerprintXor != xorFp
                || this.fingerprintSum != sumFp) {
                return false;
            }
            for (int s = 0; s < bCount; s++) {
                if (this.eventLoopSlots[s] != slots[s] || !Arrays.equals(this.sortedMembers[s], members[s])) {
                    return false;
                }
            }
            return true;
        }

        void clearRefs() {
            this.fallbackViewers = null;
            this.fallbackChannels = null;
            this.fallbackStates = null;
            this.sortedMembers = EventLoopBroadcastWave.EMPTY_INT_MATRIX;
            this.memberBitsets = new long[0][];
            this.eventLoopSlots = EventLoopBroadcastWave.EMPTY_INTS;
            this.bucketGroupIds = EventLoopBroadcastWave.EMPTY_INTS;
            this.bucketCount = 0;
            this.fallbackCount = 0;
            this.totalEligibleCount = 0;
            this.primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
            this.hasViewerBounds = false;
            this.minViewerX = 0.0D;
            this.maxViewerX = 0.0D;
            this.minViewerZ = 0.0D;
            this.maxViewerZ = 0.0D;
        }
    }

    /**
     * Per-chunk conservative 3-ring LOD partition built once per {@code (chunk, combatPinned)}
     * per tracker tick so every moving entity in that chunk dispatches via {@code O(eventLoopCount)}
     * {@link WaveViewerGroup} bulk runs instead of {@code O(P)} per-viewer distance checks
     * ({@code goldleaf-ADR-036}, {@code goldleaf-ADR-051}, {@code S-001}).
     */
    static final class ChunkLodPartition {
        @Nullable WaveViewerGroup ring1Group;
        @Nullable WaveViewerGroup ring2Group;
        @Nullable WaveViewerGroup ring3Group;
        int ring2ViewerCount;
        int ring3ViewerCount;
        double losslessRadiusSq;
        double ring2RadiusSq;
        boolean combatPinned;

        void clearRefs() {
            this.ring1Group = null;
            this.ring2Group = null;
            this.ring3Group = null;
            this.ring2ViewerCount = 0;
            this.ring3ViewerCount = 0;
        }
    }

    /**
     * Thread-confined per-EventLoop wave accumulator reused across tracker ticks on one region
     * thread. All {@link Channel} and {@link ChannelHandlerContext} references are nulled in
     * {@link #snapshotAndReset(byte[])} before returning from {@code endTrackerTickBatch()}.
     */
    static final class EventLoopBucket {
        Channel[] channels = new Channel[64];
        @Nullable ChannelBroadcastState[] viewerStates = new ChannelBroadcastState[64];
        ChannelHandlerContext[] writeCtxs = new ChannelHandlerContext[64];
        @Nullable ChannelHandlerContext[] encryptCtxs = new ChannelHandlerContext[64];
        boolean hasBatchEncryptViewer;
        int[] viewerTotalBytes = new int[64];
        int[] viewerExcludedBytes = new int[64];
        int viewerCount;

        int[] packetOffsets = new int[64];
        int[] packetLengths = new int[64];
        int[] packetViewerEnd = new int[64];
        int packetCount;
        int currentPacketOffset = -1;

        int[] viewerIds = new int[256];
        int deliveryCount;

        int[][] groupMembers = new int[8][];
        int[] groupTotalBytes = new int[8];
        int groupCount;

        int[] groupPacketGroup = new int[64];
        int[] groupPacketOffsets = new int[64];
        int[] groupPacketLengths = new int[64];
        int[] groupPacketExclude = new int[64];
        int groupPacketCount;
        long groupDeliveryCount;
        long bucketTotalBytes;

        int registerViewer(
            final ChannelBroadcastState state,
            final Channel channel,
            final ChannelHandlerContext prependerCtx,
            final @Nullable ChannelHandlerContext batchEncryptCtx
        ) {
            final int id = this.viewerCount;
            if (id >= this.channels.length) {
                final int next = this.channels.length << 1;
                this.channels = Arrays.copyOf(this.channels, next);
                this.viewerStates = Arrays.copyOf(this.viewerStates, next);
                this.writeCtxs = Arrays.copyOf(this.writeCtxs, next);
                this.encryptCtxs = Arrays.copyOf(this.encryptCtxs, next);
                this.viewerTotalBytes = Arrays.copyOf(this.viewerTotalBytes, next);
                this.viewerExcludedBytes = Arrays.copyOf(this.viewerExcludedBytes, next);
            }
            this.channels[id] = channel;
            this.viewerStates[id] = state;
            this.writeCtxs[id] = prependerCtx;
            this.encryptCtxs[id] = batchEncryptCtx;
            if (batchEncryptCtx != null) {
                this.hasBatchEncryptViewer = true;
            }
            this.viewerTotalBytes[id] = 0;
            this.viewerExcludedBytes[id] = 0;
            this.viewerCount = id + 1;
            return id;
        }

        int registerGroup(final int[] members) {
            final int id = this.groupCount;
            if (id >= this.groupMembers.length) {
                final int next = this.groupMembers.length << 1;
                this.groupMembers = Arrays.copyOf(this.groupMembers, next);
                this.groupTotalBytes = Arrays.copyOf(this.groupTotalBytes, next);
            }
            this.groupMembers[id] = members;
            this.groupTotalBytes[id] = 0;
            this.groupCount = id + 1;
            return id;
        }

        void appendGroupPacket(
            final int groupId,
            final int slabOffset,
            final int framedLen,
            final int excludeLocalViewerId
        ) {
            final int k = this.groupPacketCount;
            if (k >= this.groupPacketOffsets.length) {
                final int next = this.groupPacketOffsets.length << 1;
                this.groupPacketGroup = Arrays.copyOf(this.groupPacketGroup, next);
                this.groupPacketOffsets = Arrays.copyOf(this.groupPacketOffsets, next);
                this.groupPacketLengths = Arrays.copyOf(this.groupPacketLengths, next);
                this.groupPacketExclude = Arrays.copyOf(this.groupPacketExclude, next);
            }
            this.groupPacketGroup[k] = groupId;
            this.groupPacketOffsets[k] = slabOffset;
            this.groupPacketLengths[k] = framedLen;
            this.groupPacketExclude[k] = excludeLocalViewerId;
            this.groupPacketCount = k + 1;
            this.groupTotalBytes[groupId] += framedLen;
            final int[] members = this.groupMembers[groupId];
            if (members != null) {
                final int delivered = members.length - (excludeLocalViewerId >= 0 ? 1 : 0);
                if (delivered > 0) {
                    this.groupDeliveryCount += delivered;
                    this.bucketTotalBytes += (long) framedLen * (long) delivered;
                }
            }
            if (excludeLocalViewerId >= 0) {
                this.viewerExcludedBytes[excludeLocalViewerId] += framedLen;
            }
        }

        long totalDeliveries() {
            return (long) this.deliveryCount + this.groupDeliveryCount;
        }

        long totalBytes() {
            return this.bucketTotalBytes;
        }

        void appendDeliveryForPacket(final int localViewerId, final int slabOffset, final int framedLen) {
            if (localViewerId < 0 || localViewerId >= this.viewerCount) {
                throw new IllegalStateException(
                    "EventLoopBucket localViewerId out of bounds: id=" + localViewerId + ", viewerCount=" + this.viewerCount
                );
            }
            if (this.currentPacketOffset != slabOffset) {
                if (this.packetCount > 0) {
                    this.packetViewerEnd[this.packetCount - 1] = this.deliveryCount;
                }
                final int pIdx = this.packetCount;
                if (pIdx >= this.packetOffsets.length) {
                    final int next = this.packetOffsets.length << 1;
                    this.packetOffsets = Arrays.copyOf(this.packetOffsets, next);
                    this.packetLengths = Arrays.copyOf(this.packetLengths, next);
                    this.packetViewerEnd = Arrays.copyOf(this.packetViewerEnd, next);
                }
                this.packetOffsets[pIdx] = slabOffset;
                this.packetLengths[pIdx] = framedLen;
                this.packetViewerEnd[pIdx] = this.deliveryCount;
                this.packetCount = pIdx + 1;
                this.currentPacketOffset = slabOffset;
            }
            if (this.deliveryCount >= this.viewerIds.length) {
                this.viewerIds = Arrays.copyOf(this.viewerIds, this.viewerIds.length << 1);
            }
            this.viewerIds[this.deliveryCount++] = localViewerId;
            this.viewerTotalBytes[localViewerId] += framedLen;
            this.bucketTotalBytes += framedLen;
        }

        void finishCurrentPacket() {
            if (this.packetCount > 0) {
                this.packetViewerEnd[this.packetCount - 1] = this.deliveryCount;
            }
        }

        @Nullable EventLoopBroadcastWave snapshotAndReset(final byte @Nullable [] immutableSlab) {
            final int vCount = this.viewerCount;
            final int pCount = this.packetCount;
            final int dCount = this.deliveryCount;
            final int gCount = this.groupCount;
            final int gpCount = this.groupPacketCount;
            if (pCount > 0) {
                this.packetViewerEnd[pCount - 1] = dCount;
            }
            EventLoopBroadcastWave wave = null;
            if (immutableSlab != null && vCount > 0 && ((pCount > 0 && dCount > 0) || gpCount > 0)) {
                wave = new EventLoopBroadcastWave(
                    immutableSlab,
                    Arrays.copyOf(this.channels, vCount),
                    Arrays.copyOf(this.writeCtxs, vCount),
                    this.hasBatchEncryptViewer ? Arrays.copyOf(this.encryptCtxs, vCount) : null,
                    Arrays.copyOf(this.viewerTotalBytes, vCount),
                    pCount > 0 ? Arrays.copyOf(this.packetOffsets, pCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    pCount > 0 ? Arrays.copyOf(this.packetLengths, pCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    pCount > 0 ? Arrays.copyOf(this.packetViewerEnd, pCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    dCount > 0 ? Arrays.copyOf(this.viewerIds, dCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    gpCount > 0 ? Arrays.copyOf(this.groupMembers, gCount) : EventLoopBroadcastWave.EMPTY_INT_MATRIX,
                    gpCount > 0 ? Arrays.copyOf(this.groupTotalBytes, gCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    gpCount > 0 ? Arrays.copyOf(this.viewerExcludedBytes, vCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    gpCount > 0 ? Arrays.copyOf(this.groupPacketGroup, gpCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    gpCount > 0 ? Arrays.copyOf(this.groupPacketOffsets, gpCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    gpCount > 0 ? Arrays.copyOf(this.groupPacketLengths, gpCount) : EventLoopBroadcastWave.EMPTY_INTS,
                    gpCount > 0 ? Arrays.copyOf(this.groupPacketExclude, gpCount) : EventLoopBroadcastWave.EMPTY_INTS
                );
            }
            // Credit exact per-viewer total outbound broadcast bytes into ChannelBroadcastState
            // strictly on the owning region TickThread (goldleaf-ADR-063, F-001).
            for (int i = 0; i < vCount; i++) {
                final ChannelBroadcastState st = this.viewerStates[i];
                if (st != null) {
                    final int netIndividual = this.viewerTotalBytes[i] - this.viewerExcludedBytes[i];
                    if (netIndividual > 0) {
                        st.accumulatedBroadcastBytes += netIndividual;
                    }
                }
            }
            for (int g = 0; g < gCount; g++) {
                final int gBytes = this.groupTotalBytes[g];
                final int[] members = this.groupMembers[g];
                if (gBytes > 0 && members != null) {
                    for (int m = 0; m < members.length; m++) {
                        final int memberId = members[m];
                        if (memberId >= 0 && memberId < vCount) {
                            final ChannelBroadcastState st = this.viewerStates[memberId];
                            if (st != null) {
                                st.accumulatedBroadcastBytes += gBytes;
                            }
                        }
                    }
                }
            }
            for (int i = 0; i < vCount; i++) {
                this.channels[i] = null;
                this.viewerStates[i] = null;
                this.writeCtxs[i] = null;
                this.encryptCtxs[i] = null;
            }
            this.hasBatchEncryptViewer = false;
            for (int i = 0; i < gCount; i++) {
                this.groupMembers[i] = null;
            }
            this.viewerCount = 0;
            this.packetCount = 0;
            this.deliveryCount = 0;
            this.currentPacketOffset = -1;
            this.groupCount = 0;
            this.groupPacketCount = 0;
            this.groupDeliveryCount = 0L;
            this.bucketTotalBytes = 0L;
            if (this.viewerIds.length > MAX_RETAINED_DELIVERY_IDS) {
                this.viewerIds = new int[256];
            }
            if (this.groupPacketOffsets.length > MAX_RETAINED_SCRATCH_CAPACITY) {
                this.groupPacketGroup = new int[64];
                this.groupPacketOffsets = new int[64];
                this.groupPacketLengths = new int[64];
                this.groupPacketExclude = new int[64];
            }
            return wave;
        }
    }

    private static final class TrackerBatchState {
        int depth;
        long batchEpoch;
        long refreshedPlayersEpoch = Long.MIN_VALUE;
        ChannelHandlerContext[] touchedContexts = new ChannelHandlerContext[64];
        int touchedCount;
        long tickBroadcastDeliveries;
        long tickBroadcastBytes;
        ServerPlayerConnection[] viewerScratch = new ServerPlayerConnection[64];
        Channel[] channelScratch = new Channel[64];
        ChannelBroadcastState[] stateScratch = new ChannelBroadcastState[64];
        ServerPlayerConnection[] ring2ViewerScratch = new ServerPlayerConnection[64];
        Channel[] ring2ChannelScratch = new Channel[64];
        ChannelBroadcastState[] ring2StateScratch = new ChannelBroadcastState[64];
        long[] groupPackedScratch = new long[64];
        java.util.UUID[] fanOutUuidScratch = new java.util.UUID[64];
        final QuicksilverEntityFanOutSender.TickBatch entityFanOutBatch =
            new QuicksilverEntityFanOutSender.TickBatch(QuicksilverEntityFanOutSender.global());
        final DictEntityWaveCodec.TickWaveBuilder dictWaveBatch = new DictEntityWaveCodec.TickWaveBuilder();
        NearbyPlayers.@Nullable TrackedChunk lastDictChunk;
        boolean lastDictChunkEligible;
        @Nullable BroadcastLodController activeLod;
        long activeGameTime;
        boolean hasAnyPerClientThrottledViewer;

        byte[] framedSlab = new byte[INITIAL_SLAB_CAPACITY];
        int framedSlabLen;

        EventLoop[] eventLoops = new EventLoop[8];
        EventLoopBucket[] buckets = new EventLoopBucket[8];
        int bucketCount;

        NearbyPlayers.@Nullable TrackedChunk lastGroupChunk;
        @Nullable WaveViewerGroup lastGroup;
        NearbyPlayers.@Nullable TrackedChunk[] chunkGroupKeys = new NearbyPlayers.TrackedChunk[32];
        @Nullable WaveViewerGroup[] chunkGroupValues = new WaveViewerGroup[32];
        int chunkGroupCount;
        @Nullable WaveViewerGroup[] uniqueGroups = new WaveViewerGroup[16];
        int uniqueGroupCount;

        NearbyPlayers.@Nullable TrackedChunk lastFanOutChunk;
        @Nullable ChunkProxyFanOutGroup lastFanOutGroup;
        NearbyPlayers.@Nullable TrackedChunk[] fanOutChunkKeys = new NearbyPlayers.TrackedChunk[32];
        @Nullable ChunkProxyFanOutGroup[] fanOutChunkValues = new ChunkProxyFanOutGroup[32];
        int fanOutChunkCount;

        // GoldLeaf - O(N) per-tick dense-slot broadcast SoA table (ADR-009, ADR-051)
        private static final int MAX_DENSE_BROADCAST_SLOT = 65536;
        int denseTableCount;
        int lastTrackerRegionPlayers;
        int denseTableMaxSlot = -1;
        long denseTableGlobalEpoch = Long.MIN_VALUE;
        ServerPlayerConnection[] denseViewers = new ServerPlayerConnection[64];
        Channel[] denseEligibleChannels = new Channel[64];
        ChannelBroadcastState[] denseEligibleStates = new ChannelBroadcastState[64];
        double[] densePlayerX = new double[64];
        double[] densePlayerZ = new double[64];
        long[] densePresentBits = new long[2];

        // GoldLeaf - Region-local parallel broadcast deferral & isolated worker slices (ADR-039, ADR-009, DSN-2)
        private static final int MAX_PARALLEL_SLICES = 8;
        private static final int MIN_DEFERRED_JOBS_FOR_PARALLEL = 32;
        private static final int INITIAL_WAVE_TABLE_CAPACITY = 128;
        private static final int MAX_RETAINED_WAVE_TABLE_CAPACITY = 2048;
        boolean parallelDeferEnabled;
        boolean workerSliceMode;
        @Nullable ChannelBroadcastState[] waveKeys = new ChannelBroadcastState[INITIAL_WAVE_TABLE_CAPACITY];
        long[] waveValues = new long[INITIAL_WAVE_TABLE_CAPACITY];
        int waveSize;
        ServerPlayerConnection[] fallbackViewers = new ServerPlayerConnection[16];
        @SuppressWarnings("unchecked")
        Packet<? super ClientGamePacketListener>[] fallbackPackets = new Packet[16];
        int fallbackCount;

        int deferredJobCount;
        Entity[] deferredEntities = new Entity[128];
        ChunkMap.VersionedSeenBySet[] deferredSeenBys = new ChunkMap.VersionedSeenBySet[128];
        int[] deferredViewerCounts = new int[128];
        @SuppressWarnings("unchecked")
        Packet<? super ClientGamePacketListener>[] deferredPackets = new Packet[128];
        byte[] deferredPktKinds = new byte[128];
        boolean[] deferredUseLod = new boolean[128];
        TrackerBatchState @Nullable [] parallelSlices;

        long findWaveViewer(final ChannelBroadcastState st) {
            if (this.waveSize == 0) {
                return -1L;
            }
            final ChannelBroadcastState[] keys = this.waveKeys;
            final int mask = keys.length - 1;
            int idx = st.stateHash & mask;
            while (true) {
                final ChannelBroadcastState k = keys[idx];
                if (k == st) {
                    return this.waveValues[idx];
                }
                if (k == null) {
                    return -1L;
                }
                idx = (idx + 1) & mask;
            }
        }

        long getOrRegisterWaveViewer(
            final ChannelBroadcastState st,
            final Channel ch,
            final ChannelHandlerContext prependerCtx,
            final @Nullable ChannelHandlerContext batchEncryptCtx
        ) {
            final ChannelBroadcastState[] keys = this.waveKeys;
            final int mask = keys.length - 1;
            int idx = st.stateHash & mask;
            while (true) {
                final ChannelBroadcastState k = keys[idx];
                if (k == st) {
                    return this.waveValues[idx];
                }
                if (k == null) {
                    final int slot = this.getOrCreateEventLoopSlot(ch.eventLoop());
                    final int localId = this.buckets[slot].registerViewer(st, ch, prependerCtx, batchEncryptCtx);
                    final long packed = (((long) slot) << 32) | (localId & 0xFFFFFFFFL);
                    keys[idx] = st;
                    this.waveValues[idx] = packed;
                    if (++this.waveSize * 2 >= keys.length) {
                        this.rehashWaveTable();
                    }
                    return packed;
                }
                idx = (idx + 1) & mask;
            }
        }

        private void rehashWaveTable() {
            final ChannelBroadcastState[] oldKeys = this.waveKeys;
            final long[] oldVals = this.waveValues;
            final int newCap = oldKeys.length << 1;
            final int newMask = newCap - 1;
            final ChannelBroadcastState[] newKeys = new ChannelBroadcastState[newCap];
            final long[] newVals = new long[newCap];
            for (int i = 0; i < oldKeys.length; i++) {
                final ChannelBroadcastState k = oldKeys[i];
                if (k != null) {
                    int idx = k.stateHash & newMask;
                    while (newKeys[idx] != null) {
                        idx = (idx + 1) & newMask;
                    }
                    newKeys[idx] = k;
                    newVals[idx] = oldVals[i];
                }
            }
            this.waveKeys = newKeys;
            this.waveValues = newVals;
        }

        void clearWaveTable() {
            if (this.waveSize > 0) {
                if (this.waveKeys.length > MAX_RETAINED_WAVE_TABLE_CAPACITY) {
                    this.waveKeys = new ChannelBroadcastState[INITIAL_WAVE_TABLE_CAPACITY];
                    this.waveValues = new long[INITIAL_WAVE_TABLE_CAPACITY];
                } else {
                    Arrays.fill(this.waveKeys, null);
                }
                this.waveSize = 0;
            }
        }

        void recordDeferredFallback(
            final @Nullable ServerPlayerConnection viewer,
            final @Nullable Packet<? super ClientGamePacketListener> packet
        ) {
            if (viewer == null || packet == null) {
                return;
            }
            if (this.fallbackCount >= this.fallbackViewers.length) {
                final int next = this.fallbackViewers.length << 1;
                this.fallbackViewers = Arrays.copyOf(this.fallbackViewers, next);
                this.fallbackPackets = Arrays.copyOf(this.fallbackPackets, next);
            }
            this.fallbackViewers[this.fallbackCount] = viewer;
            this.fallbackPackets[this.fallbackCount] = packet;
            this.fallbackCount++;
        }

        void clearDeferredFallbacks() {
            if (this.fallbackCount > 0) {
                Arrays.fill(this.fallbackViewers, 0, this.fallbackCount, null);
                Arrays.fill(this.fallbackPackets, 0, this.fallbackCount, null);
                this.fallbackCount = 0;
            }
        }

        void enqueueDeferredJob(
            final Entity entity,
            final ChunkMap.VersionedSeenBySet seenBy,
            final int viewerCount,
            final Packet<? super ClientGamePacketListener> packet,
            final byte pktKind,
            final boolean useLod
        ) {
            final int idx = this.deferredJobCount;
            if (idx >= this.deferredEntities.length) {
                final int next = this.deferredEntities.length << 1;
                this.deferredEntities = Arrays.copyOf(this.deferredEntities, next);
                this.deferredSeenBys = Arrays.copyOf(this.deferredSeenBys, next);
                this.deferredViewerCounts = Arrays.copyOf(this.deferredViewerCounts, next);
                this.deferredPackets = Arrays.copyOf(this.deferredPackets, next);
                this.deferredPktKinds = Arrays.copyOf(this.deferredPktKinds, next);
                this.deferredUseLod = Arrays.copyOf(this.deferredUseLod, next);
            }
            this.deferredEntities[idx] = entity;
            this.deferredSeenBys[idx] = seenBy;
            this.deferredViewerCounts[idx] = viewerCount;
            this.deferredPackets[idx] = packet;
            this.deferredPktKinds[idx] = pktKind;
            this.deferredUseLod[idx] = useLod;
            this.deferredJobCount = idx + 1;
        }

        void clearDeferredJobs() {
            final int count = this.deferredJobCount;
            if (count > 0) {
                Arrays.fill(this.deferredEntities, 0, count, null);
                Arrays.fill(this.deferredSeenBys, 0, count, null);
                Arrays.fill(this.deferredPackets, 0, count, null);
                this.deferredJobCount = 0;
            }
        }

        TrackerBatchState[] ensureParallelSlices(final int count) {
            if (this.parallelSlices == null) {
                this.parallelSlices = new TrackerBatchState[MAX_PARALLEL_SLICES];
            }
            for (int i = 0; i < count; i++) {
                if (this.parallelSlices[i] == null) {
                    final TrackerBatchState s = new TrackerBatchState();
                    s.workerSliceMode = true;
                    this.parallelSlices[i] = s;
                }
            }
            return this.parallelSlices;
        }

        void bindReadOnlyDenseTableFrom(final TrackerBatchState parent) {
            this.workerSliceMode = true;
            this.depth = 1;
            this.batchEpoch = parent.batchEpoch;
            this.refreshedPlayersEpoch = parent.refreshedPlayersEpoch;
            this.activeLod = parent.activeLod;
            this.activeGameTime = parent.activeGameTime;
            this.denseTableCount = parent.denseTableCount;
            this.denseTableMaxSlot = parent.denseTableMaxSlot;
            this.denseTableGlobalEpoch = parent.denseTableGlobalEpoch;
            this.denseViewers = parent.denseViewers;
            this.denseEligibleChannels = parent.denseEligibleChannels;
            this.denseEligibleStates = parent.denseEligibleStates;
            this.densePlayerX = parent.densePlayerX;
            this.densePlayerZ = parent.densePlayerZ;
            this.densePresentBits = parent.densePresentBits;
            this.framedSlabLen = 0;
            this.bucketCount = 0;
            this.touchedCount = 0;
            this.fallbackCount = 0;
            this.clearWaveTable();
        }

        void unbindWorkerSlice() {
            this.activeLod = null;
            this.denseTableCount = 0;
            this.denseTableMaxSlot = -1;
            this.denseTableGlobalEpoch = Long.MIN_VALUE;
            this.denseViewers = null;
            this.denseEligibleChannels = null;
            this.denseEligibleStates = null;
            this.densePlayerX = null;
            this.densePlayerZ = null;
            this.densePresentBits = null;
            this.clearDeferredFallbacks();
            this.clearWaveTable();
            final int bCount = this.bucketCount;
            for (int i = 0; i < bCount; i++) {
                this.eventLoops[i] = null;
                if (this.buckets[i] != null) {
                    this.buckets[i].snapshotAndReset(null);
                }
            }
            this.bucketCount = 0;
            this.framedSlabLen = 0;
            this.depth = 0;
        }

        void ensureDenseSlotCapacity(final int slot) {
            if (slot >= this.denseViewers.length) {
                final int next = Math.min(
                    MAX_DENSE_BROADCAST_SLOT,
                    Math.max(slot + 1, this.denseViewers.length << 1)
                );
                this.denseViewers = Arrays.copyOf(this.denseViewers, next);
                this.denseEligibleChannels = Arrays.copyOf(this.denseEligibleChannels, next);
                this.denseEligibleStates = Arrays.copyOf(this.denseEligibleStates, next);
                this.densePlayerX = Arrays.copyOf(this.densePlayerX, next);
                this.densePlayerZ = Arrays.copyOf(this.densePlayerZ, next);
            }
            final int word = slot >>> 6;
            if (word >= this.densePresentBits.length) {
                final int nextWords = Math.max(word + 1, this.densePresentBits.length << 1);
                this.densePresentBits = Arrays.copyOf(this.densePresentBits, nextWords);
            }
        }

        void clearDenseTable() {
            final int maxSlot = this.denseTableMaxSlot;
            if (maxSlot >= 0) {
                final int limit = Math.min(maxSlot + 1, this.denseViewers.length);
                Arrays.fill(this.denseViewers, 0, limit, null);
                Arrays.fill(this.denseEligibleChannels, 0, limit, null);
                Arrays.fill(this.denseEligibleStates, 0, limit, null);
                final int words = Math.min((maxSlot >>> 6) + 1, this.densePresentBits.length);
                Arrays.fill(this.densePresentBits, 0, words, 0L);
            }
            this.denseTableCount = 0;
            this.denseTableMaxSlot = -1;
            this.denseTableGlobalEpoch = Long.MIN_VALUE;
        }

        NearbyPlayers.@Nullable TrackedChunk lastLodChunk;
        boolean lastLodCombatPinned;
        @Nullable ChunkLodPartition lastLodPartition;
        NearbyPlayers.@Nullable TrackedChunk[] lodChunkKeys = new NearbyPlayers.TrackedChunk[32];
        boolean[] lodChunkCombatFlags = new boolean[32];
        @Nullable ChunkLodPartition[] lodChunkValues = new ChunkLodPartition[32];
        int lodChunkCount;

        final Deflater deflater = new Deflater();
        byte[] deflateInScratch = new byte[INITIAL_SCRATCH_CAPACITY];
        byte[] deflateOutScratch = new byte[INITIAL_SCRATCH_CAPACITY];
        ByteBuf serializeScratch = Unpooled.buffer(256);

        @Nullable WaveViewerGroup findGroupForChunk(final NearbyPlayers.TrackedChunk chunk) {
            if (this.lastGroupChunk == chunk) {
                return this.lastGroup;
            }
            for (int i = 0; i < this.chunkGroupCount; i++) {
                if (this.chunkGroupKeys[i] == chunk) {
                    final WaveViewerGroup g = this.chunkGroupValues[i];
                    this.lastGroupChunk = chunk;
                    this.lastGroup = g;
                    return g;
                }
            }
            return null;
        }

        void mapChunkToGroup(final NearbyPlayers.TrackedChunk chunk, final WaveViewerGroup group) {
            final int idx = this.chunkGroupCount;
            if (idx >= this.chunkGroupKeys.length) {
                final int next = this.chunkGroupKeys.length << 1;
                this.chunkGroupKeys = Arrays.copyOf(this.chunkGroupKeys, next);
                this.chunkGroupValues = Arrays.copyOf(this.chunkGroupValues, next);
            }
            this.chunkGroupKeys[idx] = chunk;
            this.chunkGroupValues[idx] = group;
            this.chunkGroupCount = idx + 1;
            this.lastGroupChunk = chunk;
            this.lastGroup = group;
        }

        void recordUniqueGroup(final WaveViewerGroup group) {
            final int idx = this.uniqueGroupCount;
            if (idx >= this.uniqueGroups.length) {
                this.uniqueGroups = Arrays.copyOf(this.uniqueGroups, this.uniqueGroups.length << 1);
            }
            this.uniqueGroups[idx] = group;
            this.uniqueGroupCount = idx + 1;
        }

        @Nullable ChunkProxyFanOutGroup findFanOutGroupForChunk(final NearbyPlayers.TrackedChunk chunk) {
            if (this.lastFanOutChunk == chunk) {
                return this.lastFanOutGroup;
            }
            for (int i = 0; i < this.fanOutChunkCount; i++) {
                if (this.fanOutChunkKeys[i] == chunk) {
                    final ChunkProxyFanOutGroup g = this.fanOutChunkValues[i];
                    this.lastFanOutChunk = chunk;
                    this.lastFanOutGroup = g;
                    return g;
                }
            }
            return null;
        }

        void mapChunkToFanOutGroup(final NearbyPlayers.TrackedChunk chunk, final ChunkProxyFanOutGroup group) {
            final int idx = this.fanOutChunkCount;
            if (idx >= this.fanOutChunkKeys.length) {
                final int next = this.fanOutChunkKeys.length << 1;
                this.fanOutChunkKeys = Arrays.copyOf(this.fanOutChunkKeys, next);
                this.fanOutChunkValues = Arrays.copyOf(this.fanOutChunkValues, next);
            }
            this.fanOutChunkKeys[idx] = chunk;
            this.fanOutChunkValues[idx] = group;
            this.fanOutChunkCount = idx + 1;
            this.lastFanOutChunk = chunk;
            this.lastFanOutGroup = group;
        }

        @Nullable ChunkLodPartition findLodPartitionForChunk(
            final NearbyPlayers.TrackedChunk chunk,
            final boolean combatPinned
        ) {
            if (this.lastLodChunk == chunk && this.lastLodCombatPinned == combatPinned) {
                return this.lastLodPartition;
            }
            for (int i = 0; i < this.lodChunkCount; i++) {
                if (this.lodChunkKeys[i] == chunk && this.lodChunkCombatFlags[i] == combatPinned) {
                    final ChunkLodPartition p = this.lodChunkValues[i];
                    this.lastLodChunk = chunk;
                    this.lastLodCombatPinned = combatPinned;
                    this.lastLodPartition = p;
                    return p;
                }
            }
            return null;
        }

        void mapChunkToLodPartition(
            final NearbyPlayers.TrackedChunk chunk,
            final boolean combatPinned,
            final ChunkLodPartition partition
        ) {
            final int idx = this.lodChunkCount;
            if (idx >= this.lodChunkKeys.length) {
                final int next = this.lodChunkKeys.length << 1;
                this.lodChunkKeys = Arrays.copyOf(this.lodChunkKeys, next);
                this.lodChunkCombatFlags = Arrays.copyOf(this.lodChunkCombatFlags, next);
                this.lodChunkValues = Arrays.copyOf(this.lodChunkValues, next);
            }
            this.lodChunkKeys[idx] = chunk;
            this.lodChunkCombatFlags[idx] = combatPinned;
            this.lodChunkValues[idx] = partition;
            this.lodChunkCount = idx + 1;
            this.lastLodChunk = chunk;
            this.lastLodCombatPinned = combatPinned;
            this.lastLodPartition = partition;
        }

        void clearGroups() {
            this.lastGroupChunk = null;
            this.lastGroup = null;
            for (int i = 0; i < this.chunkGroupCount; i++) {
                this.chunkGroupKeys[i] = null;
                this.chunkGroupValues[i] = null;
            }
            this.chunkGroupCount = 0;
            this.lastLodChunk = null;
            this.lastLodCombatPinned = false;
            this.lastLodPartition = null;
            for (int i = 0; i < this.lodChunkCount; i++) {
                final ChunkLodPartition p = this.lodChunkValues[i];
                if (p != null) {
                    p.clearRefs();
                    this.lodChunkValues[i] = null;
                }
                this.lodChunkKeys[i] = null;
                this.lodChunkCombatFlags[i] = false;
            }
            this.lodChunkCount = 0;
            for (int i = 0; i < this.uniqueGroupCount; i++) {
                final WaveViewerGroup g = this.uniqueGroups[i];
                if (g != null) {
                    g.clearRefs();
                    this.uniqueGroups[i] = null;
                }
            }
            this.uniqueGroupCount = 0;
            this.lastFanOutChunk = null;
            this.lastFanOutGroup = null;
            this.lastDictChunk = null;
            this.lastDictChunkEligible = false;
            for (int i = 0; i < this.fanOutChunkCount; i++) {
                this.fanOutChunkKeys[i] = null;
                this.fanOutChunkValues[i] = null;
            }
            this.fanOutChunkCount = 0;
            this.clearDenseTable();
        }

        void recordTouched(final ChannelHandlerContext ctx) {
            if (this.touchedCount >= this.touchedContexts.length) {
                this.touchedContexts = Arrays.copyOf(this.touchedContexts, this.touchedContexts.length << 1);
            }
            this.touchedContexts[this.touchedCount++] = ctx;
        }

        void ensureViewerCapacity(final int needed) {
            if (needed > this.viewerScratch.length) {
                final int next = Math.max(needed, this.viewerScratch.length << 1);
                this.viewerScratch = new ServerPlayerConnection[next];
                this.channelScratch = new Channel[next];
                this.stateScratch = new ChannelBroadcastState[next];
                this.ring2ViewerScratch = new ServerPlayerConnection[next];
                this.ring2ChannelScratch = new Channel[next];
                this.ring2StateScratch = new ChannelBroadcastState[next];
                this.groupPackedScratch = new long[next];
                this.fanOutUuidScratch = new java.util.UUID[next];
            }
        }

        void ensureFramedSlabCapacity(final int needed) {
            if (needed > this.framedSlab.length) {
                int next = this.framedSlab.length;
                while (next < needed) {
                    next <<= 1;
                }
                this.framedSlab = Arrays.copyOf(this.framedSlab, next);
            }
        }

        byte[] ensureDeflateInCapacity(final int needed) {
            if (needed > this.deflateInScratch.length) {
                int next = this.deflateInScratch.length;
                while (next < needed) {
                    next <<= 1;
                }
                this.deflateInScratch = new byte[next];
            }
            return this.deflateInScratch;
        }

        byte[] ensureDeflateOutCapacity(final int needed) {
            if (needed > this.deflateOutScratch.length) {
                int next = this.deflateOutScratch.length;
                while (next < needed) {
                    next <<= 1;
                }
                this.deflateOutScratch = Arrays.copyOf(this.deflateOutScratch, next);
            }
            return this.deflateOutScratch;
        }

        int getOrCreateEventLoopSlot(final EventLoop loop) {
            for (int i = 0; i < this.bucketCount; i++) {
                if (this.eventLoops[i] == loop) {
                    return i;
                }
            }
            final int slot = this.bucketCount;
            if (slot >= this.eventLoops.length) {
                final int next = this.eventLoops.length << 1;
                this.eventLoops = Arrays.copyOf(this.eventLoops, next);
                this.buckets = Arrays.copyOf(this.buckets, next);
            }
            this.eventLoops[slot] = loop;
            if (this.buckets[slot] == null) {
                this.buckets[slot] = new EventLoopBucket();
            }
            this.bucketCount = slot + 1;
            return slot;
        }

        void trimOversizedScratch() {
            if (this.framedSlab.length > MAX_RETAINED_SLAB_CAPACITY) {
                this.framedSlab = new byte[INITIAL_SLAB_CAPACITY];
            }
            if (this.deflateInScratch.length > MAX_RETAINED_SCRATCH_CAPACITY) {
                this.deflateInScratch = new byte[INITIAL_SCRATCH_CAPACITY];
            }
            if (this.deflateOutScratch.length > MAX_RETAINED_SCRATCH_CAPACITY) {
                this.deflateOutScratch = new byte[INITIAL_SCRATCH_CAPACITY];
            }
            if (this.serializeScratch.capacity() > MAX_RETAINED_SCRATCH_CAPACITY) {
                this.serializeScratch = Unpooled.buffer(256);
            }
        }
    }

    /**
     * Predicate returning {@code true} if a viewer connection has a per-player packet listener /
     * interceptor (e.g., ProtocolLib, PacketEvents, or custom Netty handler) that requires
     * standard per-player packet delivery instead of shared-buffer broadcast.
     */
    @FunctionalInterface
    public interface ConnectionInterceptorGuard<C> {
        boolean hasPerPlayerInterceptor(C connection);
    }

    /**
     * Consumer receiving a retained {@link ByteBuf} slice for a single viewer. The consumer owns
     * the slice's reference count and must release it after writing/flushing (or on error).
     */
    @FunctionalInterface
    public interface RetainedSliceSink<C> {
        void writeRetainedSlice(C connection, ByteBuf retainedSlice);
    }

    /**
     * Fallback sender used for intercepted viewers or when shared encoding declines/fails.
     */
    @FunctionalInterface
    public interface PerPlayerFallback<C, P> {
        void sendPerPlayer(C connection, P packet);
    }

    public record BroadcastResult(
        boolean usedSharedBuffer,
        int sharedDeliveredCount,
        int fallbackDeliveredCount
    ) {
    }

    private final ConnectionInterceptorGuard<ServerPlayerConnection> interceptorGuard;
    private final @Nullable Function<Packet<? super ClientGamePacketListener>, @Nullable ByteBuf> packetSerializer;
    private final @Nullable RetainedSliceSink<ServerPlayerConnection> sliceSink;
    private final @Nullable AtomicReference<ProtocolInfo<ClientGamePacketListener>> cachedPlayProtocol;
    private final boolean useDefaultChannelFastPath;
    private final AtomicLong sharedBroadcastCount = new AtomicLong();
    private final AtomicLong fallbackCount = new AtomicLong();

    public SharedBroadcastPacketEncoder() {
        this(SharedBroadcastPacketEncoder::defaultHasPerPlayerInterceptor, null, null, null, false);
    }

    /**
     * Creates the production Layer 2 encoder wired to Minecraft's {@code PLAY} clientbound codec
     * and Netty's {@code prepender}/{@code encoder} pipeline contexts ({@code goldleaf-ADR-009} §1.2).
     *
     * <p>Fails closed to {@code encoderCtx} or per-player fallback whenever the server registry
     * is unavailable, a viewer has a custom Netty interceptor, an unknown handler sits between
     * {@code prepender} and {@code encoder}, or the {@code encoder} handler is absent
     * ({@code S-002}, {@code S-004}).</p>
     */
    public static SharedBroadcastPacketEncoder createDefault() {
        final AtomicReference<ProtocolInfo<ClientGamePacketListener>> cachedProtocol =
            new AtomicReference<>();
        return new SharedBroadcastPacketEncoder(
            SharedBroadcastPacketEncoder::defaultHasPerPlayerInterceptor,
            packet -> serializePlayPacket(cachedProtocol, packet),
            SharedBroadcastPacketEncoder::writeSliceBeforeEncoder,
            cachedProtocol,
            true
        );
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private static @Nullable ProtocolInfo<ClientGamePacketListener> resolvePlayProtocol(
        final AtomicReference<ProtocolInfo<ClientGamePacketListener>> cachedProtocol
    ) {
        ProtocolInfo<ClientGamePacketListener> protocol = cachedProtocol.get();
        if (protocol == null) {
            final net.minecraft.server.MinecraftServer server = net.minecraft.server.MinecraftServer.getServer();
            if (server == null) {
                return null;
            }
            protocol = net.minecraft.network.protocol.game.GameProtocols.CLIENTBOUND_TEMPLATE.bind(
                net.minecraft.network.RegistryFriendlyByteBuf.decorator(server.registryAccess())
            );
            cachedProtocol.compareAndSet(null, protocol);
        }
        return protocol;
    }

    // resolvePlayProtocol() returns null in headless unit tests when MinecraftServer.getServer() == null.
    @SuppressWarnings("java:S2583")
    private static @Nullable ByteBuf serializePlayPacket(
        final AtomicReference<ProtocolInfo<ClientGamePacketListener>> cachedProtocol,
        final Packet<? super ClientGamePacketListener> packet
    ) {
        final ProtocolInfo<ClientGamePacketListener> protocol = resolvePlayProtocol(cachedProtocol);
        if (protocol == null) {
            return null;
        }
        final ByteBuf buf = ByteBufAllocator.DEFAULT.ioBuffer();
        try {
            protocol.codec().encode(buf, packet);
            return buf;
        } catch (final Throwable t) {
            ReferenceCountUtil.safeRelease(buf);
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("SharedBroadcastPacketEncoder failed to serialize {}; falling back per-player", packet.getClass().getSimpleName(), t);
            return null;
        }
    }

    // resolvePlayProtocol() returns null in headless unit tests when MinecraftServer.getServer() == null.
    @SuppressWarnings("java:S2583")
    private static boolean serializePlayPacketIntoScratch(
        final AtomicReference<ProtocolInfo<ClientGamePacketListener>> cachedProtocol,
        final Packet<? super ClientGamePacketListener> packet,
        final ByteBuf scratch
    ) {
        final ProtocolInfo<ClientGamePacketListener> protocol = resolvePlayProtocol(cachedProtocol);
        if (protocol == null) {
            return false;
        }
        scratch.clear();
        try {
            protocol.codec().encode(scratch, packet);
            return true;
        } catch (final Throwable t) {
            scratch.clear();
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("SharedBroadcastPacketEncoder failed to serialize {}; falling back per-player", packet.getClass().getSimpleName(), t);
            return false;
        }
    }

    private static int writeVarInt(final byte[] dst, int pos, int value) {
        if ((value & (0xFFFFFFFF << 7)) == 0) {
            dst[pos++] = (byte) value;
            return pos;
        }
        if ((value & (0xFFFFFFFF << 14)) == 0) {
            dst[pos++] = (byte) ((value & 0x7F) | 0x80);
            dst[pos++] = (byte) (value >>> 7);
            return pos;
        }
        while ((value & -128) != 0) {
            dst[pos++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        dst[pos++] = (byte) value;
        return pos;
    }

    /**
     * Pre-frames an encoded Minecraft {@code PLAY} packet payload directly into {@code batch.framedSlab},
     * matching {@code CompressionEncoder -> Varint21LengthFieldPrepender} byte-for-byte ({@code S-001}).
     *
     * <p>Returns the number of framed bytes appended to {@code batch.framedSlab}, or {@code -1}
     * (leaving {@code batch.framedSlabLen} unchanged) when the payload exceeds Minecraft's frame
     * bounds ({@code > 8,388,608} bytes or VarInt length {@code > 3} bytes, {@code S-004}).</p>
     */
    private static int frameWirePacketIntoBatch(
        final ByteBuf payload,
        final int compressionThreshold,
        final TrackerBatchState batch
    ) {
        final int payloadLen = payload.readableBytes();
        if (payloadLen < 0
            || payloadLen > MAX_UNCOMPRESSED_PACKET_BYTES
            || compressionThreshold <= INELIGIBLE_COMPRESSION_THRESHOLD) {
            return -1;
        }
        final int readerIdx = payload.readerIndex();
        final int base = batch.framedSlabLen;

        if (compressionThreshold < 0) {
            // Compression disabled: [VarInt(payloadLen)][payload]
            final int headerLen = VarInt.getByteSize(payloadLen);
            if (headerLen > MAX_VARINT21_BYTES) {
                return -1;
            }
            final int totalLen = headerLen + payloadLen;
            batch.ensureFramedSlabCapacity(base + totalLen);
            final int pos = writeVarInt(batch.framedSlab, base, payloadLen);
            payload.getBytes(readerIdx, batch.framedSlab, pos, payloadLen);
            batch.framedSlabLen = base + totalLen;
            return totalLen;
        }

        if (payloadLen < compressionThreshold) {
            // Compression enabled, below threshold: [VarInt(1 + payloadLen)][0x00][payload]
            final int bodyLen = 1 + payloadLen;
            final int headerLen = VarInt.getByteSize(bodyLen);
            if (headerLen > MAX_VARINT21_BYTES) {
                return -1;
            }
            final int totalLen = headerLen + bodyLen;
            batch.ensureFramedSlabCapacity(base + totalLen);
            int pos = writeVarInt(batch.framedSlab, base, bodyLen);
            batch.framedSlab[pos++] = 0;
            payload.getBytes(readerIdx, batch.framedSlab, pos, payloadLen);
            batch.framedSlabLen = base + totalLen;
            return totalLen;
        }

        // Compression enabled, at or above threshold: [VarInt(bodyLen)][VarInt(payloadLen)][zlibBytes]
        final byte[] inputArr;
        final int inputOff;
        if (payload.hasArray()) {
            inputArr = payload.array();
            inputOff = payload.arrayOffset() + readerIdx;
        } else {
            inputArr = batch.ensureDeflateInCapacity(payloadLen);
            payload.getBytes(readerIdx, inputArr, 0, payloadLen);
            inputOff = 0;
        }

        final Deflater deflater = batch.deflater;
        int compressedLen = 0;
        byte[] outArr = batch.ensureDeflateOutCapacity(Math.max(256, payloadLen + 64));
        try {
            deflater.setInput(inputArr, inputOff, payloadLen);
            deflater.finish();
            while (!deflater.finished()) {
                if (compressedLen == outArr.length) {
                    outArr = batch.ensureDeflateOutCapacity(outArr.length << 1);
                }
                final int written = deflater.deflate(outArr, compressedLen, outArr.length - compressedLen);
                if (written == 0 && deflater.needsInput()) {
                    return -1;
                }
                compressedLen += written;
            }
        } finally {
            deflater.reset();
        }

        final int uncompVarIntLen = VarInt.getByteSize(payloadLen);
        final int bodyLen = uncompVarIntLen + compressedLen;
        final int headerLen = VarInt.getByteSize(bodyLen);
        if (headerLen > MAX_VARINT21_BYTES) {
            return -1;
        }
        final int totalLen = headerLen + bodyLen;
        batch.ensureFramedSlabCapacity(base + totalLen);
        int pos = writeVarInt(batch.framedSlab, base, bodyLen);
        pos = writeVarInt(batch.framedSlab, pos, payloadLen);
        System.arraycopy(outArr, 0, batch.framedSlab, pos, compressedLen);
        batch.framedSlabLen = base + totalLen;
        return totalLen;
    }

    /**
     * Zero-LZ wire framer for already-dense {@code GL_ENT_V2} custom payload frames
     * ({@code goldleaf-ADR-063}, {@code leafanvil-ADR-003}): emits raw {@code [VarInt(len)][payload]}
     * when compression is disabled, {@code dataLength = 0} bypass when direct-bypass is negotiated,
     * or RFC 1950/1951 stored-block Zlib ({@code Deflater.NO_COMPRESSION}, zero LZ77/Huffman CPU)
     * when {@code useStoredZlib} is true for Velocity/BungeeCord compatibility.
     */
    private static int frameZeroLzWirePacketIntoBatch(
        final ByteBuf payload,
        final int compressionThreshold,
        final boolean useStoredZlib,
        final TrackerBatchState batch
    ) {
        final int payloadLen = payload.readableBytes();
        if (payloadLen < 0
            || payloadLen > MAX_UNCOMPRESSED_PACKET_BYTES
            || compressionThreshold <= INELIGIBLE_COMPRESSION_THRESHOLD) {
            return -1;
        }
        final int readerIdx = payload.readerIndex();
        final int base = batch.framedSlabLen;

        if (compressionThreshold < 0) {
            final int headerLen = VarInt.getByteSize(payloadLen);
            if (headerLen > MAX_VARINT21_BYTES) {
                return -1;
            }
            final int totalLen = headerLen + payloadLen;
            batch.ensureFramedSlabCapacity(base + totalLen);
            final int pos = writeVarInt(batch.framedSlab, base, payloadLen);
            payload.getBytes(readerIdx, batch.framedSlab, pos, payloadLen);
            batch.framedSlabLen = base + totalLen;
            return totalLen;
        }

        if (!useStoredZlib || payloadLen < compressionThreshold) {
            // Direct zero-LZ bypass: [VarInt(1 + payloadLen)][0x00][payload]
            final int bodyLen = 1 + payloadLen;
            final int headerLen = VarInt.getByteSize(bodyLen);
            if (headerLen > MAX_VARINT21_BYTES) {
                return -1;
            }
            final int totalLen = headerLen + bodyLen;
            batch.ensureFramedSlabCapacity(base + totalLen);
            int pos = writeVarInt(batch.framedSlab, base, bodyLen);
            batch.framedSlab[pos++] = 0;
            payload.getBytes(readerIdx, batch.framedSlab, pos, payloadLen);
            batch.framedSlabLen = base + totalLen;
            return totalLen;
        }

        // Proxy-safe stored-block Zlib (Deflater.NO_COMPRESSION): zero LZ77/Huffman CPU
        final byte[] rawArr;
        final int rawOff;
        if (payload.hasArray()) {
            rawArr = payload.array();
            rawOff = payload.arrayOffset() + readerIdx;
        } else {
            rawArr = batch.ensureDeflateInCapacity(payloadLen);
            payload.getBytes(readerIdx, rawArr, 0, payloadLen);
            rawOff = 0;
        }
        final byte[] storedZlib = DictEntityWaveCodec.encodeStoredZlibBlocks(rawArr, rawOff, payloadLen);
        final int uncompVarIntLen = VarInt.getByteSize(payloadLen);
        final int bodyLen = uncompVarIntLen + storedZlib.length;
        final int headerLen = VarInt.getByteSize(bodyLen);
        if (headerLen > MAX_VARINT21_BYTES) {
            return -1;
        }
        final int totalLen = headerLen + bodyLen;
        batch.ensureFramedSlabCapacity(base + totalLen);
        int pos = writeVarInt(batch.framedSlab, base, bodyLen);
        pos = writeVarInt(batch.framedSlab, pos, payloadLen);
        System.arraycopy(storedZlib, 0, batch.framedSlab, pos, storedZlib.length);
        batch.framedSlabLen = base + totalLen;
        return totalLen;
    }

    /**
     * Pre-frames {@code payload} into a standalone byte array for deterministic wire-parity tests.
     * Returns {@code null} when the packet fails closed on size bounds ({@code S-001}, {@code S-004}).
     */
    static byte @Nullable [] frameWirePacket(final ByteBuf payload, final int compressionThreshold) {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        final int savedLen = batch.framedSlabLen;
        try {
            final int framedLen = frameWirePacketIntoBatch(payload, compressionThreshold, batch);
            if (framedLen < 0) {
                return null;
            }
            return Arrays.copyOfRange(batch.framedSlab, savedLen, savedLen + framedLen);
        } finally {
            batch.framedSlabLen = savedLen;
            if (batch.depth == 0) {
                batch.trimOversizedScratch();
            }
        }
    }

    private static void writeSliceBeforeEncoder(
        final ServerPlayerConnection connection,
        final ByteBuf retainedSlice
    ) {
        try {
            final var player = connection.getPlayer();
            final Connection conn = player != null && player.connection != null
                ? player.connection.connection
                : null;
            final Channel channel = conn != null ? conn.channel : null;
            if (channel == null || !channel.isActive()) {
                ReferenceCountUtil.safeRelease(retainedSlice);
                return;
            }
            final ChannelBroadcastState state = resolveConnectionState(conn, channel, currentBatchEpoch());
            writeSliceToChannel(channel, state, retainedSlice);
        } catch (final Throwable t) {
            ReferenceCountUtil.safeRelease(retainedSlice);
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("SharedBroadcastPacketEncoder failed to write retained slice; released buffer", t);
        }
    }

    static void writeSliceToChannel(
        final Channel channel,
        final ChannelBroadcastState state,
        final ByteBuf retainedSlice
    ) {
        final ChannelHandlerContext encoderCtx = state.encoderCtx;
        if (!channel.isActive() || encoderCtx == null || encoderCtx.isRemoved()) {
            ReferenceCountUtil.safeRelease(retainedSlice);
            return;
        }
        final TrackerBatchState batch = TRACKER_BATCH.get();
        if (batch.depth > 0) {
            encoderCtx.write(retainedSlice, channel.voidPromise());
            if (state.lastFlushedBatchEpoch != batch.batchEpoch) {
                state.lastFlushedBatchEpoch = batch.batchEpoch;
                batch.recordTouched(encoderCtx);
            }
        } else {
            encoderCtx.writeAndFlush(retainedSlice, channel.voidPromise());
        }
    }

    /**
     * Enqueues a pre-framed payload into the active tracker wave (or writes immediately when
     * outside a tracker batch) across the supplied resolved channels. Used by both production
     * {@link #tryBroadcastFastPath} and Netty loopback/encryption unit tests.
     */
    static void dispatchPayloadToChannels(
        final ByteBuf payload,
        final Channel[] channels,
        final ChannelBroadcastState[] states,
        final int count,
        final @Nullable ServerPlayerConnection @Nullable [] viewers,
        final @Nullable Packet<? super ClientGamePacketListener> fallbackPacket
    ) {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        final long currentEpoch = batch.depth > 0 ? batch.batchEpoch : Long.MIN_VALUE;

        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int preFrameCount = 0;
        int eligibleCount = 0;
        for (int i = 0; i < count; i++) {
            final Channel ch = channels[i];
            final ChannelBroadcastState st = states[i];
            if (ch == null || st == null) {
                continue;
            }
            eligibleCount++;
            if (st.canPreFrame && st.prependerCtx != null && !st.prependerCtx.isRemoved()) {
                if (primaryThreshold == INELIGIBLE_COMPRESSION_THRESHOLD) {
                    primaryThreshold = st.compressionThreshold;
                }
                if (st.compressionThreshold == primaryThreshold) {
                    preFrameCount++;
                }
            }
        }

        final int slabOffset = batch.framedSlabLen;
        final int framedLen = preFrameCount > 0
            ? frameWirePacketIntoBatch(payload, primaryThreshold, batch)
            : -1;
        final boolean canUsePreFramed = framedLen > 0;
        final boolean needsEncoderFallback = eligibleCount > (canUsePreFramed ? preFrameCount : 0);

        dispatchPreFramedOrFallback(
            payload,
            channels,
            states,
            count,
            viewers,
            fallbackPacket,
            batch,
            currentEpoch,
            primaryThreshold,
            slabOffset,
            framedLen,
            canUsePreFramed,
            needsEncoderFallback
        );
    }

    private static void dispatchPreFramedOrFallback(
        final ByteBuf payload,
        final Channel[] channels,
        final ChannelBroadcastState[] states,
        final int count,
        final @Nullable ServerPlayerConnection @Nullable [] viewers,
        final @Nullable Packet<? super ClientGamePacketListener> fallbackPacket,
        final TrackerBatchState batch,
        final long currentEpoch,
        final int primaryThreshold,
        final int slabOffset,
        final int framedLen,
        final boolean canUsePreFramed,
        final boolean needsEncoderFallback
    ) {
        // Suppress per-entity proxy fan-out inside dispatchLodSubset (distance-sliced subsets vary per entity);
        // full-chunk crowds are coalesced cleanly in tryBroadcastChunkProxyFanOut above.
        ByteBuf fallbackSharedBuf = null;
        ByteBuf unbatchedUnencryptedFramedBuf = null;
        try {
            if (needsEncoderFallback) {
                fallbackSharedBuf = ByteBufAllocator.DEFAULT.ioBuffer(payload.readableBytes());
                fallbackSharedBuf.writeBytes(payload, payload.readerIndex(), payload.readableBytes());
            }

            if (batch.depth > 0) {
                if (batch.workerSliceMode) {
                    for (int i = 0; i < count; i++) {
                        final Channel ch = channels[i];
                        final ChannelBroadcastState st = states[i];
                        if (ch == null || st == null) {
                            if (viewers != null && i < viewers.length) {
                                batch.recordDeferredFallback(viewers[i], fallbackPacket);
                            }
                            continue;
                        }
                        final ChannelHandlerContext prependerCtx = st.prependerCtx;
                        final ChannelHandlerContext batchEncryptCtx = st.batchEncryptCtx;
                        if (canUsePreFramed
                            && st.canPreFrame
                            && st.compressionThreshold == primaryThreshold
                            && prependerCtx != null) {
                            final long packed = batch.getOrRegisterWaveViewer(st, ch, prependerCtx, batchEncryptCtx);
                            batch.buckets[(int) (packed >>> 32)].appendDeliveryForPacket(
                                (int) packed, slabOffset, framedLen
                            );
                        } else if (viewers != null && i < viewers.length) {
                            batch.recordDeferredFallback(viewers[i], fallbackPacket);
                        }
                    }
                    if (canUsePreFramed) {
                        for (int s = 0; s < batch.bucketCount; s++) {
                            batch.buckets[s].finishCurrentPacket();
                        }
                    }
                } else {
                    for (int i = 0; i < count; i++) {
                        final Channel ch = channels[i];
                        final ChannelBroadcastState st = states[i];
                        if (ch == null || st == null) {
                            sendFallbackIfPresent(viewers, i, fallbackPacket);
                            continue;
                        }
                        final ChannelHandlerContext prependerCtx = st.prependerCtx;
                        final ChannelHandlerContext batchEncryptCtx = st.batchEncryptCtx;
                        if (canUsePreFramed
                            && st.canPreFrame
                            && st.compressionThreshold == primaryThreshold
                            && prependerCtx != null) {
                            final long packed = batch.getOrRegisterWaveViewer(st, ch, prependerCtx, batchEncryptCtx);
                            batch.buckets[(int) (packed >>> 32)].appendDeliveryForPacket(
                                (int) packed, slabOffset, framedLen
                            );
                        } else if (fallbackSharedBuf != null) {
                            writeFallbackSlice(ch, st, fallbackSharedBuf, viewers, i, fallbackPacket);
                        } else {
                            sendFallbackIfPresent(viewers, i, fallbackPacket);
                        }
                    }
                    if (canUsePreFramed) {
                        for (int s = 0; s < batch.bucketCount; s++) {
                            batch.buckets[s].finishCurrentPacket();
                        }
                    }
                }
            } else {
                // Unbatched (depth == 0): write immediately. Encrypted viewers receive an unshared
                // viewer-owned direct ByteBuf (refCnt == 1) so CipherEncoder never mutates shared memory.
                for (int i = 0; i < count; i++) {
                    final Channel ch = channels[i];
                    final ChannelBroadcastState st = states[i];
                    if (ch == null || st == null) {
                        sendFallbackIfPresent(viewers, i, fallbackPacket);
                        continue;
                    }
                    if (canUsePreFramed
                        && st.canPreFrame
                        && st.compressionThreshold == primaryThreshold
                        && st.prependerCtx != null
                        && !st.prependerCtx.isRemoved()) {
                        if (!ch.isActive()) {
                            continue;
                        }
                        if (st.encrypted) {
                            final ByteBuf owned = ch.alloc().directBuffer(framedLen, framedLen);
                            owned.writeBytes(batch.framedSlab, slabOffset, framedLen);
                            try {
                                st.prependerCtx.writeAndFlush(owned, ch.voidPromise());
                            } catch (final Throwable t) {
                                if (owned.refCnt() > 0) {
                                    ReferenceCountUtil.safeRelease(owned);
                                }
                                if (t instanceof Error err) {
                                    throw err;
                                }
                                LOGGER.warn("SharedBroadcastPacketEncoder encrypted pre-framed write failed; falling back", t);
                                sendFallbackIfPresent(viewers, i, fallbackPacket);
                            }
                        } else {
                            if (unbatchedUnencryptedFramedBuf == null) {
                                unbatchedUnencryptedFramedBuf = ByteBufAllocator.DEFAULT.directBuffer(framedLen, framedLen);
                                unbatchedUnencryptedFramedBuf.writeBytes(batch.framedSlab, slabOffset, framedLen);
                            }
                            final ByteBuf slice = unbatchedUnencryptedFramedBuf.retainedSlice();
                            try {
                                st.prependerCtx.writeAndFlush(slice, ch.voidPromise());
                            } catch (final Throwable t) {
                                if (slice.refCnt() > 0) {
                                    ReferenceCountUtil.safeRelease(slice);
                                }
                                if (t instanceof Error err) {
                                    throw err;
                                }
                                LOGGER.warn("SharedBroadcastPacketEncoder pre-framed write failed; falling back", t);
                                sendFallbackIfPresent(viewers, i, fallbackPacket);
                            }
                        }
                    } else if (fallbackSharedBuf != null) {
                        writeFallbackSlice(ch, st, fallbackSharedBuf, viewers, i, fallbackPacket);
                    } else {
                        sendFallbackIfPresent(viewers, i, fallbackPacket);
                    }
                }
            }
        } finally {
            ReferenceCountUtil.safeRelease(fallbackSharedBuf);
            ReferenceCountUtil.safeRelease(unbatchedUnencryptedFramedBuf);
            if (batch.depth == 0) {
                batch.framedSlabLen = slabOffset;
                batch.trimOversizedScratch();
            }
        }
    }

    private static void writeFallbackSlice(
        final Channel ch,
        final ChannelBroadcastState st,
        final ByteBuf fallbackSharedBuf,
        final @Nullable ServerPlayerConnection @Nullable [] viewers,
        final int viewerIdx,
        final @Nullable Packet<? super ClientGamePacketListener> fallbackPacket
    ) {
        final ByteBuf slice = fallbackSharedBuf.retainedSlice();
        try {
            writeSliceToChannel(ch, st, slice);
        } catch (final Throwable t) {
            if (slice.refCnt() > 0) {
                ReferenceCountUtil.safeRelease(slice);
            }
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("SharedBroadcastPacketEncoder slice sink failed; falling back for viewer", t);
            sendFallbackIfPresent(viewers, viewerIdx, fallbackPacket);
        }
    }

    private static void sendFallbackIfPresent(
        final @Nullable ServerPlayerConnection @Nullable [] viewers,
        final int idx,
        final @Nullable Packet<? super ClientGamePacketListener> packet
    ) {
        if (viewers != null && packet != null) {
            final ServerPlayerConnection viewer = viewers[idx];
            if (viewer != null) {
                viewer.send(packet);
            }
        }
    }

    public static void setParallelDeferEnabled(final boolean enabled) {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        batch.parallelDeferEnabled = enabled && batch.depth > 0;
    }

    @Override
    public void beginTrackerTickBatch() {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        if (batch.depth++ == 0) {
            batch.batchEpoch = NEXT_BATCH_EPOCH.incrementAndGet();
            batch.touchedCount = 0;
            batch.tickBroadcastDeliveries = 0L;
            batch.tickBroadcastBytes = 0L;
            batch.lastTrackerRegionPlayers = 0;
            batch.framedSlabLen = 0;
            batch.bucketCount = 0;
            batch.deferredJobCount = 0;
            batch.parallelDeferEnabled = false;
            batch.clearWaveTable();
        }
    }

    private void executeDeferredJobOnBatch(
        final TrackerBatchState targetBatch,
        final TrackerBatchState parentBatch,
        final int jobIdx
    ) {
        final Entity entity = parentBatch.deferredEntities[jobIdx];
        final ChunkMap.VersionedSeenBySet seenBy = parentBatch.deferredSeenBys[jobIdx];
        final int viewerCount = parentBatch.deferredViewerCounts[jobIdx];
        final Packet<? super ClientGamePacketListener> packet = parentBatch.deferredPackets[jobIdx];
        final byte pktKind = parentBatch.deferredPktKinds[jobIdx];
        final boolean useLod = parentBatch.deferredUseLod[jobIdx];
        final long currentEpoch = targetBatch.batchEpoch;
        if (useLod && targetBatch.activeLod != null) {
            this.tryBroadcastWithLod(entity, seenBy, viewerCount, packet, pktKind, targetBatch.activeLod, targetBatch, currentEpoch);
        } else {
            this.tryBroadcastDenseBatchDirect(seenBy, viewerCount, packet, targetBatch, currentEpoch);
        }
    }

    private void flushDeferredBroadcastJobs(final TrackerBatchState batch) {
        final int totalJobs = batch.deferredJobCount;
        if (totalJobs <= 0) {
            return;
        }
        batch.parallelDeferEnabled = false;
        final int idle = RegionReadFanOutSpi.availableIdleWorkers();
        final int slices = (totalJobs >= TrackerBatchState.MIN_DEFERRED_JOBS_FOR_PARALLEL && idle >= 1)
            ? Math.min(TrackerBatchState.MAX_PARALLEL_SLICES, Math.min(1 + idle, totalJobs / 16))
            : 1;
        if (slices <= 1) {
            for (int i = 0; i < totalJobs; i++) {
                this.executeDeferredJobOnBatch(batch, batch, i);
            }
            return;
        }

        final TrackerBatchState[] slicePool = batch.ensureParallelSlices(slices);
        for (int s = 0; s < slices; s++) {
            slicePool[s].bindReadOnlyDenseTableFrom(batch);
        }
        final int jobsPerSlice = (totalJobs + slices - 1) / slices;
        boolean dispatched = false;
        try {
            dispatched = RegionReadFanOutSpi.dispatchRange(slices, 1, (final int sStart, final int sEnd) -> {
                for (int s = sStart; s < sEnd; s++) {
                    final int jStart = s * jobsPerSlice;
                    final int jEnd = Math.min(totalJobs, jStart + jobsPerSlice);
                    final TrackerBatchState slice = slicePool[s];
                    for (int j = jStart; j < jEnd; j++) {
                        this.executeDeferredJobOnBatch(slice, batch, j);
                    }
                }
            });
            if (dispatched) {
                for (int s = 0; s < slices; s++) {
                    final TrackerBatchState slice = slicePool[s];
                    final int fbCount = slice.fallbackCount;
                    batch.tickBroadcastDeliveries += fbCount;
                    for (int f = 0; f < fbCount; f++) {
                        final ServerPlayerConnection viewer = slice.fallbackViewers[f];
                        final Packet<? super ClientGamePacketListener> pkt = slice.fallbackPackets[f];
                        if (viewer != null && pkt != null) {
                            viewer.send(pkt);
                        }
                    }
                    final int sSlabLen = slice.framedSlabLen;
                    final int sBuckets = slice.bucketCount;
                    if (sSlabLen > 0) {
                        TOTAL_FRAMED_SLAB_BYTES.addAndGet(sSlabLen);
                    }
                    if (sBuckets > 0) {
                        final byte[] immutableSlab = sSlabLen > 0 ? Arrays.copyOf(slice.framedSlab, sSlabLen) : null;
                        for (int b = 0; b < sBuckets; b++) {
                            final EventLoop loop = slice.eventLoops[b];
                            slice.eventLoops[b] = null;
                            batch.tickBroadcastDeliveries += slice.buckets[b].totalDeliveries();
                            batch.tickBroadcastBytes += slice.buckets[b].totalBytes();
                            final EventLoopBroadcastWave wave = slice.buckets[b].snapshotAndReset(immutableSlab);
                            if (loop != null && wave != null) {
                                submitWaveToEventLoop(loop, wave);
                            }
                        }
                        slice.bucketCount = 0;
                    }
                }
            }
        } finally {
            for (int s = 0; s < slices; s++) {
                slicePool[s].unbindWorkerSlice();
            }
        }
        if (!dispatched) {
            // Fail-closed serial replay on owning TickThread if fan-out timed out or threw (S-004).
            for (int i = 0; i < totalJobs; i++) {
                this.executeDeferredJobOnBatch(batch, batch, i);
            }
        }
    }

    private void tryBroadcastDenseBatchDirect(
        final ChunkMap.VersionedSeenBySet versionedSeenBy,
        final int viewerCount,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        batch.ensureViewerCapacity(viewerCount);
        final ServerPlayerConnection[] viewers = batch.viewerScratch;
        final Channel[] channels = batch.channelScratch;
        final ChannelBroadcastState[] states = batch.stateScratch;
        final long[] seenBits = versionedSeenBy.goldleaf$getDenseBitsRaw();
        final ServerPlayerConnection[] dViewers = batch.denseViewers;
        final Channel[] dChannels = batch.denseEligibleChannels;
        final ChannelBroadcastState[] dStates = batch.denseEligibleStates;
        int count = 0;
        int eligibleCount = 0;
        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int preFrameCount = 0;
        try {
            if (seenBits != null) {
                for (int w = 0, wLen = seenBits.length; w < wLen; w++) {
                    long bits = seenBits[w];
                    final int base = w << 6;
                    while (bits != 0L) {
                        final int slot = base + Long.numberOfTrailingZeros(bits);
                        bits &= bits - 1L;
                        final Channel ch = dChannels[slot];
                        final ChannelBroadcastState st = dStates[slot];
                        viewers[count] = dViewers[slot];
                        channels[count] = ch;
                        states[count] = st;
                        count++;
                        if (st != null) {
                            eligibleCount++;
                            if (st.canPreFrame && st.prependerCtx != null) {
                                if (primaryThreshold == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                    primaryThreshold = st.compressionThreshold;
                                }
                                if (st.compressionThreshold == primaryThreshold) {
                                    preFrameCount++;
                                }
                            }
                        }
                    }
                }
            }
            if (eligibleCount == 0 || this.cachedPlayProtocol == null
                || !serializePlayPacketIntoScratch(this.cachedPlayProtocol, packet, batch.serializeScratch)) {
                for (int i = 0; i < count; i++) {
                    if (batch.workerSliceMode) {
                        batch.recordDeferredFallback(viewers[i], packet);
                    } else {
                        sendFallbackIfPresent(viewers, i, packet);
                    }
                }
                return;
            }
            try {
                final int slabOffset = batch.framedSlabLen;
                final int framedLen = preFrameCount > 0
                    ? frameWirePacketIntoBatch(batch.serializeScratch, primaryThreshold, batch)
                    : -1;
                final boolean canUsePreFramed = framedLen > 0;
                final boolean needsEncoderFallback = !batch.workerSliceMode && eligibleCount > (canUsePreFramed ? preFrameCount : 0);
                dispatchPreFramedOrFallback(
                    batch.serializeScratch,
                    channels,
                    states,
                    count,
                    viewers,
                    packet,
                    batch,
                    currentEpoch,
                    primaryThreshold,
                    slabOffset,
                    framedLen,
                    canUsePreFramed,
                    needsEncoderFallback
                );
            } finally {
                batch.serializeScratch.clear();
            }
            this.sharedBroadcastCount.incrementAndGet();
        } finally {
            for (int i = 0; i < count; i++) {
                viewers[i] = null;
                channels[i] = null;
                states[i] = null;
            }
        }
    }

    @Override
    public void endTrackerTickBatch() {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        if (batch.depth <= 0) {
            batch.depth = 0;
            return;
        }
        if (batch.deferredJobCount > 0) {
            try {
                this.flushDeferredBroadcastJobs(batch);
            } finally {
                batch.clearDeferredJobs();
            }
        }
        if (--batch.depth > 0) {
            if (batch.denseTableCount > batch.lastTrackerRegionPlayers) {
                batch.lastTrackerRegionPlayers = batch.denseTableCount;
            }
            batch.activeLod = null;
            batch.parallelDeferEnabled = false;
            batch.clearGroups();
            return;
        }

        // Flush GL_ENT_V2 dense waves into the shared pre-framed slab BEFORE snapshotting buckets
        // so all negotiated viewers receive a single zero-LZ pre-framed copy via EventLoopBucket
        // (preserving online-mode batch CipherEncoder and avoiding per-viewer CompressionEncoder CPU).
        this.flushDictEntityWaveIntoBatch(batch, batch.batchEpoch);

        final int bCount = batch.bucketCount;
        final int slabLen = batch.framedSlabLen;
        final int savedTouched = batch.touchedCount;
        long tickDeliveries = batch.tickBroadcastDeliveries;
        long tickBytes = batch.tickBroadcastBytes;
        final int regionPlayers = Math.max(batch.denseTableCount, batch.lastTrackerRegionPlayers);
        batch.lastTrackerRegionPlayers = 0;
        batch.bucketCount = 0;
        batch.framedSlabLen = 0;
        batch.touchedCount = 0;
        batch.tickBroadcastDeliveries = 0L;
        batch.tickBroadcastBytes = 0L;

        try {
            batch.entityFanOutBatch.flushAndReset();
            if (slabLen > 0) {
                TOTAL_FRAMED_SLAB_BYTES.addAndGet(slabLen);
            }
            if (bCount > 0) {
                final byte[] immutableSlab = slabLen > 0 ? Arrays.copyOf(batch.framedSlab, slabLen) : null;
                final EventLoop[] loops = new EventLoop[bCount];
                final EventLoopBroadcastWave[] waves = new EventLoopBroadcastWave[bCount];
                // Always snapshot and clear all buckets first so zero Channel refs survive an Error (S-002).
                for (int i = 0; i < bCount; i++) {
                    loops[i] = batch.eventLoops[i];
                    batch.eventLoops[i] = null;
                    tickDeliveries += batch.buckets[i].totalDeliveries();
                    tickBytes += batch.buckets[i].totalBytes();
                    waves[i] = batch.buckets[i].snapshotAndReset(immutableSlab);
                }
                for (int i = 0; i < bCount; i++) {
                    final EventLoop loop = loops[i];
                    final EventLoopBroadcastWave wave = waves[i];
                    if (loop != null && wave != null) {
                        submitWaveToEventLoop(loop, wave);
                    }
                }
            }
            if (tickBytes > 0L) {
                TOTAL_WAVE_OUTBOUND_BYTES.add(tickBytes);
                OutboundBandwidthTelemetry.global().recordOutboundBytes(
                    OutboundBandwidthTelemetry.TRAFFIC_CLASS_COSMETIC,
                    tickBytes
                );
            }
            if (regionPlayers > 0) {
                final var currentRegion = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion();
                if (currentRegion != null) {
                    final var pacer = currentRegion.getData().getRegionChunkPacer();
                    if (pacer != null) {
                        pacer.degradationController().observeBroadcastDeliveries(tickDeliveries, tickBytes, regionPlayers);
                    }
                }
            }

            for (int i = 0; i < savedTouched; i++) {
                final ChannelHandlerContext ctx = batch.touchedContexts[i];
                batch.touchedContexts[i] = null;
                if (ctx == null || ctx.isRemoved() || !ctx.channel().isActive()) {
                    continue;
                }
                try {
                    ctx.flush();
                } catch (final Throwable t) {
                    if (t instanceof Error err) {
                        throw err;
                    }
                    LOGGER.warn("SharedBroadcastPacketEncoder failed to flush coalesced channel", t);
                }
            }
        } finally {
            batch.activeLod = null;
            batch.parallelDeferEnabled = false;
            batch.dictWaveBatch.resetTick();
            batch.clearDeferredJobs();
            batch.clearGroups();
            batch.clearWaveTable();
            for (int i = 0; i < bCount; i++) {
                batch.eventLoops[i] = null;
                if (batch.buckets[i] != null) {
                    batch.buckets[i].snapshotAndReset(null);
                }
            }
            for (int i = 0; i < savedTouched; i++) {
                batch.touchedContexts[i] = null;
            }
            batch.trimOversizedScratch();
        }
    }

    static boolean submitWaveToEventLoop(final EventLoop loop, final EventLoopBroadcastWave wave) {
        try {
            loop.execute(wave);
            return true;
        } catch (final RejectedExecutionException ree) {
            LOGGER.warn("SharedBroadcastPacketEncoder EventLoop rejected broadcast wave during shutdown", ree);
            return false;
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("SharedBroadcastPacketEncoder failed to submit EventLoop broadcast wave", t);
            return false;
        }
    }

    public SharedBroadcastPacketEncoder(
        final ConnectionInterceptorGuard<ServerPlayerConnection> interceptorGuard,
        final @Nullable Function<Packet<? super ClientGamePacketListener>, @Nullable ByteBuf> packetSerializer,
        final @Nullable RetainedSliceSink<ServerPlayerConnection> sliceSink
    ) {
        this(interceptorGuard, packetSerializer, sliceSink, null, false);
    }

    private SharedBroadcastPacketEncoder(
        final ConnectionInterceptorGuard<ServerPlayerConnection> interceptorGuard,
        final @Nullable Function<Packet<? super ClientGamePacketListener>, @Nullable ByteBuf> packetSerializer,
        final @Nullable RetainedSliceSink<ServerPlayerConnection> sliceSink,
        final @Nullable AtomicReference<ProtocolInfo<ClientGamePacketListener>> cachedPlayProtocol,
        final boolean useDefaultChannelFastPath
    ) {
        this.interceptorGuard = Objects.requireNonNull(interceptorGuard, "interceptorGuard");
        this.packetSerializer = packetSerializer;
        this.sliceSink = sliceSink;
        this.cachedPlayProtocol = cachedPlayProtocol;
        this.useDefaultChannelFastPath = useDefaultChannelFastPath;
    }

    /**
     * Returns {@code true} if {@code packet} is one of the high-fan-out entity state packets
     * eligible for shared pre-encoding under {@code goldleaf-ADR-009} §1.2.
     */
    public static boolean isEligiblePacket(final @Nullable Packet<?> packet) {
        return packet instanceof ClientboundMoveEntityPacket
            || packet instanceof ClientboundEntityPositionSyncPacket
            || packet instanceof ClientboundSetEntityDataPacket
            || packet instanceof ClientboundRotateHeadPacket
            || packet instanceof ClientboundTeleportEntityPacket
            || packet instanceof ClientboundSetEntityMotionPacket
            || packet instanceof ClientboundSetEquipmentPacket
            || packet instanceof ClientboundAnimatePacket
            || packet instanceof ClientboundSwingAnimationPacket
            || packet instanceof ClientboundHurtAnimationPacket
            || packet instanceof ClientboundDamageEventPacket
            || packet instanceof ClientboundTrackedWaypointPacket
            || packet instanceof ClientboundUpdateAttributesPacket;
    }

    private static boolean containsIgnoreCaseAscii(final String haystack, final String needleLower) {
        final int nLen = needleLower.length();
        final int limit = haystack.length() - nLen;
        for (int i = 0; i <= limit; i++) {
            boolean match = true;
            for (int j = 0; j < nLen; j++) {
                char c = haystack.charAt(i + j);
                if (c >= 'A' && c <= 'Z') {
                    c = (char) (c + ('a' - 'A'));
                }
                if (c != needleLower.charAt(j)) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    static boolean isKnownVanillaHandlerName(final String handlerName) {
        return switch (handlerName) {
            case "timeout", "legacy_query", "splitter", "decoder", "prepender", "encoder",
                "packet_handler", "decompress", "compress", "decrypt", "encrypt",
                "inbound_config", "outbound_config", "unbundler", "bundler",
                "bandwidth_monitor", "flush_consolidator", "hackfix", "latency",
                "FlushConsolidationHandler#0", "FlowControlHandler#0",
                "DefaultChannelPipeline$TailContext#0" -> true;
            default -> false;
        };
    }

    static boolean isInterceptorHandlerName(final @Nullable String handlerName) {
        if (handlerName == null || handlerName.isEmpty() || isKnownVanillaHandlerName(handlerName)) {
            return false;
        }
        return containsIgnoreCaseAscii(handlerName, "protocol")
            || containsIgnoreCaseAscii(handlerName, "packetevents")
            || containsIgnoreCaseAscii(handlerName, "pe-")
            || containsIgnoreCaseAscii(handlerName, "via")
            || containsIgnoreCaseAscii(handlerName, "floodgate")
            || containsIgnoreCaseAscii(handlerName, "geyser")
            || containsIgnoreCaseAscii(handlerName, "interceptor")
            || containsIgnoreCaseAscii(handlerName, "denizen");
    }

    public static void refreshLocalPlayersForBatch(final @Nullable List<ServerPlayer> localPlayers) {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        if (batch.depth <= 0 || localPlayers == null) {
            return;
        }
        final long currentEpoch = batch.batchEpoch;
        batch.clearDenseTable();
        int denseCount = 0;
        int maxSlot = -1;
        for (int i = 0, len = localPlayers.size(); i < len; i++) {
            final ServerPlayer player = localPlayers.get(i);
            if (player == null || player.isShardReplica || player.connection == null) {
                continue;
            }
            final Connection conn = player.connection.connection;
            Channel ch = null;
            ChannelBroadcastState resolved = null;
            if (conn != null) {
                ch = conn.channel;
                if (ch != null) {
                    resolved = resolveConnectionState(conn, ch, currentEpoch);
                }
            }
            final int slot = player.goldleaf$getOrAssignTrackerDenseSlot();
            if (slot >= 0 && slot < TrackerBatchState.MAX_DENSE_BROADCAST_SLOT) {
                batch.ensureDenseSlotCapacity(slot);
                batch.denseViewers[slot] = player.connection;
                batch.densePlayerX[slot] = player.getX();
                batch.densePlayerZ[slot] = player.getZ();
                if (resolved != null && resolved.activeInEpoch && !resolved.hasInterceptor && resolved.encoderCtx != null) {
                    batch.denseEligibleChannels[slot] = ch;
                    batch.denseEligibleStates[slot] = resolved;
                } else {
                    batch.denseEligibleChannels[slot] = null;
                    batch.denseEligibleStates[slot] = null;
                }
                batch.densePresentBits[slot >>> 6] |= (1L << slot);
                denseCount++;
                if (slot > maxSlot) {
                    maxSlot = slot;
                }
            }
        }
        batch.denseTableCount = denseCount;
        batch.denseTableMaxSlot = maxSlot;
        batch.denseTableGlobalEpoch = GLOBAL_STATE_CHANGE_EPOCH.get();
        batch.refreshedPlayersEpoch = currentEpoch;
    }

    static boolean canUseDenseBroadcastTableForCurrentBatch(
        final ChunkMap.VersionedSeenBySet versionedSeenBy,
        final int viewerCount
    ) {
        return canUseDenseBroadcastTable(versionedSeenBy, viewerCount, TRACKER_BATCH.get());
    }

    static boolean canUseDenseBroadcastTable(
        final ChunkMap.VersionedSeenBySet versionedSeenBy,
        final int viewerCount,
        final TrackerBatchState batch
    ) {
        if (batch.denseTableCount <= 0
            || batch.denseTableGlobalEpoch != GLOBAL_STATE_CHANGE_EPOCH.get()) {
            return false;
        }
        final long[] seenBits = versionedSeenBy.goldleaf$getDenseBitsRaw();
        if (seenBits == null) {
            return false;
        }
        final long[] presentBits = batch.densePresentBits;
        final int presentLen = presentBits.length;
        int matchedBits = 0;
        for (int w = 0, len = seenBits.length; w < len; w++) {
            final long bits = seenBits[w];
            if (bits == 0L) {
                continue;
            }
            final long present = w < presentLen ? presentBits[w] : 0L;
            if ((bits & ~present) != 0L) {
                return false;
            }
            matchedBits += Long.bitCount(bits);
        }
        return matchedBits == viewerCount;
    }

    static long currentBatchEpoch() {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        return batch.depth > 0 ? batch.batchEpoch : Long.MIN_VALUE;
    }

    /**
     * Resolves cached broadcast state directly from {@link Connection#goldleaf$broadcastState}
     * without touching Netty's {@code DefaultAttributeMap} ({@code goldleaf-ADR-039}).
     */
    static ChannelBroadcastState resolveConnectionState(
        final Connection connection,
        final Channel channel,
        final long currentEpoch
    ) {
        ChannelBroadcastState state;
        final Object raw = connection.goldleaf$broadcastState;
        if (raw instanceof ChannelBroadcastState existing) {
            state = existing;
        } else {
            state = new ChannelBroadcastState();
            connection.goldleaf$broadcastState = state;
        }
        refreshChannelStateIfNeeded(connection, channel, state, currentEpoch);
        return state;
    }

    static ChannelBroadcastState resolveChannelState(final Channel channel, final long currentEpoch) {
        ChannelBroadcastState state = channel.attr(BROADCAST_STATE_KEY).get();
        if (state == null) {
            state = new ChannelBroadcastState();
            channel.attr(BROADCAST_STATE_KEY).set(state);
        }
        refreshChannelStateIfNeeded(null, channel, state, currentEpoch);
        return state;
    }

    private static @Nullable ChannelHandlerContext nextNettyCtx(final ChannelHandlerContext ctx) {
        if (NETTY_CTX_NEXT_VH == null || NETTY_ABSTRACT_CTX_CLASS == null || !NETTY_ABSTRACT_CTX_CLASS.isInstance(ctx)) {
            return null;
        }
        return (ChannelHandlerContext) NETTY_CTX_NEXT_VH.getVolatile(ctx);
    }

    private static void refreshChannelStateIfNeeded(
        final @Nullable Connection connection,
        final Channel channel,
        final ChannelBroadcastState state,
        final long currentEpoch
    ) {
        if (currentEpoch != Long.MIN_VALUE && state.checkedEpoch == currentEpoch) {
            return;
        }

        final boolean active = channel.isActive();
        if (!active) {
            final boolean changed = state.activeInEpoch
                || !state.hasInterceptor
                || state.canPreFrame
                || state.encoderCtx != null
                || state.prependerCtx != null;
            state.checkedEpoch = currentEpoch;
            state.activeInEpoch = false;
            state.encoderCtx = null;
            state.prependerCtx = null;
            state.batchEncryptCtx = null;
            state.compressCtx = null;
            state.compressEncoder = null;
            state.canPreFrame = false;
            state.encrypted = false;
            state.compressionThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
            state.pipelineHandlerCount = -1;
            state.hasInterceptor = true;
            if (changed) {
                GLOBAL_STATE_CHANGE_EPOCH.incrementAndGet();
            }
            return;
        }

        final ChannelPipeline pipeline = channel.pipeline();
        final int connPipelineEpoch = connection != null ? connection.goldleaf$pipelineMutationEpoch : 0;

        // Zero-allocation Netty pipeline chain walk: detects dynamic third-party handler injection
        // (GrimAC, PacketEvents, ViaVersion, ProtocolLib) without allocating pipeline.names() (S-004).
        if (NETTY_CTX_NEXT_VH != null && NETTY_ABSTRACT_CTX_CLASS != null) {
            final ChannelHandlerContext first = pipeline.firstContext();
            if (first == null || NETTY_ABSTRACT_CTX_CLASS.isInstance(first)) {
                if (state.pipelineHandlerCount >= 0 && state.pipelineEpoch == connPipelineEpoch) {
                    int count = 0;
                    long idXor = 0L;
                    long idSum = 0L;
                    ChannelHandlerContext cur = first;
                    while (cur != null) {
                        final ChannelHandlerContext nxt = nextNettyCtx(cur);
                        if (nxt == null) {
                            break; // tail context sentinel
                        }
                        count++;
                        final int h = System.identityHashCode(cur);
                        idXor ^= (h * 0x9E3779B97F4A7C15L);
                        idSum += h;
                        cur = nxt;
                    }
                    if (count == state.pipelineHandlerCount
                        && idXor == state.pipelineIdentityXor
                        && idSum == state.pipelineIdentitySum
                        && (state.encoderCtx == null || !state.encoderCtx.isRemoved())
                        && (state.prependerCtx == null || !state.prependerCtx.isRemoved())
                        && (state.compressCtx == null || !state.compressCtx.isRemoved())
                        && (state.compressEncoder == null || state.compressEncoder.getThreshold() == state.compressionThreshold)) {
                        state.activeInEpoch = true;
                        state.checkedEpoch = currentEpoch;
                        return;
                    }
                }
                refreshFromNettyCtxChain(pipeline, first, state, currentEpoch, connPipelineEpoch);
                return;
            }
        }

        refreshFromPipelineNamesFallback(pipeline, state, currentEpoch, connPipelineEpoch);
    }

    private static void refreshFromNettyCtxChain(
        final ChannelPipeline pipeline,
        final @Nullable ChannelHandlerContext first,
        final ChannelBroadcastState state,
        final long currentEpoch,
        final int connPipelineEpoch
    ) {
        final boolean wasInitialized = state.pipelineHandlerCount >= 0;
        final boolean prevActive = state.activeInEpoch;
        final boolean prevInterceptor = state.hasInterceptor;
        final boolean prevCanPreFrame = state.canPreFrame;
        final int prevThresh = state.compressionThreshold;
        final ChannelHandlerContext prevEnc = state.encoderCtx;
        final ChannelHandlerContext prevPrep = state.prependerCtx;
        final ChannelHandlerContext prevBatchEnc = state.batchEncryptCtx;

        state.checkedEpoch = currentEpoch;
        state.activeInEpoch = true;
        state.encoderCtx = null;
        state.prependerCtx = null;
        state.batchEncryptCtx = null;
        state.compressCtx = null;
        state.compressEncoder = null;
        state.canPreFrame = false;
        state.encrypted = false;
        state.compressionThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        state.pipelineEpoch = connPipelineEpoch;

        int count = 0;
        long idXor = 0L;
        long idSum = 0L;
        int prependerIdx = -1;
        int encoderIdx = -1;
        int encryptIdx = -1;
        boolean hasInterceptor = false;
        boolean sawCompressBetween = false;
        boolean unexpectedBetween = false;
        ChannelHandlerContext encoderCtx = null;
        ChannelHandlerContext prependerCtx = null;
        ChannelHandlerContext compressCtx = null;
        ChannelHandlerContext encryptCtx = null;

        ChannelHandlerContext cur = first;
        while (cur != null) {
            final ChannelHandlerContext nxt = nextNettyCtx(cur);
            if (nxt == null) {
                break; // Netty DefaultChannelPipeline tail sentinel
            }
            final int idx = count++;
            final int h = System.identityHashCode(cur);
            idXor ^= (h * 0x9E3779B97F4A7C15L);
            idSum += h;

            final String name = cur.name();
            if (!hasInterceptor && isInterceptorHandlerName(name)) {
                hasInterceptor = true;
            }
            if (HandlerNames.PREPENDER.equals(name)) {
                prependerIdx = idx;
                prependerCtx = cur;
            } else if (HandlerNames.ENCODER.equals(name)) {
                encoderIdx = idx;
                encoderCtx = cur;
            } else if (HandlerNames.COMPRESS.equals(name)) {
                compressCtx = cur;
                if (prependerIdx >= 0 && encoderIdx < 0) {
                    if (!sawCompressBetween) {
                        sawCompressBetween = true;
                    } else {
                        unexpectedBetween = true;
                    }
                }
            } else if (HandlerNames.ENCRYPT.equals(name)) {
                encryptIdx = idx;
                encryptCtx = cur;
                if (prependerIdx >= 0 && encoderIdx < 0) {
                    unexpectedBetween = true;
                }
            } else if (prependerIdx >= 0 && encoderIdx < 0) {
                unexpectedBetween = true;
            }
            cur = nxt;
        }

        state.pipelineHandlerCount = count;
        state.pipelineIdentityXor = idXor;
        state.pipelineIdentitySum = idSum;
        state.encoderCtx = encoderCtx;
        if (encoderCtx == null || encoderCtx.isRemoved()) {
            state.hasInterceptor = true;
            if (wasInitialized) {
                bumpGlobalIfStateChanged(state, prevActive, prevInterceptor, prevCanPreFrame, prevThresh, prevEnc, prevPrep, prevBatchEnc);
            }
            return;
        }
        state.hasInterceptor = hasInterceptor;
        if (hasInterceptor || prependerIdx < 0 || encoderIdx <= prependerIdx || unexpectedBetween) {
            if (wasInitialized) {
                bumpGlobalIfStateChanged(state, prevActive, prevInterceptor, prevCanPreFrame, prevThresh, prevEnc, prevPrep, prevBatchEnc);
            }
            return;
        }
        if (prependerCtx == null
            || prependerCtx.isRemoved()
            || !(prependerCtx.handler() instanceof Varint21LengthFieldPrepender)) {
            if (wasInitialized) {
                bumpGlobalIfStateChanged(state, prevActive, prevInterceptor, prevCanPreFrame, prevThresh, prevEnc, prevPrep, prevBatchEnc);
            }
            return;
        }

        final int threshold;
        if (sawCompressBetween) {
            if (compressCtx == null
                || compressCtx.isRemoved()
                || !(compressCtx.handler() instanceof CompressionEncoder ce)) {
                if (wasInitialized) {
                    bumpGlobalIfStateChanged(state, prevActive, prevInterceptor, prevCanPreFrame, prevThresh, prevEnc, prevPrep, prevBatchEnc);
                }
                return;
            }
            threshold = ce.getThreshold();
            if (threshold < 0) {
                if (wasInitialized) {
                    bumpGlobalIfStateChanged(state, prevActive, prevInterceptor, prevCanPreFrame, prevThresh, prevEnc, prevPrep, prevBatchEnc);
                }
                return;
            }
            state.compressCtx = compressCtx;
            state.compressEncoder = ce;
        } else {
            threshold = UNCOMPRESSED_THRESHOLD;
        }

        state.encrypted = encryptCtx != null && !encryptCtx.isRemoved();
        state.batchEncryptCtx = (state.encrypted
            && encryptIdx == prependerIdx - 1
            && encryptCtx.handler() instanceof CipherEncoder)
            ? encryptCtx
            : null;
        state.prependerCtx = prependerCtx;
        state.compressionThreshold = threshold;
        state.canPreFrame = true;
        if (wasInitialized) {
            bumpGlobalIfStateChanged(state, prevActive, prevInterceptor, prevCanPreFrame, prevThresh, prevEnc, prevPrep, prevBatchEnc);
        }
    }

    private static void bumpGlobalIfStateChanged(
        final ChannelBroadcastState state,
        final boolean prevActive,
        final boolean prevInterceptor,
        final boolean prevCanPreFrame,
        final int prevThresh,
        final @Nullable ChannelHandlerContext prevEnc,
        final @Nullable ChannelHandlerContext prevPrep,
        final @Nullable ChannelHandlerContext prevBatchEnc
    ) {
        if (state.activeInEpoch != prevActive
            || state.hasInterceptor != prevInterceptor
            || state.canPreFrame != prevCanPreFrame
            || state.compressionThreshold != prevThresh
            || state.encoderCtx != prevEnc
            || state.prependerCtx != prevPrep
            || state.batchEncryptCtx != prevBatchEnc) {
            GLOBAL_STATE_CHANGE_EPOCH.incrementAndGet();
        }
    }

    private static void refreshFromPipelineNamesFallback(
        final ChannelPipeline pipeline,
        final ChannelBroadcastState state,
        final long currentEpoch,
        final int connPipelineEpoch
    ) {
        state.checkedEpoch = currentEpoch;
        state.activeInEpoch = true;
        state.encoderCtx = null;
        state.prependerCtx = null;
        state.batchEncryptCtx = null;
        state.compressCtx = null;
        state.compressEncoder = null;
        state.canPreFrame = false;
        state.encrypted = false;
        state.compressionThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        state.pipelineEpoch = connPipelineEpoch;
        state.pipelineHandlerCount = -1;

        final ChannelHandlerContext encoderCtx = pipeline.context(HandlerNames.ENCODER);
        state.encoderCtx = encoderCtx;
        if (encoderCtx == null || encoderCtx.isRemoved()) {
            state.hasInterceptor = true;
            return;
        }

        final List<String> names = pipeline.names();
        int prependerIdx = -1;
        int encoderIdx = -1;
        boolean hasInterceptor = false;
        for (int i = 0, n = names.size(); i < n; i++) {
            final String name = names.get(i);
            if (isInterceptorHandlerName(name)) {
                hasInterceptor = true;
                break;
            }
            if (HandlerNames.PREPENDER.equals(name)) {
                prependerIdx = i;
            } else if (HandlerNames.ENCODER.equals(name)) {
                encoderIdx = i;
            }
        }
        state.hasInterceptor = hasInterceptor;
        if (hasInterceptor || prependerIdx < 0 || encoderIdx <= prependerIdx) {
            return;
        }

        final ChannelHandlerContext prependerCtx = pipeline.context(HandlerNames.PREPENDER);
        if (prependerCtx == null
            || prependerCtx.isRemoved()
            || !(prependerCtx.handler() instanceof Varint21LengthFieldPrepender)) {
            return;
        }

        // Fail closed: only an optional CompressionEncoder may sit strictly between prepender and encoder.
        boolean sawCompress = false;
        for (int i = prependerIdx + 1; i < encoderIdx; i++) {
            final String between = names.get(i);
            if (HandlerNames.COMPRESS.equals(between) && !sawCompress) {
                sawCompress = true;
            } else {
                return;
            }
        }

        final int threshold;
        if (sawCompress) {
            final ChannelHandlerContext compressCtx = pipeline.context(HandlerNames.COMPRESS);
            if (compressCtx == null
                || compressCtx.isRemoved()
                || !(compressCtx.handler() instanceof CompressionEncoder ce)) {
                return;
            }
            threshold = ce.getThreshold();
            if (threshold < 0) {
                return;
            }
            state.compressCtx = compressCtx;
            state.compressEncoder = ce;
        } else {
            threshold = UNCOMPRESSED_THRESHOLD;
        }

        final ChannelHandlerContext encryptCtx = pipeline.context(HandlerNames.ENCRYPT);
        state.encrypted = encryptCtx != null && !encryptCtx.isRemoved();
        state.batchEncryptCtx = (state.encrypted
            && names.indexOf(HandlerNames.ENCRYPT) == prependerIdx - 1
            && encryptCtx.handler() instanceof CipherEncoder)
            ? encryptCtx
            : null;
        state.prependerCtx = prependerCtx;
        state.compressionThreshold = threshold;
        state.canPreFrame = true;
        GLOBAL_STATE_CHANGE_EPOCH.incrementAndGet();
    }

    /**
     * Default Netty pipeline inspection detecting common per-player packet interceptors
     * (ProtocolLib, PacketEvents, ViaVersion custom rewriters, etc.). Fail-closed: returns
     * {@code true} (bypass shared buffer) if channel state is unavailable or non-standard.
     */
    public static boolean defaultHasPerPlayerInterceptor(final ServerPlayerConnection connection) {
        if (connection == null) {
            return true;
        }
        try {
            final var player = connection.getPlayer();
            if (player == null || player.connection == null || player.connection.connection == null) {
                return true;
            }
            final Connection conn = player.connection.connection;
            final Channel channel = conn.channel;
            if (channel == null || !channel.isActive()) {
                return true;
            }
            return resolveConnectionState(conn, channel, currentBatchEpoch()).hasInterceptor;
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("Falling back to per-player packet send after interceptor inspection error", t);
            return true;
        }
    }

    @Override
    public boolean tryBroadcastToPlayers(
        final Entity entity,
        final ServerPlayer[] receivers,
        final int receiverCount,
        final Packet<? super ClientGamePacketListener> packet
    ) {
        final int threshold = GoldLeafConfig.get().network.entityTrackerSharedBroadcastThreshold;
        if (threshold <= 0
            || receiverCount < threshold
            || !this.useDefaultChannelFastPath
            || this.cachedPlayProtocol == null
            || !isEligiblePacket(packet)) {
            return false;
        }
        final TrackerBatchState batch = TRACKER_BATCH.get();
        if (batch.depth <= 0) {
            return false;
        }
        final long currentEpoch = batch.batchEpoch;
        if (!batch.workerSliceMode
            && DictEntityWaveCodec.isEnabled()
            && DictEntityWaveCodec.hasAnyNegotiatedClient()
            && DictEntityWaveCodec.isWaypointPacket(packet)
            && this.tryBroadcastDictWaypointWave(entity, receivers, receiverCount, packet, batch, currentEpoch)) {
            this.sharedBroadcastCount.incrementAndGet();
            return true;
        }
        batch.ensureViewerCapacity(receiverCount);
        final ServerPlayerConnection[] viewers = batch.viewerScratch;
        final Channel[] channels = batch.channelScratch;
        final ChannelBroadcastState[] states = batch.stateScratch;
        int count = 0;
        int eligibleCount = 0;
        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int preFrameCount = 0;
        try {
            for (int i = 0; i < receiverCount; i++) {
                final ServerPlayer sp = receivers[i];
                if (sp == null || sp.isShardReplica || sp.connection == null) {
                    continue;
                }
                final ServerPlayerConnection viewer = sp.connection;
                final Connection conn = sp.connection.connection;
                Channel ch = null;
                ChannelBroadcastState st = null;
                if (conn != null && conn.channel != null) {
                    try {
                        final Object rawState = conn.goldleaf$broadcastState;
                        final ChannelBroadcastState resolved = (rawState instanceof ChannelBroadcastState existing
                            && existing.checkedEpoch == currentEpoch)
                            ? existing
                            : resolveConnectionState(conn, conn.channel, currentEpoch);
                        if (resolved.activeInEpoch && !resolved.hasInterceptor && resolved.encoderCtx != null) {
                            ch = conn.channel;
                            st = resolved;
                            eligibleCount++;
                            if (resolved.canPreFrame && resolved.prependerCtx != null) {
                                if (primaryThreshold == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                    primaryThreshold = resolved.compressionThreshold;
                                }
                                if (resolved.compressionThreshold == primaryThreshold) {
                                    preFrameCount++;
                                }
                            }
                        }
                    } catch (final Throwable t) {
                        if (t instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("Falling back to per-player packet send after channel inspection error", t);
                    }
                }
                viewers[count] = viewer;
                channels[count] = ch;
                states[count] = st;
                count++;
            }
            if (eligibleCount == 0
                || !serializePlayPacketIntoScratch(this.cachedPlayProtocol, packet, batch.serializeScratch)) {
                this.fallbackCount.incrementAndGet();
                return false;
            }
            try {
                final int slabOffset = batch.framedSlabLen;
                final int framedLen = preFrameCount > 0
                    ? frameWirePacketIntoBatch(batch.serializeScratch, primaryThreshold, batch)
                    : -1;
                final boolean canUsePreFramed = framedLen > 0;
                final boolean needsEncoderFallback = eligibleCount > (canUsePreFramed ? preFrameCount : 0);
                dispatchPreFramedOrFallback(
                    batch.serializeScratch,
                    channels,
                    states,
                    count,
                    viewers,
                    packet,
                    batch,
                    currentEpoch,
                    primaryThreshold,
                    slabOffset,
                    framedLen,
                    canUsePreFramed,
                    needsEncoderFallback
                );
            } finally {
                batch.serializeScratch.clear();
            }
            this.sharedBroadcastCount.incrementAndGet();
            return true;
        } finally {
            for (int i = 0; i < count; i++) {
                viewers[i] = null;
                channels[i] = null;
                states[i] = null;
            }
        }
    }

    @Override
    public boolean tryBroadcast(
        final Entity entity,
        final Set<ServerPlayerConnection> seenBy,
        final Packet<? super ClientGamePacketListener> packet
    ) {
        final int threshold = GoldLeafConfig.get().network.entityTrackerSharedBroadcastThreshold;
        final int viewerCount = seenBy.size();
        if (threshold <= 0 || viewerCount < threshold || !isEligiblePacket(packet)) {
            return false;
        }
        if (this.packetSerializer == null || this.sliceSink == null) {
            return false;
        }
        if (this.useDefaultChannelFastPath) {
            return this.tryBroadcastFastPath(entity, seenBy, viewerCount, threshold, packet);
        }
        final BroadcastResult result = broadcastGeneric(
            seenBy,
            packet,
            threshold,
            p -> true,
            this.interceptorGuard,
            this.packetSerializer,
            this.sliceSink,
            ServerPlayerConnection::send
        );
        if (result.usedSharedBuffer()) {
            this.sharedBroadcastCount.incrementAndGet();
        } else {
            this.fallbackCount.incrementAndGet();
        }
        return result.usedSharedBuffer();
    }

    private boolean tryBroadcastFastPath(
        final Entity entity,
        final Set<ServerPlayerConnection> seenBy,
        final int viewerCount,
        final int threshold,
        final Packet<? super ClientGamePacketListener> packet
    ) {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        final long currentEpoch = batch.depth > 0 ? batch.batchEpoch : Long.MIN_VALUE;

        // Verified full-chunk crowd proxy fan-out: coalesces ALL moving entities in a chunk into ONE
        // stable OP_FANOUT_BATCH per chunk per tick (O(N) shard->proxy, zero OP_GROUP_UPSERT thrashing).
        final boolean proxyFanOutEnabled = batch.depth > 0
            && QuicksilverEntityFanOutSender.isConfigEnabled()
            && QuicksilverEntityFanOutSender.global().hasAnyCapablePlayer()
            && (BroadcastLodController.classifyPacket(packet) != BroadcastLodController.PACKET_CRITICAL
                || packet instanceof ClientboundEntityPositionSyncPacket);
        if (proxyFanOutEnabled && seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy) {
            final NearbyPlayers.TrackedChunk verifiedChunk = versionedSeenBy.goldleaf$getVerifiedChunkIfCurrent();
            if (verifiedChunk != null
                && this.tryBroadcastChunkProxyFanOut(entity, verifiedChunk, packet, batch, currentEpoch)) {
                this.sharedBroadcastCount.incrementAndGet();
                return true;
            }
        }

        // GL_ENT_V4 zero-decompression dictionary-encoded entity & body-dict wave fast path for negotiated
        // clients and edge-translating proxies (goldleaf-ADR-063, leafanvil-ADR-003, S-004).
        // Handles both verified full-chunk crowds AND partial seenBy sets (such as 48b player tracking).
        if (batch.depth > 0
            && !batch.workerSliceMode
            && DictEntityWaveCodec.isEnabled()
            && DictEntityWaveCodec.hasAnyNegotiatedClient()
            && DictEntityWaveCodec.isCompactOrBodyDictPacket(packet)) {
            if (seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy) {
                final NearbyPlayers.TrackedChunk verifiedChunk = versionedSeenBy.goldleaf$getVerifiedChunkIfCurrent();
                if (verifiedChunk != null
                    && this.tryBroadcastDictEntityWave(entity, verifiedChunk, packet, batch, currentEpoch)) {
                    this.sharedBroadcastCount.incrementAndGet();
                    return true;
                }
            }
            if (this.tryBroadcastDictEntityWaveFromSeenBy(entity, seenBy, packet, batch, currentEpoch)) {
                this.sharedBroadcastCount.incrementAndGet();
                return true;
            }
        }

        final BroadcastLodController lod = batch.activeLod;
        if (batch.parallelDeferEnabled
            && !batch.workerSliceMode
            && batch.depth > 0
            && this.cachedPlayProtocol != null
            && seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy
            && canUseDenseBroadcastTable(versionedSeenBy, viewerCount, batch)) {
            final byte pktKind = lod != null
                ? lod.classifyPacketForCurrentLoad(packet)
                : BroadcastLodController.classifyPacket(packet);
            final boolean useLod = lod != null
                && (lod.isLodActiveForViewerCount(viewerCount) || batch.hasAnyPerClientThrottledViewer)
                && pktKind != BroadcastLodController.PACKET_CRITICAL;
            batch.enqueueDeferredJob(entity, versionedSeenBy, viewerCount, packet, pktKind, useLod);
            return true;
        }
        final byte pktKind = lod != null ? lod.classifyPacketForCurrentLoad(packet) : BroadcastLodController.PACKET_CRITICAL;
        final boolean perClientQos = batch.hasAnyPerClientThrottledViewer && pktKind != BroadcastLodController.PACKET_CRITICAL;
        final boolean lodActive = lod != null
            && pktKind != BroadcastLodController.PACKET_CRITICAL
            && (lod.isLodActiveForViewerCount(viewerCount) || perClientQos);

        if (lodActive) {
            // Tier A O(1) lossless Ring-1 / zero-drop fast-pass: when a verified full-chunk crowd
            // guarantees zero decimated viewers and zero Ring-2 position-sync splits, skip O(N)
            // per-viewer LOD splitting and dispatch via O(eventLoopCount) bulk-run group waves (S-001).
            if (!perClientQos && batch.depth > 0 && seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy) {
                final NearbyPlayers.TrackedChunk verifiedChunk = versionedSeenBy.goldleaf$getVerifiedChunkIfCurrent();
                if (verifiedChunk != null) {
                    final WaveViewerGroup group = resolveOrBuildVerifiedGroup(verifiedChunk, batch, currentEpoch);
                    if (group != null) {
                        final boolean combatPinned = BroadcastLodController.isCombatOrVehiclePinned(entity);
                        final double losslessRadiusSq = combatPinned ? lod.combatPinRadiusSq() : lod.ring1RadiusSq();
                        final double ex = entity.getX();
                        final double ez = entity.getZ();
                        boolean canBypassLod = group.isWithinHorizontalRadiusSq(ex, ez, losslessRadiusSq);
                        final int entityId = entity.getId();
                        final long gameTime = batch.activeGameTime;
                        final boolean ring2Due = !canBypassLod && lod.shouldDeliverToRing(BroadcastLodController.RING_2, entityId, gameTime, pktKind);
                        final boolean ring3Due = !canBypassLod && lod.shouldDeliverToRing(BroadcastLodController.RING_3, entityId, gameTime, pktKind);
                        if (!canBypassLod) {
                            // O(1) full-crowd drop when no viewer lies in Ring 1, no fallback/interceptor viewer exists,
                            // and neither Ring 2 nor Ring 3 is due on this tick (ADR-051, S-001).
                            if (!ring2Due && !ring3Due
                                && group.hasZeroFallbackViewers()
                                && group.isOutsideHorizontalRadiusSq(ex, ez, losslessRadiusSq)) {
                                final int droppedViewers = group.totalEligibleCount;
                                if (droppedViewers > 0) {
                                    TOTAL_LOD_DROPPED_DELIVERIES.addAndGet(droppedViewers);
                                }
                                return true;
                            }
                            if (pktKind == BroadcastLodController.PACKET_COSMETIC_STATELESS) {
                                canBypassLod = ring2Due
                                    && (ring3Due || group.isWithinHorizontalRadiusSq(ex, ez, lod.ring2RadiusSq()));
                            }
                        }
                        if (canBypassLod) {
                            final int groupOutcome = this.tryBroadcastResolvedGroup(
                                entity, group, threshold, packet, batch, currentEpoch
                            );
                            if (groupOutcome > 0) {
                                this.sharedBroadcastCount.incrementAndGet();
                                return true;
                            }
                            if (groupOutcome == 0) {
                                this.fallbackCount.incrementAndGet();
                                return false;
                            }
                        } else if (this.tryBroadcastChunkLodPartition(
                            entity, verifiedChunk, packet, pktKind, lod, combatPinned, ring2Due, ring3Due, batch, currentEpoch
                        )) {
                            this.sharedBroadcastCount.incrementAndGet();
                            return true;
                        }
                    }
                }
            }
            return this.tryBroadcastWithLod(entity, seenBy, viewerCount, packet, pktKind, lod, batch, currentEpoch);
        }

        // Tier A: O(1) per-EventLoop group-exclude dispatch for verified full-chunk crowds inside newTrackerTick().
        if (batch.depth > 0 && seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy) {
            final NearbyPlayers.TrackedChunk verifiedChunk = versionedSeenBy.goldleaf$getVerifiedChunkIfCurrent();
            if (verifiedChunk != null) {
                final int groupOutcome = this.tryBroadcastVerifiedGroup(
                    entity, verifiedChunk, threshold, packet, batch, currentEpoch
                );
                if (groupOutcome > 0) {
                    this.sharedBroadcastCount.incrementAndGet();
                    return true;
                }
                if (groupOutcome == 0) {
                    this.fallbackCount.incrementAndGet();
                    return false;
                }
                // groupOutcome < 0: fall through to Tier B (e.g., oversize packet failing pre-framing).
            }
        }

        // Tier B: Optimized single-pass general fast path with O(N) tick dense-slot SoA table or VersionedSeenBySet cache.
        ServerPlayerConnection[] viewers;
        Channel[] channels;
        ChannelBroadcastState[] states;
        boolean usedScratch = false;
        boolean populateFromIterable = false;

        int count = 0;
        int eligibleCount = 0;
        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int preFrameCount = 0;
        if (seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy) {
            if (batch.depth > 0 && canUseDenseBroadcastTable(versionedSeenBy, viewerCount, batch)) {
                batch.ensureViewerCapacity(viewerCount);
                viewers = batch.viewerScratch;
                channels = batch.channelScratch;
                states = batch.stateScratch;
                usedScratch = true;
                final long[] seenBits = versionedSeenBy.goldleaf$getDenseBitsRaw();
                final ServerPlayerConnection[] dViewers = batch.denseViewers;
                final Channel[] dChannels = batch.denseEligibleChannels;
                final ChannelBroadcastState[] dStates = batch.denseEligibleStates;
                for (int w = 0, wLen = seenBits.length; w < wLen; w++) {
                    long bits = seenBits[w];
                    final int base = w << 6;
                    while (bits != 0L) {
                        final int slot = base + Long.numberOfTrailingZeros(bits);
                        bits &= bits - 1L;
                        final Channel ch = dChannels[slot];
                        final ChannelBroadcastState st = dStates[slot];
                        viewers[count] = dViewers[slot];
                        channels[count] = ch;
                        states[count] = st;
                        count++;
                        if (st != null) {
                            eligibleCount++;
                            if (st.canPreFrame && st.prependerCtx != null) {
                                if (primaryThreshold == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                    primaryThreshold = st.compressionThreshold;
                                }
                                if (st.compressionThreshold == primaryThreshold) {
                                    preFrameCount++;
                                }
                            }
                        }
                    }
                }
            } else {
                final SeenByBroadcastCache cached = getOrBuildSeenByCache(versionedSeenBy);
                cached.ensureStatesResolved(currentEpoch, batch.refreshedPlayersEpoch);
                viewers = cached.viewers;
                channels = cached.eligibleChannels;
                states = cached.eligibleStates;
                count = cached.count;
                eligibleCount = cached.eligibleCount;
                primaryThreshold = cached.primaryThreshold;
                preFrameCount = cached.preFrameCount;
            }
        } else {
            batch.ensureViewerCapacity(viewerCount);
            viewers = batch.viewerScratch;
            channels = batch.channelScratch;
            states = batch.stateScratch;
            usedScratch = true;
            populateFromIterable = true;
        }
        try {
            if (populateFromIterable) {
                for (final ServerPlayerConnection viewer : seenBy) {
                    if (count >= viewers.length) {
                        break;
                    }
                    viewers[count] = viewer;
                    Channel ch = null;
                    ChannelBroadcastState st = null;
                    try {
                        final var player = viewer != null ? viewer.getPlayer() : null;
                        if (player != null && player.connection != null && player.connection.connection != null) {
                            final Connection conn = player.connection.connection;
                            final Channel candidate = conn.channel;
                            if (candidate != null) {
                                final ChannelBroadcastState resolved = resolveConnectionState(conn, candidate, currentEpoch);
                                if (resolved.activeInEpoch && !resolved.hasInterceptor && resolved.encoderCtx != null) {
                                    ch = candidate;
                                    st = resolved;
                                    eligibleCount++;
                                    if (resolved.canPreFrame && resolved.prependerCtx != null) {
                                        if (primaryThreshold == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                            primaryThreshold = resolved.compressionThreshold;
                                        }
                                        if (resolved.compressionThreshold == primaryThreshold) {
                                            preFrameCount++;
                                        }
                                    }
                                }
                            }
                        }
                    } catch (final Throwable t) {
                        if (t instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("Falling back to per-player packet send after channel inspection error", t);
                    }
                    channels[count] = ch;
                    states[count] = st;
                    count++;
                }
            }

            if (eligibleCount < threshold) {
                this.fallbackCount.incrementAndGet();
                return false;
            }

            if (this.cachedPlayProtocol != null) {
                if (!serializePlayPacketIntoScratch(this.cachedPlayProtocol, packet, batch.serializeScratch)) {
                    this.fallbackCount.incrementAndGet();
                    return false;
                }
                try {
                    final int slabOffset = batch.framedSlabLen;
                    final int framedLen = preFrameCount > 0
                        ? frameWirePacketIntoBatch(batch.serializeScratch, primaryThreshold, batch)
                        : -1;
                    final boolean canUsePreFramed = framedLen > 0;
                    final boolean needsEncoderFallback = eligibleCount > (canUsePreFramed ? preFrameCount : 0);
                    dispatchPreFramedOrFallback(
                        batch.serializeScratch,
                        channels,
                        states,
                        count,
                        viewers,
                        packet,
                        batch,
                        currentEpoch,
                        primaryThreshold,
                        slabOffset,
                        framedLen,
                        canUsePreFramed,
                        needsEncoderFallback
                    );
                } finally {
                    batch.serializeScratch.clear();
                }
            } else {
                final ByteBuf sharedBuf;
                try {
                    sharedBuf = this.packetSerializer.apply(packet);
                } catch (final Throwable t) {
                    if (t instanceof Error err) {
                        throw err;
                    }
                    LOGGER.warn("SharedBroadcastPacketEncoder failed to serialize packet {}; falling back", packet.getClass().getName(), t);
                    this.fallbackCount.incrementAndGet();
                    return false;
                }
                if (sharedBuf == null) {
                    this.fallbackCount.incrementAndGet();
                    return false;
                }
                try {
                    final int slabOffset = batch.framedSlabLen;
                    final int framedLen = preFrameCount > 0
                        ? frameWirePacketIntoBatch(sharedBuf, primaryThreshold, batch)
                        : -1;
                    final boolean canUsePreFramed = framedLen > 0;
                    final boolean needsEncoderFallback = eligibleCount > (canUsePreFramed ? preFrameCount : 0);
                    dispatchPreFramedOrFallback(
                        sharedBuf,
                        channels,
                        states,
                        count,
                        viewers,
                        packet,
                        batch,
                        currentEpoch,
                        primaryThreshold,
                        slabOffset,
                        framedLen,
                        canUsePreFramed,
                        needsEncoderFallback
                    );
                } finally {
                    ReferenceCountUtil.safeRelease(sharedBuf);
                }
            }
            this.sharedBroadcastCount.incrementAndGet();
            return true;
        } finally {
            if (usedScratch) {
                for (int i = 0; i < count; i++) {
                    viewers[i] = null;
                    channels[i] = null;
                    states[i] = null;
                }
            }
        }
    }

    private boolean recordDictPacketOrBody(
        final Entity entity,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch
    ) {
        if (DictEntityWaveCodec.isCompactWavePacket(packet)) {
            return batch.dictWaveBatch.recordPacket(entity, packet);
        }
        final int bodyKind = DictEntityWaveCodec.bodyDictKindOf(packet);
        if (bodyKind < 0 || this.cachedPlayProtocol == null) {
            return false;
        }
        if (!serializePlayPacketIntoScratch(this.cachedPlayProtocol, packet, batch.serializeScratch)) {
            return false;
        }
        try {
            final ByteBuf scratch = batch.serializeScratch;
            if (!scratch.isReadable()) {
                return false;
            }
            // Strip [packetId:VarInt][entityId:VarInt] and verify entityId matches (fail-closed S-004).
            VarInt.read(scratch);
            if (!scratch.isReadable()) {
                return false;
            }
            final int wireEntityId = VarInt.read(scratch);
            if (wireEntityId != entity.getId()) {
                return false;
            }
            final int bodyLen = scratch.readableBytes();
            if (bodyLen <= 0 || bodyLen > DictEntityWaveCodec.MAX_BODY_DICT_PAYLOAD_BYTES) {
                return false;
            }
            final byte[] rawArr;
            final int rawOff;
            if (scratch.hasArray()) {
                rawArr = scratch.array();
                rawOff = scratch.arrayOffset() + scratch.readerIndex();
            } else {
                rawArr = batch.ensureDeflateInCapacity(bodyLen);
                scratch.getBytes(scratch.readerIndex(), rawArr, 0, bodyLen);
                rawOff = 0;
            }
            return batch.dictWaveBatch.recordBodyDictPacket(entity, bodyKind, rawArr, rawOff, bodyLen);
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("Falling back to vanilla packet after body-dict extraction failure for {}", packet.getClass().getSimpleName(), t);
            return false;
        } finally {
            batch.serializeScratch.clear();
        }
    }

    /**
     * Intercepts {@code ClientboundTrackedWaypointPacket} for negotiated {@code GL_ENT_V4} clients,
     * coalescing into a region-wide {@code OP_WAYPOINT_WAVE} (6 B/waypoint vs 48.7 B vanilla, {@code S-004}).
     */
    private boolean tryBroadcastDictWaypointWave(
        final Entity entity,
        final ServerPlayer[] receivers,
        final int receiverCount,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        if (entity == null || receivers == null || receiverCount <= 0) {
            return false;
        }
        int negCount = 0;
        int vanillaCount = 0;
        for (int i = 0; i < receiverCount; i++) {
            final ServerPlayer sp = receivers[i];
            if (sp == null || sp.isShardReplica || sp.connection == null) {
                continue;
            }
            final Connection conn = sp.connection.connection;
            final Channel ch = conn != null ? conn.channel : null;
            if (conn != null && ch != null && DictEntityWaveCodec.isNegotiated(sp.getUUID())) {
                final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                if (st.activeInEpoch && !st.hasInterceptor) {
                    negCount++;
                    continue;
                }
            }
            vanillaCount++;
        }
        if (negCount == 0 || !batch.dictWaveBatch.recordWaypoint(entity)) {
            return false;
        }
        if (vanillaCount == 0) {
            for (int i = 0; i < receiverCount; i++) {
                final ServerPlayer sp = receivers[i];
                if (sp != null && !sp.isShardReplica && sp.connection != null) {
                    batch.dictWaveBatch.registerWaypointTarget(sp.connection);
                }
            }
            return true;
        }
        for (int i = 0; i < receiverCount; i++) {
            final ServerPlayer sp = receivers[i];
            if (sp == null || sp.isShardReplica || sp.connection == null) {
                continue;
            }
            boolean handled = false;
            final Connection conn = sp.connection.connection;
            final Channel ch = conn != null ? conn.channel : null;
            if (conn != null && ch != null && DictEntityWaveCodec.isNegotiated(sp.getUUID())) {
                final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                if (st.activeInEpoch && !st.hasInterceptor) {
                    batch.dictWaveBatch.registerWaypointTarget(sp.connection);
                    handled = true;
                }
            }
            if (!handled) {
                sp.connection.send(packet);
            }
        }
        return true;
    }

    /**
     * Coalesces a verified full-chunk crowd packet onto {@link DictEntityWaveCodec.TickWaveBuilder}
     * ({@code GL_ENT_V4}), falling back transparently to vanilla for non-negotiated or intercepted viewers ({@code S-004}).
     */
    private boolean tryBroadcastDictEntityWave(
        final Entity entity,
        final NearbyPlayers.TrackedChunk verifiedChunk,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        if (entity == null) {
            return false;
        }
        final boolean eligible;
        if (batch.lastDictChunk == verifiedChunk) {
            eligible = batch.lastDictChunkEligible;
        } else {
            final ReferenceList<ServerPlayer> chunkPlayers =
                verifiedChunk.getPlayers(NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
            if (chunkPlayers == null || chunkPlayers.size() == 0) {
                eligible = false;
            } else {
                final ServerPlayer[] raw = chunkPlayers.getRawDataUnchecked();
                final int len = chunkPlayers.size();
                boolean allNegotiated = true;
                int negCount = 0;
                for (int i = 0; i < len; i++) {
                    final ServerPlayer p = raw[i];
                    if (p == null || p.isShardReplica || p.connection == null) {
                        continue;
                    }
                    final Connection conn = p.connection.connection;
                    final Channel ch = conn != null ? conn.channel : null;
                    if (conn == null || ch == null || !DictEntityWaveCodec.isNegotiated(p.getUUID())) {
                        allNegotiated = false;
                        break;
                    }
                    final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                    if (!st.activeInEpoch || st.hasInterceptor) {
                        allNegotiated = false;
                        break;
                    }
                    negCount++;
                }
                eligible = allNegotiated && negCount > 0;
                if (eligible) {
                    for (int i = 0; i < len; i++) {
                        final ServerPlayer p = raw[i];
                        if (p != null && !p.isShardReplica && p.connection != null) {
                            batch.dictWaveBatch.registerTarget(p.connection);
                        }
                    }
                }
            }
            batch.lastDictChunk = verifiedChunk;
            batch.lastDictChunkEligible = eligible;
        }
        return eligible && this.recordDictPacketOrBody(entity, packet, batch);
    }

    /**
     * Handles partial {@code seenBy} viewer sets (e.g., 48b player-to-player tracking or capped
     * crowds) and mixed vanilla/negotiated sets using {@link SeenByBroadcastCache} {@code O(1)}
     * per-batch-epoch caching so entities sending multiple packets per tick resolve viewers once.
     */
    private boolean tryBroadcastDictEntityWaveFromSeenBy(
        final Entity entity,
        final Set<ServerPlayerConnection> seenBy,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        if (entity == null || seenBy == null || seenBy.isEmpty()) {
            return false;
        }
        if (seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy) {
            final SeenByBroadcastCache cached = getOrBuildSeenByCache(versionedSeenBy);
            if (cached.dictResolvedBatchEpoch != currentEpoch) {
                int negCount = 0;
                int vanillaCount = 0;
                final int n = cached.count;
                for (int i = 0; i < n; i++) {
                    final ServerPlayer p = cached.players[i];
                    final Connection conn = cached.connections[i];
                    final Channel ch = cached.channels[i];
                    if (p != null && !p.isShardReplica && conn != null && ch != null
                        && DictEntityWaveCodec.isNegotiated(p.getUUID())) {
                        final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                        if (st.activeInEpoch && !st.hasInterceptor) {
                            batch.dictWaveBatch.registerTarget(cached.viewers[i]);
                            negCount++;
                            continue;
                        }
                    }
                    vanillaCount++;
                }
                cached.dictResolvedBatchEpoch = currentEpoch;
                cached.dictAllNegotiated = (negCount > 0 && vanillaCount == 0);
                cached.dictAnyNegotiated = (negCount > 0);
            }
            if (!cached.dictAnyNegotiated) {
                return false;
            }
            if (!this.recordDictPacketOrBody(entity, packet, batch)) {
                return false;
            }
            if (cached.dictAllNegotiated) {
                return true;
            }
            // Mixed crowd: deliver vanilla only to non-negotiated or intercepted viewers.
            final int n = cached.count;
            for (int i = 0; i < n; i++) {
                final ServerPlayer p = cached.players[i];
                final Connection conn = cached.connections[i];
                final Channel ch = cached.channels[i];
                boolean handled = false;
                if (p != null && !p.isShardReplica && conn != null && ch != null
                    && DictEntityWaveCodec.isNegotiated(p.getUUID())) {
                    final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                    if (st.activeInEpoch && !st.hasInterceptor) {
                        handled = true;
                    }
                }
                if (!handled && cached.viewers[i] != null) {
                    cached.viewers[i].send(packet);
                }
            }
            return true;
        }
        int negCount = 0;
        int vanillaCount = 0;
        for (final ServerPlayerConnection viewer : seenBy) {
            if (viewer == null) {
                continue;
            }
            final ServerPlayer p = viewer.getPlayer();
            if (p != null && !p.isShardReplica && p.connection != null
                && DictEntityWaveCodec.isNegotiated(p.getUUID())) {
                final Connection conn = p.connection.connection;
                final Channel ch = conn != null ? conn.channel : null;
                if (conn != null && ch != null) {
                    final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                    if (st.activeInEpoch && !st.hasInterceptor) {
                        negCount++;
                        continue;
                    }
                }
            }
            vanillaCount++;
        }
        if (negCount == 0) {
            return false;
        }
        if (!this.recordDictPacketOrBody(entity, packet, batch)) {
            return false;
        }
        if (vanillaCount == 0) {
            for (final ServerPlayerConnection viewer : seenBy) {
                if (viewer != null) {
                    batch.dictWaveBatch.registerTarget(viewer);
                }
            }
            return true;
        }
        for (final ServerPlayerConnection viewer : seenBy) {
            if (viewer == null) {
                continue;
            }
            final ServerPlayer p = viewer.getPlayer();
            boolean handledByDict = false;
            if (p != null && !p.isShardReplica && p.connection != null
                && DictEntityWaveCodec.isNegotiated(p.getUUID())) {
                final Connection conn = p.connection.connection;
                final Channel ch = conn != null ? conn.channel : null;
                if (conn != null && ch != null) {
                    final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                    if (st.activeInEpoch && !st.hasInterceptor) {
                        batch.dictWaveBatch.registerTarget(viewer);
                        handledByDict = true;
                    }
                }
            }
            if (!handledByDict) {
                viewer.send(packet);
            }
        }
        return true;
    }

    /**
     * 2-Pass Cubic-Cell SoA + Body-Dict + Compact Waypoint flush ({@code GL_ENT_V4}, {@code goldleaf-ADR-063}):
     * Pass 1 encodes each active {@code 32x32x32} entity cell ONCE into {@code cellSlab};
     * Pass 2 gathers only cubic-range visible cells per occupied viewer cell (with cell-level LOD),
     * pre-frames ONE zero-LZ {@code OP_WAVE_CUBIC} packet per viewer cell and ONE {@code OP_WAYPOINT_WAVE}
     * per region into {@code batch.framedSlab}, and fans out zero-copy slices via {@link EventLoopBucket}.
     */
    private void flushDictEntityWaveIntoBatch(final TrackerBatchState batch, final long currentEpoch) {
        final DictEntityWaveCodec.TickWaveBuilder dictBatch = batch.dictWaveBatch;
        final boolean hasEntityWork = dictBatch.targetCount() > 0
            && (dictBatch.recordCount() > 0 || dictBatch.bodyRefCount() > 0);
        final boolean hasWaypointWork = dictBatch.waypointTargetCount() > 0 && dictBatch.waypointCount() > 0;
        if (!hasEntityWork && !hasWaypointWork) {
            dictBatch.resetTick();
            return;
        }
        try {
            final int tickId = (int) batch.activeGameTime;
            final int localCrowdSize = Math.max(dictBatch.targetCount(), batch.lastTrackerRegionPlayers);
            final double rawUplinkHeadroom = OutboundBandwidthTelemetry.global().snapshot().globalSendHeadroom();
            final BroadcastLodController lod = batch.activeLod;
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final boolean predictiveQos = cfg != null && cfg.network != null && cfg.network.predictivePerClientQos;

            // Isolate goldleaf-net (GL_ENT_V4) viewers from vanilla-driven global uplink pressure
            // when all GL_ENT_V4 viewers in this region are comfortably inside their own fair-share
            // byte budget (T0), while still respecting CPU MSPT overload (goldleaf-ADR-063).
            byte maxModdedTier = RegionBandwidthLimiter.TIER_0_FULL;
            if (predictiveQos && hasEntityWork) {
                for (int t = 0, tc = dictBatch.targetCount(); t < tc; t++) {
                    final ServerPlayerConnection viewer = dictBatch.targetAt(t);
                    final ServerPlayer p = viewer != null ? viewer.getPlayer() : null;
                    final Connection conn = (p != null && p.connection != null) ? p.connection.connection : null;
                    if (conn != null && conn.goldleaf$broadcastState instanceof ChannelBroadcastState st
                        && st.qosTier > maxModdedTier) {
                        maxModdedTier = st.qosTier;
                    }
                }
            }
            final double uplinkHeadroom = (predictiveQos && maxModdedTier == RegionBandwidthLimiter.TIER_0_FULL)
                ? 1.0D
                : rawUplinkHeadroom;
            final boolean cpuOverloaded = lod != null
                && lod.mode() == BroadcastLodController.Mode.CROWD_LOD
                && lod.lastEwmaMspt() >= 30.0D;
            final int loadTier;
            if (predictiveQos && maxModdedTier == RegionBandwidthLimiter.TIER_0_FULL) {
                loadTier = cpuOverloaded ? (lod.isSevereLoad() ? 2 : 1) : 0;
            } else {
                loadTier = (lod != null && lod.mode() == BroadcastLodController.Mode.CROWD_LOD)
                    ? (lod.isSevereLoad() ? 2 : 1)
                    : (uplinkHeadroom < 0.25D ? 3 : (uplinkHeadroom < 0.50D ? 2 : (uplinkHeadroom < 0.80D ? 1 : 0)));
            }
            int deliveredCount = 0;
            long totalDeliveredBytes = 0L;

            if (hasEntityWork) {
                // Pass 1: encode each active 32x32x32 entity cell ONCE into reused cellSlab
                dictBatch.prepareEntityCells(tickId, localCrowdSize, uplinkHeadroom, loadTier);

                final int outerCellStride = loadTier >= 2 ? 4 : (loadTier == 1 ? 2 : 1);
                final int viewerCellCount = dictBatch.viewerCellCount();

                // Pass 2: one shared pre-framed OP_WAVE_CUBIC per occupied viewer cell
                for (int vc = 0; vc < viewerCellCount; vc++) {
                    final byte[] waveFrame = dictBatch.buildCubicWaveForViewerCell(
                        vc, tickId, outerCellStride, localCrowdSize, uplinkHeadroom, loadTier
                    );
                    if (waveFrame == null) {
                        continue;
                    }
                    final ClientboundCustomPayloadPacket wavePkt =
                        new ClientboundCustomPayloadPacket(new DiscardedPayload(DictEntityWaveCodec.CHANNEL_ID, waveFrame));

                    final boolean serialized = this.cachedPlayProtocol != null
                        && serializePlayPacketIntoScratch(this.cachedPlayProtocol, wavePkt, batch.serializeScratch);
                    if (!serialized) {
                        for (int t = dictBatch.viewerCellHead(vc); t >= 0; t = dictBatch.targetNext(t)) {
                            final ServerPlayerConnection viewer = dictBatch.targetAt(t);
                            if (viewer != null) {
                                viewer.send(wavePkt);
                                deliveredCount++;
                                totalDeliveredBytes += waveFrame.length;
                            }
                        }
                        continue;
                    }

                    int directThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
                    int directSlabOff = -1;
                    int directFramedLen = -1;
                    int storedThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
                    int storedSlabOff = -1;
                    int storedFramedLen = -1;
                    ClientboundCustomPayloadPacket legacyWavePkt = null;

                    try {
                        for (int t = dictBatch.viewerCellHead(vc); t >= 0; t = dictBatch.targetNext(t)) {
                            final ServerPlayerConnection viewer = dictBatch.targetAt(t);
                            if (viewer == null) {
                                continue;
                            }
                            final ServerPlayer p = viewer.getPlayer();
                            final Connection conn = (p != null && p.connection != null) ? p.connection.connection : null;
                            final Channel ch = conn != null ? conn.channel : null;
                            if (conn == null || ch == null) {
                                continue;
                            }
                            final DictEntityWaveCodec.ClientSession session = DictEntityWaveCodec.getClientSession(p.getUUID());
                            if (session != null && session.isLegacyChannel()) {
                                if (legacyWavePkt == null) {
                                    legacyWavePkt = new ClientboundCustomPayloadPacket(
                                        new DiscardedPayload(DictEntityWaveCodec.LEGACY_CHANNEL_ID, waveFrame)
                                    );
                                }
                                viewer.send(legacyWavePkt);
                                deliveredCount++;
                                totalDeliveredBytes += waveFrame.length;
                                continue;
                            }
                            final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                            if (!st.activeInEpoch || !st.canPreFrame || st.prependerCtx == null || st.hasInterceptor) {
                                viewer.send(wavePkt);
                                deliveredCount++;
                                totalDeliveredBytes += waveFrame.length;
                                continue;
                            }
                            final boolean useStoredZlib = session != null && session.prefersStoredZlib() && !session.allowsVarIntZeroBypass();
                            final int threshold = st.compressionThreshold;
                            final int slabOff;
                            final int framedLen;
                            if (useStoredZlib) {
                                if (storedFramedLen < 0 || storedThreshold != threshold) {
                                    storedSlabOff = batch.framedSlabLen;
                                    storedFramedLen = frameZeroLzWirePacketIntoBatch(batch.serializeScratch, threshold, true, batch);
                                    storedThreshold = threshold;
                                }
                                slabOff = storedSlabOff;
                                framedLen = storedFramedLen;
                            } else {
                                if (directFramedLen < 0 || directThreshold != threshold) {
                                    directSlabOff = batch.framedSlabLen;
                                    directFramedLen = frameZeroLzWirePacketIntoBatch(batch.serializeScratch, threshold, false, batch);
                                    directThreshold = threshold;
                                }
                                slabOff = directSlabOff;
                                framedLen = directFramedLen;
                            }
                            if (framedLen <= 0) {
                                viewer.send(wavePkt);
                                deliveredCount++;
                                totalDeliveredBytes += waveFrame.length;
                                continue;
                            }
                            final long packed = batch.getOrRegisterWaveViewer(st, ch, st.prependerCtx, st.batchEncryptCtx);
                            final EventLoopBucket bucket = batch.buckets[(int) (packed >>> 32)];
                            bucket.appendDeliveryForPacket((int) packed, slabOff, framedLen);
                            deliveredCount++;
                            totalDeliveredBytes += framedLen;
                        }
                    } finally {
                        batch.serializeScratch.clear();
                    }
                }
            }

            if (hasWaypointWork) {
                final byte[] wpFrame = dictBatch.buildWaypointWave(tickId, localCrowdSize, uplinkHeadroom, loadTier);
                if (wpFrame != null) {
                    final ClientboundCustomPayloadPacket wpPkt =
                        new ClientboundCustomPayloadPacket(new DiscardedPayload(DictEntityWaveCodec.CHANNEL_ID, wpFrame));
                    final int wpTargetCount = dictBatch.waypointTargetCount();
                    final boolean serialized = this.cachedPlayProtocol != null
                        && serializePlayPacketIntoScratch(this.cachedPlayProtocol, wpPkt, batch.serializeScratch);
                    if (!serialized) {
                        for (int i = 0; i < wpTargetCount; i++) {
                            final ServerPlayerConnection viewer = dictBatch.waypointTargetAt(i);
                            if (viewer != null) {
                                viewer.send(wpPkt);
                                deliveredCount++;
                                totalDeliveredBytes += wpFrame.length;
                            }
                        }
                    } else {
                        int directThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
                        int directSlabOff = -1;
                        int directFramedLen = -1;
                        int storedThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
                        int storedSlabOff = -1;
                        int storedFramedLen = -1;
                        ClientboundCustomPayloadPacket legacyWpPkt = null;
                        try {
                            for (int i = 0; i < wpTargetCount; i++) {
                                final ServerPlayerConnection viewer = dictBatch.waypointTargetAt(i);
                                if (viewer == null) {
                                    continue;
                                }
                                final ServerPlayer p = viewer.getPlayer();
                                final Connection conn = (p != null && p.connection != null) ? p.connection.connection : null;
                                final Channel ch = conn != null ? conn.channel : null;
                                if (conn == null || ch == null) {
                                    continue;
                                }
                                final DictEntityWaveCodec.ClientSession session = DictEntityWaveCodec.getClientSession(p.getUUID());
                                if (session != null && session.isLegacyChannel()) {
                                    if (legacyWpPkt == null) {
                                        legacyWpPkt = new ClientboundCustomPayloadPacket(
                                            new DiscardedPayload(DictEntityWaveCodec.LEGACY_CHANNEL_ID, wpFrame)
                                        );
                                    }
                                    viewer.send(legacyWpPkt);
                                    deliveredCount++;
                                    totalDeliveredBytes += wpFrame.length;
                                    continue;
                                }
                                final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                                if (!st.activeInEpoch || !st.canPreFrame || st.prependerCtx == null || st.hasInterceptor) {
                                    viewer.send(wpPkt);
                                    deliveredCount++;
                                    totalDeliveredBytes += wpFrame.length;
                                    continue;
                                }
                                final boolean useStoredZlib = session != null && session.prefersStoredZlib() && !session.allowsVarIntZeroBypass();
                                final int threshold = st.compressionThreshold;
                                final int slabOff;
                                final int framedLen;
                                if (useStoredZlib) {
                                    if (storedFramedLen < 0 || storedThreshold != threshold) {
                                        storedSlabOff = batch.framedSlabLen;
                                        storedFramedLen = frameZeroLzWirePacketIntoBatch(batch.serializeScratch, threshold, true, batch);
                                        storedThreshold = threshold;
                                    }
                                    slabOff = storedSlabOff;
                                    framedLen = storedFramedLen;
                                } else {
                                    if (directFramedLen < 0 || directThreshold != threshold) {
                                        directSlabOff = batch.framedSlabLen;
                                        directFramedLen = frameZeroLzWirePacketIntoBatch(batch.serializeScratch, threshold, false, batch);
                                        directThreshold = threshold;
                                    }
                                    slabOff = directSlabOff;
                                    framedLen = directFramedLen;
                                }
                                if (framedLen <= 0) {
                                    viewer.send(wpPkt);
                                    deliveredCount++;
                                    totalDeliveredBytes += wpFrame.length;
                                    continue;
                                }
                                final long packed = batch.getOrRegisterWaveViewer(st, ch, st.prependerCtx, st.batchEncryptCtx);
                                final EventLoopBucket bucket = batch.buckets[(int) (packed >>> 32)];
                                bucket.appendDeliveryForPacket((int) packed, slabOff, framedLen);
                                deliveredCount++;
                                totalDeliveredBytes += framedLen;
                            }
                        } finally {
                            batch.serializeScratch.clear();
                        }
                    }
                }
            }

            dictBatch.recordWaveMetrics(deliveredCount, totalDeliveredBytes);
        } finally {
            dictBatch.resetTick();
        }
    }

    private boolean tryBroadcastChunkProxyFanOut(
        final Entity entity,
        final NearbyPlayers.TrackedChunk verifiedChunk,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        ChunkProxyFanOutGroup fanGroup = batch.findFanOutGroupForChunk(verifiedChunk);
        if (fanGroup == null) {
            fanGroup = buildChunkProxyFanOutGroup(verifiedChunk, batch, currentEpoch);
            batch.mapChunkToFanOutGroup(verifiedChunk, fanGroup);
        }
        if (!fanGroup.eligible || fanGroup.capableUuids == null || fanGroup.carrier == null) {
            return false;
        }

        final byte[] rawBytes;
        if (this.cachedPlayProtocol != null) {
            if (!serializePlayPacketIntoScratch(this.cachedPlayProtocol, packet, batch.serializeScratch)) {
                return false;
            }
            try {
                final int len = batch.serializeScratch.readableBytes();
                if (len <= 0) {
                    return false;
                }
                rawBytes = new byte[len];
                batch.serializeScratch.getBytes(batch.serializeScratch.readerIndex(), rawBytes);
            } finally {
                batch.serializeScratch.clear();
            }
        } else {
            final ByteBuf serialized = this.packetSerializer.apply(packet);
            if (serialized == null) {
                return false;
            }
            try {
                final int len = serialized.readableBytes();
                if (len <= 0) {
                    return false;
                }
                rawBytes = new byte[len];
                serialized.getBytes(serialized.readerIndex(), rawBytes);
            } finally {
                ReferenceCountUtil.safeRelease(serialized);
            }
        }

        final java.util.UUID excludeSelf = (entity instanceof ServerPlayer selfPlayer) ? selfPlayer.getUUID() : null;
        batch.entityFanOutBatch.enqueue(
            fanGroup.capableUuids,
            fanGroup.capableCount,
            excludeSelf,
            fanGroup.carrier,
            rawBytes,
            fanGroup.minMaxWaveBytes
        );

        // Deliver directly to any non-Quicksilver or intercepted viewers in this chunk (S-004).
        if (fanGroup.fallbackCount > 0 && fanGroup.fallbackConns != null) {
            for (int i = 0; i < fanGroup.fallbackCount; i++) {
                if (fanGroup.fallbackPlayers != null && fanGroup.fallbackPlayers[i] == entity) {
                    continue;
                }
                final ServerPlayerConnection fb = fanGroup.fallbackConns[i];
                if (fb != null) {
                    fb.send(packet);
                }
            }
        }
        return true;
    }

    private static ChunkProxyFanOutGroup buildChunkProxyFanOutGroup(
        final NearbyPlayers.TrackedChunk verifiedChunk,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        final ReferenceList<ServerPlayer> chunkPlayers = verifiedChunk.getPlayers(NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        if (chunkPlayers == null) {
            return ChunkProxyFanOutGroup.INELIGIBLE;
        }
        final int totalPlayers = chunkPlayers.size();
        final int minViewers = QuicksilverEntityFanOutSender.minViewers();
        if (totalPlayers < minViewers) {
            return ChunkProxyFanOutGroup.INELIGIBLE;
        }
        final QuicksilverEntityFanOutSender fanOut = QuicksilverEntityFanOutSender.global();
        final ServerPlayer[] rawPlayers = chunkPlayers.getRawDataUnchecked();
        batch.ensureViewerCapacity(totalPlayers);
        final java.util.UUID[] uuids = batch.fanOutUuidScratch;
        final ServerPlayerConnection[] fallbackConns = batch.viewerScratch;
        ServerPlayer[] fallbackPlayers = null;
        int capableCount = 0;
        int fallbackCount = 0;
        ServerPlayerConnection carrier = null;
        int minMaxWave = QuicksilverEntityFanOutSender.DEFAULT_MAX_WAVE_BYTES;

        try {
            for (int i = 0; i < totalPlayers; i++) {
                final ServerPlayer p = rawPlayers[i];
                if (p == null || p.isShardReplica || p.connection == null) {
                    continue;
                }
                final Connection conn = p.connection.connection;
                final Channel ch = conn != null ? conn.channel : null;
                boolean okForFanOut = false;
                if (conn != null && ch != null) {
                    final ChannelBroadcastState st = resolveConnectionState(conn, ch, currentEpoch);
                    if (st.activeInEpoch && !st.hasInterceptor) {
                        final java.util.UUID pid = p.getUUID();
                        if (fanOut.isCapable(pid)) {
                            uuids[capableCount++] = pid;
                            if (carrier == null) {
                                carrier = p.connection;
                            }
                            final int mw = fanOut.maxWaveBytes(pid);
                            if (mw < minMaxWave) {
                                minMaxWave = mw;
                            }
                            okForFanOut = true;
                        }
                    }
                }
                if (!okForFanOut) {
                    if (fallbackPlayers == null) {
                        fallbackPlayers = new ServerPlayer[totalPlayers];
                    }
                    fallbackPlayers[fallbackCount] = p;
                    fallbackConns[fallbackCount++] = p.connection;
                }
            }
            if (capableCount < minViewers || carrier == null) {
                return ChunkProxyFanOutGroup.INELIGIBLE;
            }
            final java.util.UUID[] groupUuids = Arrays.copyOf(uuids, capableCount);
            final ServerPlayer[] fbPlayers = fallbackCount > 0 && fallbackPlayers != null
                ? Arrays.copyOf(fallbackPlayers, fallbackCount)
                : null;
            final ServerPlayerConnection[] fbConns = fallbackCount > 0
                ? Arrays.copyOf(fallbackConns, fallbackCount)
                : null;
            return new ChunkProxyFanOutGroup(
                true, groupUuids, capableCount, carrier, minMaxWave, fbPlayers, fbConns, fallbackCount
            );
        } finally {
            for (int i = 0; i < capableCount; i++) {
                uuids[i] = null;
            }
            for (int i = 0; i < fallbackCount; i++) {
                fallbackConns[i] = null;
            }
        }
    }

    private boolean tryBroadcastChunkLodPartition(
        final Entity entity,
        final NearbyPlayers.TrackedChunk verifiedChunk,
        final Packet<? super ClientGamePacketListener> packet,
        final byte pktKind,
        final BroadcastLodController lod,
        final boolean combatPinned,
        final boolean ring2Due,
        final boolean ring3Due,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        final ChunkLodPartition part = resolveOrBuildChunkLodPartition(
            verifiedChunk, entity.getBlockX() >> 4, entity.getBlockZ() >> 4, lod, combatPinned, batch, currentEpoch
        );
        if (part == null) {
            return false;
        }
        int dropped = 0;
        if (!ring2Due && part.ring2ViewerCount > 0) {
            dropped += part.ring2ViewerCount;
        }
        if (!ring3Due && part.ring3ViewerCount > 0) {
            dropped += part.ring3ViewerCount;
        }
        if (dropped > 0) {
            TOTAL_LOD_DROPPED_DELIVERIES.addAndGet(dropped);
        }

        final boolean sendR1 = part.ring1Group != null;
        final boolean sendR2 = ring2Due && part.ring2Group != null;
        final boolean sendR3 = ring3Due && part.ring3Group != null;
        if (!sendR1 && !sendR2 && !sendR3) {
            return true;
        }

        if (sendR1 && !this.dispatchLodWaveGroup(entity, part.ring1Group, packet, batch, currentEpoch)) {
            return false;
        }
        if (sendR2 || sendR3) {
            final Packet<? super ClientGamePacketListener> decimatedPkt =
                pktKind == BroadcastLodController.PACKET_COSMETIC_POS
                    ? ClientboundEntityPositionSyncPacket.of(entity)
                    : packet;
            if (sendR2 && !this.dispatchLodWaveGroup(entity, part.ring2Group, decimatedPkt, batch, currentEpoch)) {
                return false;
            }
            if (sendR3 && !this.dispatchLodWaveGroup(entity, part.ring3Group, decimatedPkt, batch, currentEpoch)) {
                return false;
            }
        }
        return true;
    }

    private boolean dispatchLodWaveGroup(
        final Entity entity,
        final WaveViewerGroup group,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        final ServerPlayerConnection excludeSelfConn =
            entity instanceof ServerPlayer selfPlayer ? selfPlayer.connection : null;
        int excludeSlot = -1;
        int excludeLocalViewerId = -1;
        boolean excludeIsEligible = false;
        if (excludeSelfConn != null && entity instanceof ServerPlayer selfPlayer) {
            final Connection selfConn = selfPlayer.connection != null ? selfPlayer.connection.connection : null;
            if (selfConn != null && selfConn.goldleaf$broadcastState instanceof ChannelBroadcastState selfSt
                && selfSt.checkedEpoch == currentEpoch
                && selfSt.activeInEpoch
                && !selfSt.hasInterceptor
                && selfSt.encoderCtx != null) {
                final long selfPacked = batch.findWaveViewer(selfSt);
                if (selfPacked >= 0L) {
                    final int selfSlot = (int) (selfPacked >>> 32);
                    final int selfLocalId = (int) selfPacked;
                    if (group.containsMember(selfSlot, selfLocalId)) {
                        excludeSlot = selfSlot;
                        excludeLocalViewerId = selfLocalId;
                        excludeIsEligible = true;
                    }
                }
                if (!excludeIsEligible && group.fallbackCount > 0 && group.fallbackViewers != null) {
                    for (int i = 0; i < group.fallbackCount; i++) {
                        if (group.fallbackViewers[i] == excludeSelfConn && group.fallbackStates != null && group.fallbackStates[i] != null) {
                            excludeIsEligible = true;
                            break;
                        }
                    }
                }
            }
        }

        final int effectiveEligible = group.totalEligibleCount - (excludeIsEligible ? 1 : 0);
        if (effectiveEligible <= 0 && group.fallbackCount == 0) {
            return true;
        }
        if (group.bucketCount == 0) {
            // Ring consists solely of interceptor/fallback viewers (e.g. GrimAC, ADR-009): deliver per-player fail-closed.
            for (int i = 0; i < group.fallbackCount; i++) {
                final ServerPlayerConnection fbViewer = group.fallbackViewers != null ? group.fallbackViewers[i] : null;
                if (fbViewer != null && fbViewer != excludeSelfConn) {
                    fbViewer.send(packet);
                }
            }
            return true;
        }

        final ByteBuf payload;
        final boolean releasePayload;
        if (this.cachedPlayProtocol != null) {
            if (!serializePlayPacketIntoScratch(this.cachedPlayProtocol, packet, batch.serializeScratch)) {
                return false;
            }
            payload = batch.serializeScratch;
            releasePayload = false;
        } else {
            try {
                payload = this.packetSerializer.apply(packet);
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("SharedBroadcastPacketEncoder failed to serialize LOD partition packet {}; falling back", packet.getClass().getName(), t);
                return false;
            }
            if (payload == null) {
                return false;
            }
            releasePayload = true;
        }

        try {
            final int slabOffset = batch.framedSlabLen;
            final int framedLen = frameWirePacketIntoBatch(payload, group.primaryThreshold, batch);
            if (framedLen <= 0) {
                return false;
            }
            for (int s = 0; s < group.bucketCount; s++) {
                final int slot = group.eventLoopSlots[s];
                final int exclId = slot == excludeSlot ? excludeLocalViewerId : -1;
                batch.buckets[slot].appendGroupPacket(group.bucketGroupIds[s], slabOffset, framedLen, exclId);
            }
            if (group.fallbackCount > 0 && group.fallbackViewers != null) {
                ByteBuf fallbackSharedBuf = null;
                try {
                    for (int i = 0; i < group.fallbackCount; i++) {
                        final ServerPlayerConnection fbViewer = group.fallbackViewers[i];
                        if (fbViewer == null || fbViewer == excludeSelfConn) {
                            continue;
                        }
                        final Channel fbCh = group.fallbackChannels != null ? group.fallbackChannels[i] : null;
                        final ChannelBroadcastState fbSt = group.fallbackStates != null ? group.fallbackStates[i] : null;
                        if (fbCh != null && fbSt != null) {
                            if (fallbackSharedBuf == null) {
                                fallbackSharedBuf = ByteBufAllocator.DEFAULT.ioBuffer(payload.readableBytes());
                                fallbackSharedBuf.writeBytes(payload, payload.readerIndex(), payload.readableBytes());
                            }
                            writeFallbackSlice(fbCh, fbSt, fallbackSharedBuf, group.fallbackViewers, i, packet);
                        } else {
                            fbViewer.send(packet);
                        }
                    }
                } finally {
                    if (fallbackSharedBuf != null) {
                        ReferenceCountUtil.safeRelease(fallbackSharedBuf);
                    }
                }
            }
            return true;
        } finally {
            if (releasePayload) {
                ReferenceCountUtil.safeRelease(payload);
            } else {
                batch.serializeScratch.clear();
            }
        }
    }

    private static @Nullable ChunkLodPartition resolveOrBuildChunkLodPartition(
        final NearbyPlayers.TrackedChunk verifiedChunk,
        final int chunkX,
        final int chunkZ,
        final BroadcastLodController lod,
        final boolean combatPinned,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        final double losslessRadiusSq = combatPinned ? lod.combatPinRadiusSq() : lod.ring1RadiusSq();
        final double ring2RadiusSq = lod.ring2RadiusSq();
        final ChunkLodPartition existing = batch.findLodPartitionForChunk(verifiedChunk, combatPinned);
        if (existing != null
            && existing.losslessRadiusSq == losslessRadiusSq
            && existing.ring2RadiusSq == ring2RadiusSq) {
            return existing;
        }
        final ca.spottedleaf.moonrise.common.list.ReferenceList<ServerPlayer> players =
            verifiedChunk.getPlayers(NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        if (players == null || players.size() == 0) {
            return null;
        }
        final ServerPlayer[] playersRaw = players.getRawDataUnchecked();
        final int playerCount = players.size();
        batch.ensureViewerCapacity(playerCount);
        final ServerPlayerConnection[] allViewers = batch.viewerScratch;
        final Channel[] allChannels = batch.channelScratch;
        final ChannelBroadcastState[] allStates = batch.stateScratch;
        final byte[] rings = new byte[playerCount];

        final double chunkMinX = chunkX << 4;
        final double chunkMaxX = chunkMinX + 16.0D;
        final double chunkMinZ = chunkZ << 4;
        final double chunkMaxZ = chunkMinZ + 16.0D;

        int resolvedCount = 0;
        int r1Count = 0, r2Count = 0, r3Count = 0;
        try {
            for (int i = 0; i < playerCount; i++) {
                final ServerPlayer player = playersRaw[i];
                if (player == null || player.isShardReplica || player.connection == null) {
                    continue;
                }
                Channel ch = null;
                ChannelBroadcastState st = null;
                final Connection conn = player.connection.connection;
                if (conn != null) {
                    final Channel candidate = conn.channel;
                    if (candidate != null) {
                        try {
                            final ChannelBroadcastState resolved = resolveConnectionState(conn, candidate, currentEpoch);
                            if (resolved.activeInEpoch && !resolved.hasInterceptor && resolved.encoderCtx != null) {
                                ch = candidate;
                                st = resolved;
                                final ChannelHandlerContext prependerCtx = resolved.prependerCtx;
                                if (resolved.canPreFrame && prependerCtx != null) {
                                    batch.getOrRegisterWaveViewer(resolved, candidate, prependerCtx, resolved.batchEncryptCtx);
                                }
                            }
                        } catch (final Throwable t) {
                            if (t instanceof Error err) {
                                throw err;
                            }
                            LOGGER.warn("Falling back to Ring-1 delivery after LOD partition channel inspection error", t);
                        }
                    }
                }
                final byte ring;
                if (ch == null || st == null) {
                    // Interceptor / non-eligible channels stay in lossless Ring 1 (GrimAC/PacketEvents, ADR-009).
                    ring = BroadcastLodController.RING_1;
                } else {
                    final double px = player.getX();
                    final double pz = player.getZ();
                    final double dx = px < chunkMinX ? (chunkMinX - px) : (px > chunkMaxX ? (px - chunkMaxX) : 0.0D);
                    final double dz = pz < chunkMinZ ? (chunkMinZ - pz) : (pz > chunkMaxZ ? (pz - chunkMaxZ) : 0.0D);
                    final double minDistSq = dx * dx + dz * dz;
                    if (minDistSq <= losslessRadiusSq) {
                        ring = BroadcastLodController.RING_1;
                    } else if (combatPinned || minDistSq <= ring2RadiusSq) {
                        ring = BroadcastLodController.RING_2;
                    } else {
                        ring = BroadcastLodController.RING_3;
                    }
                }
                allViewers[resolvedCount] = player.connection;
                allChannels[resolvedCount] = ch;
                allStates[resolvedCount] = st;
                rings[resolvedCount] = ring;
                if (ring == BroadcastLodController.RING_1) {
                    r1Count++;
                } else if (ring == BroadcastLodController.RING_2) {
                    r2Count++;
                } else {
                    r3Count++;
                }
                resolvedCount++;
            }

            final ChunkLodPartition built = new ChunkLodPartition();
            built.losslessRadiusSq = losslessRadiusSq;
            built.ring2RadiusSq = ring2RadiusSq;
            built.combatPinned = combatPinned;
            built.ring2ViewerCount = r2Count;
            built.ring3ViewerCount = r3Count;
            if (r1Count > 0) {
                built.ring1Group = buildRingWaveGroup(
                    allViewers, allChannels, allStates, rings, resolvedCount, BroadcastLodController.RING_1, r1Count, batch
                );
            }
            if (r2Count > 0) {
                built.ring2Group = buildRingWaveGroup(
                    allViewers, allChannels, allStates, rings, resolvedCount, BroadcastLodController.RING_2, r2Count, batch
                );
            }
            if (r3Count > 0) {
                built.ring3Group = buildRingWaveGroup(
                    allViewers, allChannels, allStates, rings, resolvedCount, BroadcastLodController.RING_3, r3Count, batch
                );
            }
            batch.mapChunkToLodPartition(verifiedChunk, combatPinned, built);
            return built;
        } finally {
            for (int i = 0; i < resolvedCount; i++) {
                allViewers[i] = null;
                allChannels[i] = null;
                allStates[i] = null;
            }
        }
    }

    private static WaveViewerGroup buildRingWaveGroup(
        final ServerPlayerConnection[] allViewers,
        final Channel[] allChannels,
        final ChannelBroadcastState[] allStates,
        final byte[] rings,
        final int totalCount,
        final int targetRing,
        final int ringSize,
        final TrackerBatchState batch
    ) {
        final ServerPlayerConnection[] viewers = batch.ring2ViewerScratch;
        final Channel[] channels = batch.ring2ChannelScratch;
        final ChannelBroadcastState[] states = batch.ring2StateScratch;
        int pos = 0;
        int totalEligible = 0;
        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int preFrameCount = 0;
        try {
            for (int i = 0; i < totalCount; i++) {
                if (rings[i] != targetRing) {
                    continue;
                }
                final ChannelBroadcastState st = allStates[i];
                viewers[pos] = allViewers[i];
                channels[pos] = allChannels[i];
                states[pos] = st;
                pos++;
                if (st != null) {
                    totalEligible++;
                    if (st.canPreFrame && st.prependerCtx != null) {
                        if (primaryThreshold == INELIGIBLE_COMPRESSION_THRESHOLD) {
                            primaryThreshold = st.compressionThreshold;
                        }
                        if (st.compressionThreshold == primaryThreshold) {
                            preFrameCount++;
                        }
                    }
                }
                if (pos == ringSize) {
                    break;
                }
            }
            return registerOrDeduplicateResolvedGroup(
                null, viewers, channels, states, pos, totalEligible, primaryThreshold, preFrameCount, batch
            );
        } finally {
            for (int i = 0; i < pos; i++) {
                viewers[i] = null;
                channels[i] = null;
                states[i] = null;
            }
        }
    }

    private boolean tryBroadcastWithLod(
        final Entity entity,
        final Set<ServerPlayerConnection> seenBy,
        final int viewerCount,
        final Packet<? super ClientGamePacketListener> packet,
        final byte pktKind,
        final BroadcastLodController lod,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        if (entity == null) {
            return false;
        }
        final boolean combatPinned = BroadcastLodController.isCombatOrVehiclePinned(entity);
        final int entityId = entity.getId();
        final long gameTime = batch.activeGameTime;
        final boolean perClientQos = batch.hasAnyPerClientThrottledViewer;
        final byte globalTier = lod.mode() == BroadcastLodController.Mode.CROWD_LOD
            ? (lod.isSevereLoad() ? RegionBandwidthLimiter.TIER_2_TIGHT : RegionBandwidthLimiter.TIER_1_MODERATE)
            : RegionBandwidthLimiter.TIER_0_FULL;
        final boolean ring2Due = lod.shouldDeliverToRing(BroadcastLodController.RING_2, entityId, gameTime, pktKind);
        final boolean ring3Due = lod.shouldDeliverToRing(BroadcastLodController.RING_3, entityId, gameTime, pktKind);
        final double ex = entity.getX();
        final double ez = entity.getZ();
        final boolean splitPosSync = pktKind == BroadcastLodController.PACKET_COSMETIC_POS;

        batch.ensureViewerCapacity(viewerCount);
        final ServerPlayerConnection[] r1Viewers = batch.viewerScratch;
        final Channel[] r1Channels = batch.channelScratch;
        final ChannelBroadcastState[] r1States = batch.stateScratch;
        final ServerPlayerConnection[] r2Viewers = batch.ring2ViewerScratch;
        final Channel[] r2Channels = batch.ring2ChannelScratch;
        final ChannelBroadcastState[] r2States = batch.ring2StateScratch;

        int r1Count = 0, r1Eligible = 0, r1PrimaryThresh = INELIGIBLE_COMPRESSION_THRESHOLD, r1PreFrame = 0;
        int r2Count = 0, r2Eligible = 0, r2PrimaryThresh = INELIGIBLE_COMPRESSION_THRESHOLD, r2PreFrame = 0;
        boolean r1WroteViewers = false;
        boolean r2WroteViewers = false;
        int dropped = 0;

        try {
            if (seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy
                && batch.depth > 0
                && canUseDenseBroadcastTable(versionedSeenBy, viewerCount, batch)) {
                final long[] seenBits = versionedSeenBy.goldleaf$getDenseBitsRaw();
                final ServerPlayerConnection[] dViewers = batch.denseViewers;
                final Channel[] dChannels = batch.denseEligibleChannels;
                final ChannelBroadcastState[] dStates = batch.denseEligibleStates;
                final double[] dPlayerX = batch.densePlayerX;
                final double[] dPlayerZ = batch.densePlayerZ;
                final double losslessRadiusSq = combatPinned ? lod.combatPinRadiusSq() : lod.ring1RadiusSq();
                final boolean omitEligibleViewers = this.cachedPlayProtocol != null;
                if (!perClientQos && !ring2Due && !ring3Due) {
                    for (int w = 0, wLen = seenBits.length; w < wLen; w++) {
                        long bits = seenBits[w];
                        final int base = w << 6;
                        while (bits != 0L) {
                            final int slot = base + Long.numberOfTrailingZeros(bits);
                            bits &= bits - 1L;
                            final Channel ch = dChannels[slot];
                            final ChannelBroadcastState st = dStates[slot];
                            if (ch != null) {
                                final double dx = dPlayerX[slot] - ex;
                                final double dz = dPlayerZ[slot] - ez;
                                if (dx * dx + dz * dz > losslessRadiusSq) {
                                    dropped++;
                                    continue;
                                }
                            }
                            if (!omitEligibleViewers || st == null) {
                                r1Viewers[r1Count] = dViewers[slot];
                                r1WroteViewers = true;
                            }
                            r1Channels[r1Count] = ch;
                            r1States[r1Count] = st;
                            r1Count++;
                            if (st != null) {
                                r1Eligible++;
                                if (st.canPreFrame && st.prependerCtx != null) {
                                    if (r1PrimaryThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                        r1PrimaryThresh = st.compressionThreshold;
                                    }
                                    if (st.compressionThreshold == r1PrimaryThresh) {
                                        r1PreFrame++;
                                    }
                                }
                            }
                        }
                    }
                } else {
                    for (int w = 0, wLen = seenBits.length; w < wLen; w++) {
                        long bits = seenBits[w];
                        final int base = w << 6;
                        while (bits != 0L) {
                            final int slot = base + Long.numberOfTrailingZeros(bits);
                            bits &= bits - 1L;
                            final Channel ch = dChannels[slot];
                            final ChannelBroadcastState st = dStates[slot];
                            int ring = BroadcastLodController.RING_1;
                            // Never decimate channels with active packet interceptors (e.g. GrimAC / PacketEvents, ADR-009).
                            if (ch != null) {
                                final double dx = dPlayerX[slot] - ex;
                                final double dz = dPlayerZ[slot] - ez;
                                if (perClientQos) {
                                    final byte viewerTier = st != null
                                        ? (byte) Math.max(globalTier, st.qosTier)
                                        : globalTier;
                                    if (viewerTier > RegionBandwidthLimiter.TIER_0_FULL) {
                                        ring = lod.ringForDistanceSqForTier(dx * dx + dz * dz, combatPinned, viewerTier);
                                        if (!BroadcastLodController.shouldDeliverToRingForTier(
                                            ring, entityId, gameTime, pktKind, viewerTier
                                        )) {
                                            dropped++;
                                            continue;
                                        }
                                    }
                                } else {
                                    ring = lod.ringForDistanceSq(dx * dx + dz * dz, combatPinned);
                                    if ((ring == BroadcastLodController.RING_2 && !ring2Due)
                                        || (ring == BroadcastLodController.RING_3 && !ring3Due)) {
                                        dropped++;
                                        continue;
                                    }
                                }
                            }
                            if (splitPosSync && ring != BroadcastLodController.RING_1) {
                                if (!omitEligibleViewers || st == null) {
                                    r2Viewers[r2Count] = dViewers[slot];
                                    r2WroteViewers = true;
                                }
                                r2Channels[r2Count] = ch;
                                r2States[r2Count] = st;
                                r2Count++;
                                if (st != null) {
                                    r2Eligible++;
                                    if (st.canPreFrame && st.prependerCtx != null) {
                                        if (r2PrimaryThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                            r2PrimaryThresh = st.compressionThreshold;
                                        }
                                        if (st.compressionThreshold == r2PrimaryThresh) {
                                            r2PreFrame++;
                                        }
                                    }
                                }
                            } else {
                                if (!omitEligibleViewers || st == null) {
                                    r1Viewers[r1Count] = dViewers[slot];
                                    r1WroteViewers = true;
                                }
                                r1Channels[r1Count] = ch;
                                r1States[r1Count] = st;
                                r1Count++;
                                if (st != null) {
                                    r1Eligible++;
                                    if (st.canPreFrame && st.prependerCtx != null) {
                                        if (r1PrimaryThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                            r1PrimaryThresh = st.compressionThreshold;
                                        }
                                        if (st.compressionThreshold == r1PrimaryThresh) {
                                            r1PreFrame++;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (seenBy instanceof ChunkMap.VersionedSeenBySet versionedSeenBy) {
                final SeenByBroadcastCache cached = getOrBuildSeenByCache(versionedSeenBy);
                cached.ensureStatesResolved(currentEpoch, batch.refreshedPlayersEpoch);
                final int cachedCount = Math.min(cached.count, r1Viewers.length);
                final double losslessRadiusSq = combatPinned ? lod.combatPinRadiusSq() : lod.ring1RadiusSq();
                final boolean omitEligibleViewers = this.cachedPlayProtocol != null;
                if (!perClientQos && !ring2Due && !ring3Due) {
                    for (int i = 0; i < cachedCount; i++) {
                        final ServerPlayer player = cached.players[i];
                        final Channel ch = cached.eligibleChannels[i];
                        final ChannelBroadcastState st = cached.eligibleStates[i];
                        if (player != null && ch != null) {
                            final double dx = player.getX() - ex;
                            final double dz = player.getZ() - ez;
                            if (dx * dx + dz * dz > losslessRadiusSq) {
                                dropped++;
                                continue;
                            }
                        }
                        if (!omitEligibleViewers || st == null) {
                            r1Viewers[r1Count] = cached.viewers[i];
                            r1WroteViewers = true;
                        }
                        r1Channels[r1Count] = ch;
                        r1States[r1Count] = st;
                        r1Count++;
                        if (st != null) {
                            r1Eligible++;
                            if (st.canPreFrame && st.prependerCtx != null) {
                                if (r1PrimaryThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                    r1PrimaryThresh = st.compressionThreshold;
                                }
                                if (st.compressionThreshold == r1PrimaryThresh) {
                                    r1PreFrame++;
                                }
                            }
                        }
                    }
                } else {
                    for (int i = 0; i < cachedCount; i++) {
                        final ServerPlayer player = cached.players[i];
                        final Channel ch = cached.eligibleChannels[i];
                        final ChannelBroadcastState st = cached.eligibleStates[i];
                        int ring = BroadcastLodController.RING_1;
                        // Never decimate channels with active packet interceptors (e.g. GrimAC / PacketEvents, ADR-009).
                        if (player != null && ch != null) {
                            final double dx = player.getX() - ex;
                            final double dz = player.getZ() - ez;
                            if (perClientQos) {
                                final byte viewerTier = st != null
                                    ? (byte) Math.max(globalTier, st.qosTier)
                                    : globalTier;
                                if (viewerTier > RegionBandwidthLimiter.TIER_0_FULL) {
                                    ring = lod.ringForDistanceSqForTier(dx * dx + dz * dz, combatPinned, viewerTier);
                                    if (!BroadcastLodController.shouldDeliverToRingForTier(
                                        ring, entityId, gameTime, pktKind, viewerTier
                                    )) {
                                        dropped++;
                                        continue;
                                    }
                                }
                            } else {
                                ring = lod.ringForDistanceSq(dx * dx + dz * dz, combatPinned);
                                if ((ring == BroadcastLodController.RING_2 && !ring2Due)
                                    || (ring == BroadcastLodController.RING_3 && !ring3Due)) {
                                    dropped++;
                                    continue;
                                }
                            }
                        }
                        if (splitPosSync && ring != BroadcastLodController.RING_1) {
                            if (!omitEligibleViewers || st == null) {
                                r2Viewers[r2Count] = cached.viewers[i];
                                r2WroteViewers = true;
                            }
                            r2Channels[r2Count] = ch;
                            r2States[r2Count] = st;
                            r2Count++;
                            if (st != null) {
                                r2Eligible++;
                                if (st.canPreFrame && st.prependerCtx != null) {
                                    if (r2PrimaryThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                        r2PrimaryThresh = st.compressionThreshold;
                                    }
                                    if (st.compressionThreshold == r2PrimaryThresh) {
                                        r2PreFrame++;
                                    }
                                }
                            }
                        } else {
                            if (!omitEligibleViewers || st == null) {
                                r1Viewers[r1Count] = cached.viewers[i];
                                r1WroteViewers = true;
                            }
                            r1Channels[r1Count] = ch;
                            r1States[r1Count] = st;
                            r1Count++;
                            if (st != null) {
                                r1Eligible++;
                                if (st.canPreFrame && st.prependerCtx != null) {
                                    if (r1PrimaryThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                        r1PrimaryThresh = st.compressionThreshold;
                                    }
                                    if (st.compressionThreshold == r1PrimaryThresh) {
                                        r1PreFrame++;
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                r1WroteViewers = true;
                r2WroteViewers = true;
                for (final ServerPlayerConnection viewer : seenBy) {
                    if (r1Count + r2Count >= r1Viewers.length) {
                        break;
                    }
                    final ServerPlayer player = viewer != null ? viewer.getPlayer() : null;
                    Channel ch = null;
                    ChannelBroadcastState st = null;
                    if (player != null && player.connection != null && player.connection.connection != null) {
                        final Connection conn = player.connection.connection;
                        final Channel candidate = conn.channel;
                        if (candidate != null) {
                            try {
                                final ChannelBroadcastState resolved = resolveConnectionState(conn, candidate, currentEpoch);
                                if (resolved.activeInEpoch && !resolved.hasInterceptor && resolved.encoderCtx != null) {
                                    ch = candidate;
                                    st = resolved;
                                }
                            } catch (final Throwable t) {
                                if (t instanceof Error err) {
                                    throw err;
                                }
                                LOGGER.warn("Falling back to per-player packet send after channel inspection error", t);
                            }
                        }
                    }
                    int ring = BroadcastLodController.RING_1;
                    // Never decimate channels with active packet interceptors (e.g. GrimAC / PacketEvents, ADR-009).
                    if (player != null && ch != null) {
                        final double dx = player.getX() - ex;
                        final double dz = player.getZ() - ez;
                        ring = lod.ringForDistanceSq(dx * dx + dz * dz, combatPinned);
                        if ((ring == BroadcastLodController.RING_2 && !ring2Due)
                            || (ring == BroadcastLodController.RING_3 && !ring3Due)) {
                            dropped++;
                            continue;
                        }
                    }
                    if (splitPosSync && ring != BroadcastLodController.RING_1) {
                        r2Viewers[r2Count] = viewer;
                        r2Channels[r2Count] = ch;
                        r2States[r2Count] = st;
                        r2Count++;
                        if (st != null) {
                            r2Eligible++;
                            if (st.canPreFrame && st.prependerCtx != null) {
                                if (r2PrimaryThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                    r2PrimaryThresh = st.compressionThreshold;
                                }
                                if (st.compressionThreshold == r2PrimaryThresh) {
                                    r2PreFrame++;
                                }
                            }
                        }
                    } else {
                        r1Viewers[r1Count] = viewer;
                        r1Channels[r1Count] = ch;
                        r1States[r1Count] = st;
                        r1Count++;
                        if (st != null) {
                            r1Eligible++;
                            if (st.canPreFrame && st.prependerCtx != null) {
                                if (r1PrimaryThresh == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                    r1PrimaryThresh = st.compressionThreshold;
                                }
                                if (st.compressionThreshold == r1PrimaryThresh) {
                                    r1PreFrame++;
                                }
                            }
                        }
                    }
                }
            }

            if (dropped > 0) {
                TOTAL_LOD_DROPPED_DELIVERIES.addAndGet(dropped);
            }
            if (r1Count == 0 && r2Count == 0) {
                return true;
            }

            if (r1Count > 0) {
                final boolean r1Ok = this.dispatchLodSubset(packet, r1Viewers, r1Channels, r1States, r1Count, r1Eligible, r1PrimaryThresh, r1PreFrame, batch, currentEpoch, r1WroteViewers);
                if (!r1Ok) {
                    for (final ServerPlayerConnection viewer : seenBy) {
                        if (viewer != null) {
                            if (batch.workerSliceMode) {
                                batch.recordDeferredFallback(viewer, packet);
                            } else {
                                viewer.send(packet);
                            }
                        }
                    }
                }
            }
            if (r2Count > 0) {
                final Packet<? super ClientGamePacketListener> syncPkt = ClientboundEntityPositionSyncPacket.of(entity);
                final boolean r2Ok = this.dispatchLodSubset(syncPkt, r2Viewers, r2Channels, r2States, r2Count, r2Eligible, r2PrimaryThresh, r2PreFrame, batch, currentEpoch, r2WroteViewers);
                if (!r2Ok) {
                    for (final ServerPlayerConnection viewer : seenBy) {
                        if (viewer != null) {
                            if (batch.workerSliceMode) {
                                batch.recordDeferredFallback(viewer, syncPkt);
                            } else {
                                viewer.send(syncPkt);
                            }
                        }
                    }
                }
            }
            this.sharedBroadcastCount.incrementAndGet();
            return true;
        } finally {
            if (r1Count > 0) {
                if (r1WroteViewers) {
                    Arrays.fill(r1Viewers, 0, r1Count, null);
                }
                Arrays.fill(r1Channels, 0, r1Count, null);
                Arrays.fill(r1States, 0, r1Count, null);
            }
            if (r2Count > 0) {
                if (r2WroteViewers) {
                    Arrays.fill(r2Viewers, 0, r2Count, null);
                }
                Arrays.fill(r2Channels, 0, r2Count, null);
                Arrays.fill(r2States, 0, r2Count, null);
            }
        }
    }

    private boolean dispatchLodSubset(
        final Packet<? super ClientGamePacketListener> packet,
        final ServerPlayerConnection[] viewers,
        final Channel[] channels,
        final ChannelBroadcastState[] states,
        final int count,
        final int eligibleCount,
        final int primaryThreshold,
        final int preFrameCount,
        final TrackerBatchState batch,
        final long currentEpoch,
        final boolean viewersPopulated
    ) {
        if (eligibleCount == 0) {
            if (!viewersPopulated) {
                return false;
            }
            for (int i = 0; i < count; i++) {
                if (batch.workerSliceMode) {
                    batch.recordDeferredFallback(viewers[i], packet);
                } else {
                    sendFallbackIfPresent(viewers, i, packet);
                }
            }
            return true;
        }
        if (this.cachedPlayProtocol != null) {
            if (!serializePlayPacketIntoScratch(this.cachedPlayProtocol, packet, batch.serializeScratch)) {
                if (!viewersPopulated) {
                    return false;
                }
                for (int i = 0; i < count; i++) {
                    if (batch.workerSliceMode) {
                        batch.recordDeferredFallback(viewers[i], packet);
                    } else {
                        sendFallbackIfPresent(viewers, i, packet);
                    }
                }
                return true;
            }
            try {
                final int slabOffset = batch.framedSlabLen;
                final int framedLen = preFrameCount > 0
                    ? frameWirePacketIntoBatch(batch.serializeScratch, primaryThreshold, batch)
                    : -1;
                final boolean canUsePreFramed = framedLen > 0;
                final boolean needsEncoderFallback = eligibleCount > (canUsePreFramed ? preFrameCount : 0);
                dispatchPreFramedOrFallback(
                    batch.serializeScratch,
                    channels,
                    states,
                    count,
                    viewers,
                    packet,
                    batch,
                    currentEpoch,
                    primaryThreshold,
                    slabOffset,
                    framedLen,
                    canUsePreFramed,
                    needsEncoderFallback
                );
                return true;
            } finally {
                batch.serializeScratch.clear();
            }
        } else {
            final ByteBuf sharedBuf = this.packetSerializer.apply(packet);
            if (sharedBuf == null) {
                if (!viewersPopulated) {
                    return false;
                }
                for (int i = 0; i < count; i++) {
                    sendFallbackIfPresent(viewers, i, packet);
                }
                return true;
            }
            try {
                final int slabOffset = batch.framedSlabLen;
                final int framedLen = preFrameCount > 0
                    ? frameWirePacketIntoBatch(sharedBuf, primaryThreshold, batch)
                    : -1;
                final boolean canUsePreFramed = framedLen > 0;
                final boolean needsEncoderFallback = eligibleCount > (canUsePreFramed ? preFrameCount : 0);
                dispatchPreFramedOrFallback(
                    sharedBuf,
                    channels,
                    states,
                    count,
                    viewers,
                    packet,
                    batch,
                    currentEpoch,
                    primaryThreshold,
                    slabOffset,
                    framedLen,
                    canUsePreFramed,
                    needsEncoderFallback
                );
                return true;
            } finally {
                ReferenceCountUtil.safeRelease(sharedBuf);
            }
        }
    }

    private static SeenByBroadcastCache getOrBuildSeenByCache(final ChunkMap.VersionedSeenBySet seenBy) {
        final int epoch = seenBy.mutationEpoch();
        final Object raw = seenBy.goldleaf$broadcastCache;
        if (raw instanceof SeenByBroadcastCache existing && existing.seenByEpoch == epoch) {
            return existing;
        }
        final int size = seenBy.size();
        final ServerPlayerConnection[] viewers = new ServerPlayerConnection[size];
        final ServerPlayer[] players = new ServerPlayer[size];
        final Connection[] connections = new Connection[size];
        final Channel[] channels = new Channel[size];
        final int count = seenBy.goldleaf$copyRawInto(viewers);
        for (int i = 0; i < count; i++) {
            final ServerPlayerConnection viewer = viewers[i];
            final ServerPlayer player = viewer != null ? viewer.getPlayer() : null;
            players[i] = player;
            if (player != null && player.connection != null && player.connection.connection != null) {
                final Connection conn = player.connection.connection;
                connections[i] = conn;
                channels[i] = conn.channel;
            }
        }
        final SeenByBroadcastCache built = new SeenByBroadcastCache(epoch, count, viewers, players, connections, channels);
        seenBy.goldleaf$broadcastCache = built;
        return built;
    }

    /**
     * Dispatches an eligible packet via a deduplicated tick-scoped {@link WaveViewerGroup} in
     * {@code O(eventLoopCount)} on the region tick thread.
     *
     * @return {@code 1} if delivered, {@code 0} if below threshold or serialization failed (caller
     *         should fall back to vanilla per-player send), or {@code -1} to fall through to Tier B
     */
    private static @Nullable WaveViewerGroup resolveOrBuildVerifiedGroup(
        final NearbyPlayers.TrackedChunk verifiedChunk,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        final WaveViewerGroup existing = batch.findGroupForChunk(verifiedChunk);
        if (existing != null) {
            return existing;
        }
        final ReferenceList<ServerPlayer> players =
            verifiedChunk.getPlayers(NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        if (players == null) {
            return null;
        }
        return buildOrDeduplicateGroup(verifiedChunk, players.getRawDataUnchecked(), players.size(), batch, currentEpoch);
    }

    private int tryBroadcastVerifiedGroup(
        final Entity entity,
        final NearbyPlayers.TrackedChunk verifiedChunk,
        final int threshold,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        final WaveViewerGroup group = resolveOrBuildVerifiedGroup(verifiedChunk, batch, currentEpoch);
        if (group == null) {
            return -1;
        }
        return this.tryBroadcastResolvedGroup(entity, group, threshold, packet, batch, currentEpoch);
    }

    private int tryBroadcastResolvedGroup(
        final Entity entity,
        final WaveViewerGroup group,
        final int threshold,
        final Packet<? super ClientGamePacketListener> packet,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {

        // Resolve optional self-exclusion (when entity is a ServerPlayer in its own chunk crowd).
        ServerPlayerConnection excludeSelfConn = null;
        int excludeSlot = -1;
        int excludeLocalViewerId = -1;
        boolean excludeIsEligible = false;
        if (entity instanceof ServerPlayer selfPlayer && !selfPlayer.isShardReplica && selfPlayer.connection != null) {
            excludeSelfConn = selfPlayer.connection;
            final Connection selfConn = selfPlayer.connection.connection;
            if (selfConn != null && selfConn.goldleaf$broadcastState instanceof ChannelBroadcastState selfSt
                && selfSt.checkedEpoch == currentEpoch
                && selfSt.activeInEpoch
                && !selfSt.hasInterceptor
                && selfSt.encoderCtx != null) {
                final long selfPacked = batch.findWaveViewer(selfSt);
                if (selfPacked >= 0L) {
                    final int selfSlot = (int) (selfPacked >>> 32);
                    final int selfLocalId = (int) selfPacked;
                    if (group.containsMember(selfSlot, selfLocalId)) {
                        excludeSlot = selfSlot;
                        excludeLocalViewerId = selfLocalId;
                        excludeIsEligible = true;
                    }
                }
                if (!excludeIsEligible && group.fallbackCount > 0 && group.fallbackViewers != null) {
                    for (int i = 0; i < group.fallbackCount; i++) {
                        if (group.fallbackViewers[i] == excludeSelfConn && group.fallbackStates != null && group.fallbackStates[i] != null) {
                            excludeIsEligible = true;
                            break;
                        }
                    }
                }
            }
        }

        final int effectiveEligible = group.totalEligibleCount - (excludeIsEligible ? 1 : 0);
        if (effectiveEligible < threshold) {
            return 0;
        }
        if (group.bucketCount == 0) {
            return -1;
        }

        final ByteBuf payload;
        final boolean releasePayload;
        if (this.cachedPlayProtocol != null) {
            if (!serializePlayPacketIntoScratch(this.cachedPlayProtocol, packet, batch.serializeScratch)) {
                return 0;
            }
            payload = batch.serializeScratch;
            releasePayload = false;
        } else {
            try {
                payload = this.packetSerializer.apply(packet);
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("SharedBroadcastPacketEncoder failed to serialize packet {}; falling back", packet.getClass().getName(), t);
                return 0;
            }
            if (payload == null) {
                return 0;
            }
            releasePayload = true;
        }

        try {
            final int slabOffset = batch.framedSlabLen;
            final int framedLen = frameWirePacketIntoBatch(payload, group.primaryThreshold, batch);
            if (framedLen <= 0) {
                return -1;
            }

            // O(eventLoopCount): append 1 group-exclude packet record per EventLoop bucket.
            for (int s = 0; s < group.bucketCount; s++) {
                final int slot = group.eventLoopSlots[s];
                final int exclId = slot == excludeSlot ? excludeLocalViewerId : -1;
                batch.buckets[slot].appendGroupPacket(group.bucketGroupIds[s], slabOffset, framedLen, exclId);
            }

            // Deliver to any mixed-interceptor or mismatched-threshold fallback viewers (fail-closed, S-004).
            if (group.fallbackCount > 0 && group.fallbackViewers != null) {
                ByteBuf fallbackSharedBuf = null;
                try {
                    for (int i = 0; i < group.fallbackCount; i++) {
                        final ServerPlayerConnection fbViewer = group.fallbackViewers[i];
                        if (fbViewer == null || fbViewer == excludeSelfConn) {
                            continue;
                        }
                        final Channel fbCh = group.fallbackChannels != null ? group.fallbackChannels[i] : null;
                        final ChannelBroadcastState fbSt = group.fallbackStates != null ? group.fallbackStates[i] : null;
                        if (fbCh != null && fbSt != null) {
                            if (fallbackSharedBuf == null) {
                                fallbackSharedBuf = ByteBufAllocator.DEFAULT.ioBuffer(payload.readableBytes());
                                fallbackSharedBuf.writeBytes(payload, payload.readerIndex(), payload.readableBytes());
                            }
                            writeFallbackSlice(fbCh, fbSt, fallbackSharedBuf, group.fallbackViewers, i, packet);
                        } else {
                            fbViewer.send(packet);
                        }
                    }
                } finally {
                    if (fallbackSharedBuf != null) {
                        ReferenceCountUtil.safeRelease(fallbackSharedBuf);
                    }
                }
            }
            return 1;
        } finally {
            if (releasePayload) {
                ReferenceCountUtil.safeRelease(payload);
            } else {
                batch.serializeScratch.clear();
            }
        }
    }

    private static @Nullable WaveViewerGroup buildOrDeduplicateGroup(
        final NearbyPlayers.TrackedChunk chunk,
        final ServerPlayer[] playersRaw,
        final int playerCount,
        final TrackerBatchState batch,
        final long currentEpoch
    ) {
        if (playerCount <= 0) {
            return null;
        }
        batch.ensureViewerCapacity(playerCount);
        final ServerPlayerConnection[] viewers = batch.viewerScratch;
        final Channel[] channels = batch.channelScratch;
        final ChannelBroadcastState[] states = batch.stateScratch;

        int resolvedCount = 0;
        int totalEligible = 0;
        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int preFrameCount = 0;
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        try {
            for (int i = 0; i < playerCount; i++) {
                final ServerPlayer player = playersRaw[i];
                if (player == null || player.isShardReplica || player.connection == null) {
                    continue;
                }
                final double px = player.getX();
                final double pz = player.getZ();
                if (px < minX) {
                    minX = px;
                }
                if (px > maxX) {
                    maxX = px;
                }
                if (pz < minZ) {
                    minZ = pz;
                }
                if (pz > maxZ) {
                    maxZ = pz;
                }
                viewers[resolvedCount] = player.connection;
                Channel ch = null;
                ChannelBroadcastState st = null;
                final Connection conn = player.connection.connection;
                if (conn != null) {
                    final Channel candidate = conn.channel;
                    if (candidate != null) {
                        try {
                            final ChannelBroadcastState resolved = resolveConnectionState(conn, candidate, currentEpoch);
                            if (resolved.activeInEpoch && !resolved.hasInterceptor && resolved.encoderCtx != null) {
                                ch = candidate;
                                st = resolved;
                                totalEligible++;
                                final ChannelHandlerContext prependerCtx = resolved.prependerCtx;
                                if (resolved.canPreFrame && prependerCtx != null) {
                                    if (primaryThreshold == INELIGIBLE_COMPRESSION_THRESHOLD) {
                                        primaryThreshold = resolved.compressionThreshold;
                                    }
                                    if (resolved.compressionThreshold == primaryThreshold) {
                                        batch.getOrRegisterWaveViewer(resolved, candidate, prependerCtx, resolved.batchEncryptCtx);
                                        preFrameCount++;
                                    }
                                }
                            }
                        } catch (final Throwable t) {
                            if (t instanceof Error err) {
                                throw err;
                            }
                            LOGGER.warn("Falling back to per-player packet send after group channel inspection error", t);
                        }
                    }
                }
                channels[resolvedCount] = ch;
                states[resolvedCount] = st;
                resolvedCount++;
            }

            final WaveViewerGroup group = registerOrDeduplicateResolvedGroup(
                chunk, viewers, channels, states, resolvedCount, totalEligible, primaryThreshold, preFrameCount, batch
            );
            if (resolvedCount > 0 && !group.hasViewerBounds) {
                group.minViewerX = minX;
                group.maxViewerX = maxX;
                group.minViewerZ = minZ;
                group.maxViewerZ = maxZ;
                group.hasViewerBounds = true;
            }
            return group;
        } finally {
            for (int i = 0; i < resolvedCount; i++) {
                viewers[i] = null;
                channels[i] = null;
                states[i] = null;
            }
        }
    }

    /**
     * Builds (or deduplicates against an identical pure group in the current tick) a
     * {@link WaveViewerGroup} from already-resolved channel/state arrays. Shared by production
     * verified-chunk crowds and headless {@code Gate 1} unit tests.
     */
    static WaveViewerGroup registerOrDeduplicateResolvedGroup(
        final NearbyPlayers.@Nullable TrackedChunk chunk,
        final @Nullable ServerPlayerConnection @Nullable [] viewers,
        final Channel[] channels,
        final ChannelBroadcastState[] states,
        final int resolvedCount,
        final int totalEligible,
        final int primaryThreshold,
        final int preFrameCount,
        final TrackerBatchState batch
    ) {
        batch.ensureViewerCapacity(resolvedCount);
        final long[] packedPerViewer = batch.groupPackedScratch;
        final int totalBuckets = batch.bucketCount;
        final int[] countsPerSlot = new int[totalBuckets];
        int actualPreFrameCount = 0;
        long fpXor = 0L;
        long fpSum = 0L;
        for (int i = 0; i < resolvedCount; i++) {
            final ChannelBroadcastState st = states[i];
            long packed = -1L;
            if (st != null && st.canPreFrame && st.compressionThreshold == primaryThreshold && st.prependerCtx != null) {
                packed = batch.findWaveViewer(st);
            }
            packedPerViewer[i] = packed;
            if (packed >= 0L) {
                final int s = (int) (packed >>> 32);
                final int localId = (int) packed;
                countsPerSlot[s]++;
                actualPreFrameCount++;
                final long mix = mixViewerKey(s, localId);
                fpXor ^= mix;
                fpSum += mix;
            }
        }
        final int fallbackCount = resolvedCount - actualPreFrameCount;

        int activeSlots = 0;
        for (int s = 0; s < totalBuckets; s++) {
            if (countsPerSlot[s] > 0) {
                activeSlots++;
            }
        }

        final int[] slots = new int[activeSlots];
        final int[][] members = new int[activeSlots][];
        final int[] slotToIdx = new int[totalBuckets];
        Arrays.fill(slotToIdx, -1);
        int slotPos = 0;
        for (int s = 0; s < totalBuckets; s++) {
            if (countsPerSlot[s] > 0) {
                slots[slotPos] = s;
                members[slotPos] = new int[countsPerSlot[s]];
                slotToIdx[s] = slotPos;
                countsPerSlot[s] = 0;
                slotPos++;
            }
        }

        ServerPlayerConnection[] fbViewers = fallbackCount > 0 ? new ServerPlayerConnection[fallbackCount] : null;
        Channel[] fbChannels = fallbackCount > 0 ? new Channel[fallbackCount] : null;
        ChannelBroadcastState[] fbStates = fallbackCount > 0 ? new ChannelBroadcastState[fallbackCount] : null;
        int fbPos = 0;
        for (int i = 0; i < resolvedCount; i++) {
            final long packed = packedPerViewer[i];
            if (packed >= 0L) {
                final int s = (int) (packed >>> 32);
                final int idx = slotToIdx[s];
                members[idx][countsPerSlot[s]++] = (int) packed;
            } else if (fbViewers != null) {
                fbViewers[fbPos] = viewers != null ? viewers[i] : null;
                fbChannels[fbPos] = channels[i];
                fbStates[fbPos] = states[i];
                fbPos++;
            }
        }
        for (int idx = 0; idx < activeSlots; idx++) {
            Arrays.sort(members[idx]);
        }

        if (fallbackCount == 0) {
            for (int g = 0; g < batch.uniqueGroupCount; g++) {
                final WaveViewerGroup existing = batch.uniqueGroups[g];
                if (existing != null
                    && existing.matchesPureGroup(totalEligible, primaryThreshold, activeSlots, fpXor, fpSum, slots, members)) {
                    if (chunk != null) {
                        batch.mapChunkToGroup(chunk, existing);
                    }
                    return existing;
                }
            }
        }

        final WaveViewerGroup built = new WaveViewerGroup();
        built.totalEligibleCount = totalEligible;
        built.primaryThreshold = primaryThreshold;
        built.bucketCount = activeSlots;
        built.eventLoopSlots = slots;
        built.sortedMembers = members;
        built.fingerprintXor = fpXor;
        built.fingerprintSum = fpSum;
        built.fallbackCount = fallbackCount;
        built.fallbackViewers = fbViewers;
        built.fallbackChannels = fbChannels;
        built.fallbackStates = fbStates;
        built.bucketGroupIds = new int[activeSlots];
        built.memberBitsets = new long[activeSlots][];
        for (int idx = 0; idx < activeSlots; idx++) {
            final int slot = slots[idx];
            final int[] m = members[idx];
            built.bucketGroupIds[idx] = batch.buckets[slot].registerGroup(m);
            final int maxId = m[m.length - 1];
            final long[] bits = new long[(maxId >>> 6) + 1];
            for (int j = 0; j < m.length; j++) {
                final int vid = m[j];
                bits[vid >>> 6] |= (1L << vid);
            }
            built.memberBitsets[idx] = bits;
        }
        batch.recordUniqueGroup(built);
        if (chunk != null) {
            batch.mapChunkToGroup(chunk, built);
        }
        return built;
    }

    /**
     * Test helper exercising the exact {@link WaveViewerGroup} registration, cross-chunk
     * deduplication, bitset-guarded self-exclusion, and {@link EventLoopBroadcastWave} bulk-run
     * delivery over real Netty channels inside an active tracker batch.
     */
    static WaveViewerGroup registerGroupForTest(
        final Channel[] channels,
        final ChannelBroadcastState[] states,
        final int count
    ) {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        if (batch.depth <= 0) {
            throw new IllegalStateException("registerGroupForTest requires an active tracker batch");
        }
        final long currentEpoch = batch.batchEpoch;
        int totalEligible = 0;
        int primaryThreshold = INELIGIBLE_COMPRESSION_THRESHOLD;
        int preFrameCount = 0;
        for (int i = 0; i < count; i++) {
            final Channel ch = channels[i];
            final ChannelBroadcastState st = states[i];
            if (ch == null || st == null || !st.activeInEpoch || st.hasInterceptor || st.encoderCtx == null) {
                continue;
            }
            totalEligible++;
            final ChannelHandlerContext prependerCtx = st.prependerCtx;
            if (st.canPreFrame && prependerCtx != null) {
                if (primaryThreshold == INELIGIBLE_COMPRESSION_THRESHOLD) {
                    primaryThreshold = st.compressionThreshold;
                }
                if (st.compressionThreshold == primaryThreshold) {
                    batch.getOrRegisterWaveViewer(st, ch, prependerCtx, st.batchEncryptCtx);
                    preFrameCount++;
                }
            }
        }
        return registerOrDeduplicateResolvedGroup(
            null, null, channels, states, count, totalEligible, primaryThreshold, preFrameCount, batch
        );
    }

    static void dispatchGroupPayloadForTest(
        final ByteBuf payload,
        final WaveViewerGroup group,
        final @Nullable ChannelBroadcastState excludeState
    ) {
        final TrackerBatchState batch = TRACKER_BATCH.get();
        if (batch.depth <= 0) {
            throw new IllegalStateException("dispatchGroupPayloadForTest requires an active tracker batch");
        }
        final int slabOffset = batch.framedSlabLen;
        final int framedLen = frameWirePacketIntoBatch(payload, group.primaryThreshold, batch);
        if (framedLen <= 0) {
            throw new IllegalStateException("Failed to pre-frame test payload");
        }
        int excludeSlot = -1;
        int excludeId = -1;
        if (excludeState != null) {
            final long excludePacked = batch.findWaveViewer(excludeState);
            if (excludePacked >= 0L) {
                final int s = (int) (excludePacked >>> 32);
                final int id = (int) excludePacked;
                if (group.containsMember(s, id)) {
                    excludeSlot = s;
                    excludeId = id;
                }
            }
        }
        for (int s = 0; s < group.bucketCount; s++) {
            final int slot = group.eventLoopSlots[s];
            final int exclForSlot = slot == excludeSlot ? excludeId : -1;
            batch.buckets[slot].appendGroupPacket(group.bucketGroupIds[s], slabOffset, framedLen, exclForSlot);
        }
    }

    static int currentUniqueGroupCountForTest() {
        return TRACKER_BATCH.get().uniqueGroupCount;
    }

    private static long mixViewerKey(final int slot, final int localViewerId) {
        long z = (((long) slot) << 32) ^ (localViewerId & 0xFFFFFFFFL);
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /**
     * Generic, NMS-independent shared-buffer broadcast engine. Directly unit-testable under Netty
     * {@code ResourceLeakDetector.Level.PARANOID} ({@code goldleaf-ADR-009} §3.2–§3.3).
     *
     * <p>Encodes {@code packet} at most once when at least {@code threshold} unintercepted viewers
     * are present. Every intercepted viewer always uses {@code fallback}. All {@link ByteBuf}
     * references are strictly balanced on normal and exceptional exit paths ({@code S-002}).</p>
     */
    public static <C, P> BroadcastResult broadcastGeneric(
        final Collection<C> viewers,
        final P packet,
        final int threshold,
        final Predicate<P> eligibilityCheck,
        final ConnectionInterceptorGuard<C> interceptorGuard,
        final Function<P, @Nullable ByteBuf> serializer,
        final RetainedSliceSink<C> sharedSink,
        final PerPlayerFallback<C, P> fallback
    ) {
        Objects.requireNonNull(viewers, "viewers");
        Objects.requireNonNull(packet, "packet");
        Objects.requireNonNull(eligibilityCheck, "eligibilityCheck");
        Objects.requireNonNull(interceptorGuard, "interceptorGuard");
        Objects.requireNonNull(serializer, "serializer");
        Objects.requireNonNull(sharedSink, "sharedSink");
        Objects.requireNonNull(fallback, "fallback");

        final int viewerCount = viewers.size();
        if (threshold <= 0 || viewerCount < threshold || !eligibilityCheck.test(packet)) {
            return new BroadcastResult(false, 0, 0);
        }

        @SuppressWarnings("unchecked")
        final C[] snapshot = (C[]) new Object[viewerCount];
        final boolean[] intercepted = new boolean[viewerCount];
        int count = 0;
        int eligibleCount = 0;
        for (final C viewer : viewers) {
            if (count >= snapshot.length) {
                break;
            }
            snapshot[count] = viewer;
            final boolean isIntercepted = interceptorGuard.hasPerPlayerInterceptor(viewer);
            intercepted[count] = isIntercepted;
            if (!isIntercepted) {
                eligibleCount++;
            }
            count++;
        }
        if (eligibleCount < threshold) {
            return new BroadcastResult(false, 0, 0);
        }

        final ByteBuf sharedBuf;
        try {
            sharedBuf = serializer.apply(packet);
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("SharedBroadcastPacketEncoder failed to serialize packet {}; falling back", packet.getClass().getName(), t);
            return new BroadcastResult(false, 0, 0);
        }
        if (sharedBuf == null) {
            return new BroadcastResult(false, 0, 0);
        }

        int sharedDelivered = 0;
        int fallbackDelivered = 0;
        try {
            for (int i = 0; i < count; i++) {
                final C viewer = snapshot[i];
                if (intercepted[i]) {
                    fallback.sendPerPlayer(viewer, packet);
                    fallbackDelivered++;
                } else {
                    final ByteBuf slice = sharedBuf.retainedSlice();
                    try {
                        sharedSink.writeRetainedSlice(viewer, slice);
                        sharedDelivered++;
                    } catch (final Throwable t) {
                        ReferenceCountUtil.safeRelease(slice);
                        if (t instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("SharedBroadcastPacketEncoder slice sink failed; falling back for viewer", t);
                        fallback.sendPerPlayer(viewer, packet);
                        fallbackDelivered++;
                    }
                }
            }
        } finally {
            ReferenceCountUtil.safeRelease(sharedBuf);
        }
        return new BroadcastResult(true, sharedDelivered, fallbackDelivered);
    }

    /**
     * Convenience helper for allocating an immutable direct/heap buffer filled from raw bytes.
     */
    public static ByteBuf allocateBuffer(final ByteBufAllocator allocator, final byte[] payload) {
        final ByteBuf buf = allocator.buffer(payload.length);
        buf.writeBytes(payload);
        return buf;
    }

    public long sharedBroadcastCount() {
        return this.sharedBroadcastCount.get();
    }

    public long fallbackCount() {
        return this.fallbackCount.get();
    }
}
