package dev.leafcraft.goldleaf.lod;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.common.PlatformHooks;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.protocol.BuiltInTechnicalProtocolHandlers;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.papermc.paper.antixray.ChunkPacketBlockController;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 zero-hydration {@code .lca} LOD supply coordinator for {@code goldleaf:lod_v1}
 * ({@code goldleaf-ADR-052}).
 *
 * <p>Reuses GoldLeaf's off-tick {@link LcaRegionStorageProvider#readDirectOffHeapForVisualStream}
 * (VRAM + {@code .lca} storage), lock-free chunk mutation invalidation signals from
 * {@code GoldLeafWorkingSetPager#onChunkMutated}, and Folia-safe bounded async chunk loading
 * ({@link PlatformHooks#scheduleChunkLoad}) for opt-in distant generation ({@code S-002},
 * {@code S-004}, {@code S-005}, {@code F-001}..{@code F-003}).</p>
 *
 * @governedBy goldleaf-ADR-052
 * @trace S-002, S-004, S-005
 */
public final class GoldLeafLodService {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafLodService.class);
    private static final int MAX_EPOCH_ENTRIES_PER_DIM = 262_144;
    private static final int MAX_PENDING_INVALIDATIONS_PER_PLAYER = 512;
    private static final long OVERFLOW_WARN_INTERVAL_MS = 10_000L;

    private static final class DimensionEpochState {
        final AtomicLong nextEpoch = new AtomicLong(1L);
        volatile long floorEpoch = 1L;
        final ConcurrentHashMap<Long, Long> epochs = new ConcurrentHashMap<>();
        final Object resetLock = new Object();
    }

    private static final GoldLeafLodService GLOBAL = new GoldLeafLodService(
        () -> GoldLeafConfig.get().lod,
        () -> GoldLeafConfig.get().antiExploit.chunkGenHeapSoftRatio,
        new LiveServerBackend(),
        System::currentTimeMillis
    );

    public record PlayerViewContext(
        String dimensionKey,
        int centerChunkX,
        int centerChunkZ,
        int minSectionY,
        int maxSectionY,
        int minLightSection,
        int lightSectionCount,
        boolean hasSkyLight,
        boolean antiXrayActive,
        long serverRegistryHash64
    ) {
    }

    public interface SupplyBackend {
        @Nullable PlayerViewContext resolvePlayerContext(UUID playerId);

        boolean sendPayload(UUID playerId, String channelId, byte[] payload);

        LcaRegionFileStorage.PresenceState checkPresenceNonBlocking(String dimensionKey, int chunkX, int chunkZ);

        boolean isWithinWorldBorder(UUID playerId, int chunkX, int chunkZ);

        GoldLeafLodWireCodec.@Nullable ChunkDataFrame readAndEncodeOffTick(
            String dimensionKey,
            long sessionGen,
            int chunkX,
            int chunkZ,
            long epoch,
            byte format,
            byte detailHint,
            boolean surfaceOnly,
            PlayerViewContext ctx
        );

        boolean scheduleDistantGeneration(
            UUID playerId,
            String dimensionKey,
            long sessionGen,
            int chunkX,
            int chunkZ,
            long epoch,
            byte format,
            boolean surfaceOnly,
            boolean hasSkyLight,
            java.util.function.Consumer<GoldLeafLodWireCodec.@Nullable ChunkDataFrame> onCompleted
        );

        double heapUsedRatio();
    }

    /**
     * Smooth millisecond-refill token bucket avoiding coarse 1-second burst/stall cliffs
     * while preserving exact per-second ceilings ({@code S-002}, {@code S-004}).
     */
    private static final class TokenBudget {
        private long lastRefillMillis = Long.MIN_VALUE;
        private double availableTokens;

        synchronized boolean tryConsume(final long nowMillis, final long amount, final long limitPerSecond) {
            if (limitPerSecond <= 0L || amount > limitPerSecond) {
                return false;
            }
            if (this.lastRefillMillis == Long.MIN_VALUE) {
                this.lastRefillMillis = nowMillis;
                this.availableTokens = limitPerSecond;
            } else if (nowMillis > this.lastRefillMillis) {
                final long elapsedMs = nowMillis - this.lastRefillMillis;
                final double refill = (limitPerSecond * (double) elapsedMs) / 1000.0D;
                this.availableTokens = Math.min((double) limitPerSecond, this.availableTokens + refill);
                this.lastRefillMillis = nowMillis;
            } else if (nowMillis < this.lastRefillMillis) {
                this.lastRefillMillis = nowMillis;
            }
            if (this.availableTokens + 1.0e-9D < (double) amount) {
                return false;
            }
            this.availableTokens = Math.max(0.0D, this.availableTokens - (double) amount);
            return true;
        }
    }

    public static final class LodPlayerSession {
        private final UUID playerId;
        private final AtomicLong sessionGen = new AtomicLong(1L);
        private final AtomicInteger inFlight = new AtomicInteger();
        private final TokenBudget requestBudget = new TokenBudget();
        private final TokenBudget byteBudget = new TokenBudget();
        private final TokenBudget distantGenBudget = new TokenBudget();
        private final ConcurrentLinkedQueue<Long> pendingInvalidationKeys = new ConcurrentLinkedQueue<>();
        private final ConcurrentHashMap.KeySetView<Long, Boolean> queuedInvalidationSet = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean overflowResyncRequired = new AtomicBoolean(false);
        private final AtomicLong lastOverflowWarnMillis = new AtomicLong(Long.MIN_VALUE);

        private volatile String dimensionKey;
        private volatile int centerChunkX;
        private volatile int centerChunkZ;
        private volatile int negotiatedCapabilities;
        private volatile byte preferredFormat;
        private volatile int negotiatedRadiusChunks;
        private volatile int negotiatedMaxInflight;
        private volatile boolean distantGenAllowed;
        private volatile boolean realtimeUpdatesEnabled;
        private volatile boolean syncOnLoadEnabled;
        private volatile boolean surfaceOnly;

        LodPlayerSession(final UUID playerId, final String dimensionKey, final int cx, final int cz) {
            this.playerId = playerId;
            this.dimensionKey = dimensionKey;
            this.centerChunkX = cx;
            this.centerChunkZ = cz;
        }

        public long currentSessionGen() {
            return this.sessionGen.get();
        }

        public long bumpSessionGen() {
            return this.sessionGen.incrementAndGet();
        }

        public byte preferredFormat() {
            return this.preferredFormat;
        }

        public int negotiatedRadiusChunks() {
            return this.negotiatedRadiusChunks;
        }

        public int negotiatedCapabilities() {
            return this.negotiatedCapabilities;
        }

        public boolean distantGenAllowed() {
            return this.distantGenAllowed;
        }

        public boolean realtimeUpdatesEnabled() {
            return this.realtimeUpdatesEnabled;
        }

        public int inFlightCount() {
            return this.inFlight.get();
        }

        public boolean isOverflowResyncRequired() {
            return this.overflowResyncRequired.get();
        }
    }

    private final Supplier<GoldLeafConfig.Lod> configSupplier;
    private final Supplier<Double> heapSoftRatioSupplier;
    private final SupplyBackend backend;
    private final Supplier<Long> clockMillis;

    private final ConcurrentHashMap<UUID, LodPlayerSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DimensionEpochState> dimensionChunkEpochs = new ConcurrentHashMap<>();
    private final AtomicInteger globalInFlight = new AtomicInteger();
    private final AtomicInteger globalDistantGenInFlight = new AtomicInteger();
    private final AtomicLong totalChunksStreamed = new AtomicLong();
    private final AtomicLong totalUnchangedSkips = new AtomicLong();
    private final AtomicLong totalDistantGenQueued = new AtomicLong();
    private final AtomicLong totalInvalidationsSent = new AtomicLong();
    private final AtomicLong totalInvalidationOverflows = new AtomicLong();
    private final AtomicLong totalRateLimited = new AtomicLong();
    private final AtomicLong totalStaleDiscards = new AtomicLong();
    private volatile boolean hasActiveSessions = false;

    private final Object poolLock = new Object();
    private volatile @Nullable ExecutorService workers;
    private volatile int workerCount;

    public static GoldLeafLodService global() {
        return GLOBAL;
    }

    public static GoldLeafLodService createForTesting(
        final Supplier<GoldLeafConfig.Lod> configSupplier,
        final SupplyBackend backend,
        final Supplier<Long> clockMillis
    ) {
        return new GoldLeafLodService(configSupplier, () -> 0.75D, backend, clockMillis);
    }

    private GoldLeafLodService(
        final Supplier<GoldLeafConfig.Lod> configSupplier,
        final Supplier<Double> heapSoftRatioSupplier,
        final SupplyBackend backend,
        final Supplier<Long> clockMillis
    ) {
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
        this.heapSoftRatioSupplier = Objects.requireNonNull(heapSoftRatioSupplier, "heapSoftRatioSupplier");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    public boolean isEnabled() {
        final GoldLeafConfig.Lod cfg = this.configSupplier.get();
        return cfg != null && cfg.enabled;
    }

    public boolean hasActiveSessions() {
        return this.hasActiveSessions;
    }

    public @Nullable LodPlayerSession getSession(final UUID playerId) {
        return this.sessions.get(playerId);
    }

    public int activeSessionCount() {
        return this.sessions.size();
    }

    /**
     * Handles an incoming {@code goldleaf:lod_v1} custom payload on the player's owning region
     * thread ({@code F-001}..{@code F-003}).
     */
    public boolean handleIncomingPayload(final UUID playerId, final byte[] payload) {
        if (!isEnabled() || playerId == null || payload == null || payload.length == 0) {
            return false;
        }
        final byte opcode = GoldLeafLodWireCodec.peekOpcode(payload);
        return switch (opcode) {
            case GoldLeafLodWireCodec.OP_HELLO -> handleHello(playerId, payload);
            case GoldLeafLodWireCodec.OP_CHUNK_REQUEST_BATCH -> handleChunkRequestBatch(playerId, payload);
            case GoldLeafLodWireCodec.OP_CANCEL_REQUESTS -> handleCancel(playerId, payload);
            default -> false;
        };
    }

    private boolean handleHello(final UUID playerId, final byte[] payload) {
        final GoldLeafLodWireCodec.HelloPayload hello = GoldLeafLodWireCodec.decodeHello(payload);
        if (hello == null || hello.protocolVersion() != GoldLeafLodWireCodec.PROTOCOL_VERSION) {
            return false;
        }
        final PlayerViewContext ctx = this.backend.resolvePlayerContext(playerId);
        if (ctx == null) {
            return false;
        }
        final GoldLeafConfig.Lod cfg = this.configSupplier.get();

        final LodPlayerSession session = this.sessions.compute(playerId, (id, existing) -> {
            final LodPlayerSession s = existing != null
                ? existing
                : new LodPlayerSession(id, ctx.dimensionKey(), ctx.centerChunkX(), ctx.centerChunkZ());
            s.bumpSessionGen();
            s.dimensionKey = ctx.dimensionKey();
            s.centerChunkX = ctx.centerChunkX();
            s.centerChunkZ = ctx.centerChunkZ();
            s.pendingInvalidationKeys.clear();
            s.queuedInvalidationSet.clear();
            s.overflowResyncRequired.set(false);
            return s;
        });
        this.hasActiveSessions = !this.sessions.isEmpty();

        final boolean clientWantsLcaRaw = (hello.capabilities() & GoldLeafLodWireCodec.CAP_LCA_V3_RAW) != 0;
        final boolean registryMatch = ctx.serverRegistryHash64() != 0L
            && hello.blockStateRegistryHash64() == ctx.serverRegistryHash64();
        final byte preferredFormat = (clientWantsLcaRaw && registryMatch)
            ? GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW
            : GoldLeafLodWireCodec.FORMAT_VANILLA_SECTIONS;

        int negotiatedCaps = GoldLeafLodWireCodec.CAP_VANILLA_SECTIONS;
        if (preferredFormat == GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW) {
            negotiatedCaps |= GoldLeafLodWireCodec.CAP_LCA_V3_RAW;
        }
        final boolean realtime = cfg.realtimeUpdatesEnabled
            && (hello.capabilities() & GoldLeafLodWireCodec.CAP_REALTIME_DELTA) != 0;
        if (realtime) {
            negotiatedCaps |= GoldLeafLodWireCodec.CAP_REALTIME_DELTA;
        }
        final boolean distantGen = cfg.distantGenEnabled
            && (hello.capabilities() & GoldLeafLodWireCodec.CAP_DISTANT_GEN) != 0;
        if (distantGen) {
            negotiatedCaps |= GoldLeafLodWireCodec.CAP_DISTANT_GEN;
        }
        final boolean syncOnLoad = cfg.syncOnLoadEnabled
            && (hello.capabilities() & GoldLeafLodWireCodec.CAP_SYNC_ON_LOAD) != 0;
        if (syncOnLoad) {
            negotiatedCaps |= GoldLeafLodWireCodec.CAP_SYNC_ON_LOAD;
        }
        negotiatedCaps |= (hello.capabilities() & (GoldLeafLodWireCodec.CAP_CLIENT_VOXY | GoldLeafLodWireCodec.CAP_CLIENT_DH));

        final int effectiveRadius = Math.max(
            16,
            Math.min(
                cfg.maxRadiusChunks,
                hello.desiredRadiusChunks() > 0 ? hello.desiredRadiusChunks() : cfg.maxRadiusChunks
            )
        );
        final int effectiveInflight = Math.max(
            4,
            Math.min(
                cfg.maxInflightPerPlayer,
                hello.maxInflight() > 0 ? hello.maxInflight() : cfg.maxInflightPerPlayer
            )
        );
        final boolean surfaceOnly = cfg.surfaceOnlyWhenAntixray && ctx.antiXrayActive();

        session.negotiatedCapabilities = negotiatedCaps;
        session.preferredFormat = preferredFormat;
        session.negotiatedRadiusChunks = effectiveRadius;
        session.negotiatedMaxInflight = effectiveInflight;
        session.distantGenAllowed = distantGen;
        session.realtimeUpdatesEnabled = realtime;
        session.syncOnLoadEnabled = syncOnLoad;
        session.surfaceOnly = surfaceOnly;

        sendSessionConfig(playerId, session, ctx, cfg);
        return true;
    }

    private boolean sendSessionConfig(
        final UUID playerId,
        final LodPlayerSession session,
        final PlayerViewContext ctx,
        final GoldLeafConfig.Lod cfg
    ) {
        final GoldLeafLodWireCodec.SessionConfigPayload configMsg = new GoldLeafLodWireCodec.SessionConfigPayload(
            GoldLeafLodWireCodec.PROTOCOL_VERSION,
            session.negotiatedCapabilities,
            session.preferredFormat,
            ctx.dimensionKey(),
            ctx.minSectionY(),
            ctx.maxSectionY() - ctx.minSectionY() + 1,
            ctx.hasSkyLight(),
            session.negotiatedRadiusChunks,
            session.negotiatedMaxInflight,
            cfg.maxBatchSize,
            cfg.maxRequestsPerSecondPerPlayer,
            session.distantGenAllowed,
            session.realtimeUpdatesEnabled,
            session.surfaceOnly,
            ctx.serverRegistryHash64(),
            session.currentSessionGen()
        );
        return this.backend.sendPayload(
            playerId,
            GoldLeafLodWireCodec.CHANNEL_ID,
            GoldLeafLodWireCodec.encodeSessionConfig(configMsg)
        );
    }

    private boolean handleCancel(final UUID playerId, final byte[] payload) {
        final GoldLeafLodWireCodec.CancelRequestsPayload cancel = GoldLeafLodWireCodec.decodeCancelRequests(payload);
        if (cancel == null) {
            return false;
        }
        final LodPlayerSession session = this.sessions.get(playerId);
        if (session != null) {
            session.bumpSessionGen();
            session.pendingInvalidationKeys.clear();
            session.queuedInvalidationSet.clear();
            session.overflowResyncRequired.set(false);
        }
        return true;
    }

    private boolean handleChunkRequestBatch(final UUID playerId, final byte[] payload) {
        final LodPlayerSession session = this.sessions.get(playerId);
        if (session == null) {
            return false;
        }
        final GoldLeafConfig.Lod cfg = this.configSupplier.get();
        final GoldLeafLodWireCodec.ChunkRequestBatch batch =
            GoldLeafLodWireCodec.decodeChunkRequestBatch(payload, cfg.maxBatchSize);
        if (batch == null) {
            return false;
        }
        final long activeGen = session.currentSessionGen();
        if (batch.sessionGen() != activeGen) {
            this.totalStaleDiscards.incrementAndGet();
            return true;
        }
        final PlayerViewContext ctx = this.backend.resolvePlayerContext(playerId);
        if (ctx == null) {
            return false;
        }
        if (!Objects.equals(session.dimensionKey, ctx.dimensionKey())) {
            session.bumpSessionGen();
            session.dimensionKey = ctx.dimensionKey();
            session.centerChunkX = ctx.centerChunkX();
            session.centerChunkZ = ctx.centerChunkZ();
            return true;
        }
        session.centerChunkX = ctx.centerChunkX();
        session.centerChunkZ = ctx.centerChunkZ();

        final long nowMillis = this.clockMillis.get();
        final List<GoldLeafLodWireCodec.ChunkStatusEntry> statusReplies = new ArrayList<>();

        for (final GoldLeafLodWireCodec.ChunkRequestEntry req : batch.entries()) {
            final int cx = req.chunkX();
            final int cz = req.chunkZ();
            final int dist = Math.max(Math.abs(cx - ctx.centerChunkX()), Math.abs(cz - ctx.centerChunkZ()));
            if (dist > session.negotiatedRadiusChunks || !this.backend.isWithinWorldBorder(playerId, cx, cz)) {
                statusReplies.add(new GoldLeafLodWireCodec.ChunkStatusEntry(
                    cx, cz, GoldLeafLodWireCodec.STATUS_OUT_OF_BOUNDS, 0L
                ));
                continue;
            }
            if (!session.requestBudget.tryConsume(nowMillis, 1L, cfg.maxRequestsPerSecondPerPlayer)) {
                this.totalRateLimited.incrementAndGet();
                statusReplies.add(new GoldLeafLodWireCodec.ChunkStatusEntry(
                    cx, cz, GoldLeafLodWireCodec.STATUS_RATE_LIMITED, 0L
                ));
                continue;
            }

            final long chunkKey = CoordinateUtils.getChunkKey(cx, cz);
            final long serverEpoch = currentEpoch(ctx.dimensionKey(), chunkKey);
            if (session.syncOnLoadEnabled && req.clientEpoch() > 0L && req.clientEpoch() == serverEpoch) {
                this.totalUnchangedSkips.incrementAndGet();
                statusReplies.add(new GoldLeafLodWireCodec.ChunkStatusEntry(
                    cx, cz, GoldLeafLodWireCodec.STATUS_UNCHANGED, serverEpoch
                ));
                continue;
            }

            final LcaRegionFileStorage.PresenceState presence =
                this.backend.checkPresenceNonBlocking(ctx.dimensionKey(), cx, cz);
            if (presence == LcaRegionFileStorage.PresenceState.ABSENT) {
                if (!session.distantGenAllowed) {
                    statusReplies.add(new GoldLeafLodWireCodec.ChunkStatusEntry(
                        cx, cz, GoldLeafLodWireCodec.STATUS_MISSING, 0L
                    ));
                    continue;
                }
                if (!trySubmitDistantGen(playerId, session, ctx, cx, cz, activeGen, serverEpoch, nowMillis, cfg)) {
                    this.totalRateLimited.incrementAndGet();
                    statusReplies.add(new GoldLeafLodWireCodec.ChunkStatusEntry(
                        cx, cz, GoldLeafLodWireCodec.STATUS_RATE_LIMITED, 0L
                    ));
                } else {
                    statusReplies.add(new GoldLeafLodWireCodec.ChunkStatusEntry(
                        cx, cz, GoldLeafLodWireCodec.STATUS_QUEUED_GEN, serverEpoch
                    ));
                }
                continue;
            }

            if (!trySubmitOffTickRead(playerId, session, ctx, cx, cz, activeGen, serverEpoch, req.detailHint(), cfg)) {
                this.totalRateLimited.incrementAndGet();
                statusReplies.add(new GoldLeafLodWireCodec.ChunkStatusEntry(
                    cx, cz, GoldLeafLodWireCodec.STATUS_RATE_LIMITED, 0L
                ));
            }
        }

        if (!statusReplies.isEmpty()) {
            final byte[] wire = GoldLeafLodWireCodec.encodeStatusBatch(
                new GoldLeafLodWireCodec.ChunkStatusBatch(activeGen, statusReplies)
            );
            this.backend.sendPayload(playerId, GoldLeafLodWireCodec.CHANNEL_ID, wire);
        }
        return true;
    }

    private boolean trySubmitOffTickRead(
        final UUID playerId,
        final LodPlayerSession session,
        final PlayerViewContext ctx,
        final int cx,
        final int cz,
        final long sessionGen,
        final long epoch,
        final byte detailHint,
        final GoldLeafConfig.Lod cfg
    ) {
        if (this.globalInFlight.incrementAndGet() > cfg.maxInflightGlobal) {
            this.globalInFlight.decrementAndGet();
            return false;
        }
        if (session.inFlight.incrementAndGet() > session.negotiatedMaxInflight) {
            session.inFlight.decrementAndGet();
            this.globalInFlight.decrementAndGet();
            return false;
        }
        final ExecutorService pool = ensureWorkers(cfg.workers);
        try {
            pool.execute(() -> {
                try {
                    if (session.currentSessionGen() != sessionGen || !this.sessions.containsKey(playerId)) {
                        this.totalStaleDiscards.incrementAndGet();
                        return;
                    }
                    final GoldLeafLodWireCodec.ChunkDataFrame frame = this.backend.readAndEncodeOffTick(
                        ctx.dimensionKey(),
                        sessionGen,
                        cx,
                        cz,
                        epoch,
                        session.preferredFormat,
                        detailHint,
                        session.surfaceOnly,
                        ctx
                    );
                    if (frame == null) {
                        if (session.distantGenAllowed) {
                            final long nowMillis = this.clockMillis.get();
                            if (trySubmitDistantGen(playerId, session, ctx, cx, cz, sessionGen, epoch, nowMillis, cfg)) {
                                sendSingleStatus(playerId, sessionGen, cx, cz, GoldLeafLodWireCodec.STATUS_QUEUED_GEN, epoch);
                            } else {
                                this.totalRateLimited.incrementAndGet();
                                sendSingleStatus(playerId, sessionGen, cx, cz, GoldLeafLodWireCodec.STATUS_RATE_LIMITED, epoch);
                            }
                            return;
                        }
                        sendSingleStatus(playerId, sessionGen, cx, cz, GoldLeafLodWireCodec.STATUS_UNLIT_SKIPPED, epoch);
                        return;
                    }
                    if (session.currentSessionGen() != sessionGen || !this.sessions.containsKey(playerId)) {
                        this.totalStaleDiscards.incrementAndGet();
                        return;
                    }
                    final byte[] wire = GoldLeafLodWireCodec.encodeChunkData(frame);
                    final long nowMillis = this.clockMillis.get();
                    if (!session.byteBudget.tryConsume(nowMillis, wire.length, cfg.maxBytesPerSecondPerPlayer)) {
                        this.totalRateLimited.incrementAndGet();
                        sendSingleStatus(playerId, sessionGen, cx, cz, GoldLeafLodWireCodec.STATUS_RATE_LIMITED, epoch);
                        return;
                    }
                    if (this.backend.sendPayload(playerId, GoldLeafLodWireCodec.CHANNEL_ID, wire)) {
                        this.totalChunksStreamed.incrementAndGet();
                    }
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-Lod S-004] Off-tick LOD read failed for {} ({}, {})", ctx.dimensionKey(), cx, cz, t);
                    sendSingleStatus(playerId, sessionGen, cx, cz, GoldLeafLodWireCodec.STATUS_MISSING, 0L);
                } finally {
                    session.inFlight.decrementAndGet();
                    this.globalInFlight.decrementAndGet();
                }
            });
            return true;
        } catch (final RuntimeException rejected) {
            session.inFlight.decrementAndGet();
            this.globalInFlight.decrementAndGet();
            LOGGER.warn("[GoldLeaf-Lod S-004] Worker pool rejected LOD read for ({}, {})", cx, cz, rejected);
            return false;
        }
    }

    private boolean trySubmitDistantGen(
        final UUID playerId,
        final LodPlayerSession session,
        final PlayerViewContext ctx,
        final int cx,
        final int cz,
        final long sessionGen,
        final long epoch,
        final long nowMillis,
        final GoldLeafConfig.Lod cfg
    ) {
        if (this.backend.heapUsedRatio() >= this.heapSoftRatioSupplier.get()) {
            return false;
        }
        if (this.globalDistantGenInFlight.incrementAndGet() > cfg.distantGenMaxInflightGlobal) {
            this.globalDistantGenInFlight.decrementAndGet();
            return false;
        }
        if (!session.distantGenBudget.tryConsume(nowMillis, 1L, cfg.distantGenMaxPerSecondPerPlayer)) {
            this.globalDistantGenInFlight.decrementAndGet();
            return false;
        }
        final boolean scheduled = this.backend.scheduleDistantGeneration(
            playerId,
            ctx.dimensionKey(),
            sessionGen,
            cx,
            cz,
            epoch,
            session.preferredFormat,
            session.surfaceOnly,
            ctx.hasSkyLight(),
            frame -> {
                try {
                    if (frame == null) {
                        sendSingleStatus(playerId, sessionGen, cx, cz, GoldLeafLodWireCodec.STATUS_MISSING, 0L);
                        return;
                    }
                    if (session.currentSessionGen() != sessionGen || !this.sessions.containsKey(playerId)) {
                        this.totalStaleDiscards.incrementAndGet();
                        return;
                    }
                    final byte[] wire = GoldLeafLodWireCodec.encodeChunkData(frame);
                    if (this.backend.sendPayload(playerId, GoldLeafLodWireCodec.CHANNEL_ID, wire)) {
                        this.totalChunksStreamed.incrementAndGet();
                    }
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-Lod S-004] Distant-gen LOD delivery failed for ({}, {})", cx, cz, t);
                } finally {
                    this.globalDistantGenInFlight.decrementAndGet();
                }
            }
        );
        if (!scheduled) {
            this.globalDistantGenInFlight.decrementAndGet();
            return false;
        }
        this.totalDistantGenQueued.incrementAndGet();
        return true;
    }

    private void sendSingleStatus(
        final UUID playerId,
        final long sessionGen,
        final int cx,
        final int cz,
        final byte status,
        final long epoch
    ) {
        final byte[] wire = GoldLeafLodWireCodec.encodeStatusBatch(
            new GoldLeafLodWireCodec.ChunkStatusBatch(
                sessionGen,
                List.of(new GoldLeafLodWireCodec.ChunkStatusEntry(cx, cz, status, epoch))
            )
        );
        this.backend.sendPayload(playerId, GoldLeafLodWireCodec.CHANNEL_ID, wire);
    }

    /**
     * Lock-free cross-region chunk mutation hook invoked from {@code GoldLeafWorkingSetPager}
     * ({@code F-001}..{@code F-003}). Single volatile read when no LOD clients are active.
     */
    public void onChunkMutated(final String dimensionKey, final long chunkKey) {
        if (!this.hasActiveSessions || dimensionKey == null) {
            return;
        }
        final long newEpoch = bumpEpoch(dimensionKey, chunkKey);
        final int cx = CoordinateUtils.getChunkX(chunkKey);
        final int cz = CoordinateUtils.getChunkZ(chunkKey);
        for (final LodPlayerSession session : this.sessions.values()) {
            if (!session.realtimeUpdatesEnabled || !dimensionKey.equals(session.dimensionKey)) {
                continue;
            }
            final int dist = Math.max(Math.abs(cx - session.centerChunkX), Math.abs(cz - session.centerChunkZ));
            if (dist > session.negotiatedRadiusChunks) {
                continue;
            }
            if (session.overflowResyncRequired.get()) {
                continue;
            }
            final Long keyObj = Long.valueOf(chunkKey);
            if (session.queuedInvalidationSet.contains(keyObj)) {
                continue;
            }
            if (session.queuedInvalidationSet.size() >= MAX_PENDING_INVALIDATIONS_PER_PLAYER) {
                if (session.overflowResyncRequired.compareAndSet(false, true)) {
                    this.totalInvalidationOverflows.incrementAndGet();
                    final long nowMs = this.clockMillis.get();
                    final long prevWarn = session.lastOverflowWarnMillis.get();
                    if (prevWarn == Long.MIN_VALUE || nowMs - prevWarn >= OVERFLOW_WARN_INTERVAL_MS) {
                        if (session.lastOverflowWarnMillis.compareAndSet(prevWarn, nowMs)) {
                            LOGGER.warn(
                                "[GoldLeaf-LOD S-004] Invalidation queue overflow (>={} pending) for player {} in {}; scheduling OP_SESSION_CONFIG resync",
                                MAX_PENDING_INVALIDATIONS_PER_PLAYER, session.playerId, dimensionKey
                            );
                        }
                    }
                }
                continue;
            }
            if (session.queuedInvalidationSet.add(keyObj)) {
                session.pendingInvalidationKeys.offer(keyObj);
            }
        }
    }

    /**
     * Drains coalesced real-time chunk invalidations for {@code playerId} on their region tick.
     */
    public void onPlayerTick(final UUID playerId) {
        if (!this.hasActiveSessions || playerId == null) {
            return;
        }
        final LodPlayerSession session = this.sessions.get(playerId);
        if (session == null) {
            return;
        }
        final PlayerViewContext ctx = this.backend.resolvePlayerContext(playerId);
        boolean dimensionChanged = false;
        if (ctx != null) {
            if (!Objects.equals(session.dimensionKey, ctx.dimensionKey())) {
                session.bumpSessionGen();
                session.dimensionKey = ctx.dimensionKey();
                session.pendingInvalidationKeys.clear();
                session.queuedInvalidationSet.clear();
                session.overflowResyncRequired.set(false);
                dimensionChanged = true;
            }
            session.centerChunkX = ctx.centerChunkX();
            session.centerChunkZ = ctx.centerChunkZ();
        }
        if (!dimensionChanged && session.overflowResyncRequired.get()) {
            if (ctx == null) {
                return;
            }
            if (session.overflowResyncRequired.compareAndSet(true, false)) {
                session.bumpSessionGen();
                session.pendingInvalidationKeys.clear();
                session.queuedInvalidationSet.clear();
                final GoldLeafConfig.Lod cfg = this.configSupplier.get();
                if (cfg != null && !sendSessionConfig(playerId, session, ctx, cfg)) {
                    session.overflowResyncRequired.set(true);
                }
                return;
            }
        }
        if (session.pendingInvalidationKeys.isEmpty()) {
            return;
        }
        final int maxBatch = Math.max(1, this.configSupplier.get().maxBatchSize);
        final List<GoldLeafLodWireCodec.ChunkStatusEntry> batch = new ArrayList<>(Math.min(maxBatch, 16));
        while (batch.size() < maxBatch) {
            final Long keyObj = session.pendingInvalidationKeys.poll();
            if (keyObj == null) {
                break;
            }
            session.queuedInvalidationSet.remove(keyObj);
            final long chunkKey = keyObj.longValue();
            final int cx = CoordinateUtils.getChunkX(chunkKey);
            final int cz = CoordinateUtils.getChunkZ(chunkKey);
            final long epoch = currentEpoch(session.dimensionKey, chunkKey);
            batch.add(new GoldLeafLodWireCodec.ChunkStatusEntry(
                cx, cz, GoldLeafLodWireCodec.STATUS_UNCHANGED, epoch
            ));
        }
        if (!batch.isEmpty()) {
            final byte[] wire = GoldLeafLodWireCodec.encodeInvalidateBatch(
                new GoldLeafLodWireCodec.ChunkInvalidateBatch(session.currentSessionGen(), batch)
            );
            if (this.backend.sendPayload(playerId, GoldLeafLodWireCodec.CHANNEL_ID, wire)) {
                this.totalInvalidationsSent.addAndGet(batch.size());
            }
        }
    }

    /**
     * Removes per-player LOD session state on disconnect ({@code S-002}).
     */
    public void onPlayerQuit(final UUID playerId) {
        if (playerId == null) {
            return;
        }
        final LodPlayerSession removed = this.sessions.remove(playerId);
        if (removed != null) {
            removed.bumpSessionGen();
            removed.pendingInvalidationKeys.clear();
            removed.queuedInvalidationSet.clear();
            removed.overflowResyncRequired.set(false);
        }
        this.hasActiveSessions = !this.sessions.isEmpty();
    }

    /**
     * Releases per-dimension mutation epoch tables on world unload ({@code S-002}).
     */
    public void onDimensionUnload(final String dimensionKey) {
        if (dimensionKey != null) {
            this.dimensionChunkEpochs.remove(dimensionKey);
        }
    }

    public long currentEpoch(final String dimensionKey, final long chunkKey) {
        final DimensionEpochState state = this.dimensionChunkEpochs.get(dimensionKey);
        if (state == null) {
            return 1L;
        }
        final long floor1 = state.floorEpoch;
        final Long stored = state.epochs.get(Long.valueOf(chunkKey));
        final long floor2 = state.floorEpoch;
        final long floor = Math.max(floor1, floor2);
        return stored != null ? Math.max(stored.longValue(), floor) : floor;
    }

    private long bumpEpoch(final String dimensionKey, final long chunkKey) {
        final DimensionEpochState state =
            this.dimensionChunkEpochs.computeIfAbsent(dimensionKey, ignored -> new DimensionEpochState());
        if (state.epochs.size() >= MAX_EPOCH_ENTRIES_PER_DIM) {
            synchronized (state.resetLock) {
                if (state.epochs.size() >= MAX_EPOCH_ENTRIES_PER_DIM) {
                    state.floorEpoch = state.nextEpoch.incrementAndGet();
                    state.epochs.clear();
                }
            }
        }
        final Long keyObj = Long.valueOf(chunkKey);
        long stamped = state.nextEpoch.incrementAndGet();
        state.epochs.merge(keyObj, Long.valueOf(stamped), Math::max);
        if (stamped <= state.floorEpoch) {
            stamped = state.nextEpoch.incrementAndGet();
            state.epochs.merge(keyObj, Long.valueOf(stamped), Math::max);
        }
        return Math.max(stamped, state.floorEpoch);
    }

    private ExecutorService ensureWorkers(final int desiredThreads) {
        final int clamped = Math.max(1, Math.min(16, desiredThreads));
        ExecutorService current = this.workers;
        if (current != null && !current.isShutdown() && this.workerCount == clamped) {
            return current;
        }
        synchronized (this.poolLock) {
            current = this.workers;
            if (current != null && !current.isShutdown() && this.workerCount == clamped) {
                return current;
            }
            if (current != null && !current.isShutdown()) {
                current.shutdown();
            }
            final AtomicInteger idx = new AtomicInteger(1);
            final ExecutorService created = Executors.newFixedThreadPool(clamped, r -> {
                final Thread t = new Thread(r, "GoldLeaf-LodStream-" + idx.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
            this.workers = created;
            this.workerCount = clamped;
            return created;
        }
    }

    public void shutdown() {
        this.sessions.clear();
        this.dimensionChunkEpochs.clear();
        this.hasActiveSessions = false;
        synchronized (this.poolLock) {
            final ExecutorService current = this.workers;
            this.workers = null;
            this.workerCount = 0;
            if (current != null) {
                current.shutdownNow();
            }
        }
    }

    public long totalChunksStreamed() {
        return this.totalChunksStreamed.get();
    }

    public long totalUnchangedSkips() {
        return this.totalUnchangedSkips.get();
    }

    public long totalDistantGenQueued() {
        return this.totalDistantGenQueued.get();
    }

    public long totalInvalidationsSent() {
        return this.totalInvalidationsSent.get();
    }

    public long totalInvalidationOverflows() {
        return this.totalInvalidationOverflows.get();
    }

    public long totalRateLimited() {
        return this.totalRateLimited.get();
    }

    public int globalInFlight() {
        return this.globalInFlight.get();
    }

    public int globalDistantGenInFlight() {
        return this.globalDistantGenInFlight.get();
    }

    /**
     * Live Folia/Paper server backend bridging {@link GoldLeafLodService} to
     * {@link LcaRegionStorageProvider}, {@link BuiltInTechnicalProtocolHandlers.PayloadSender},
     * and {@link PlatformHooks#scheduleChunkLoad}.
     */
    private static final class LiveServerBackend implements SupplyBackend {

        @Override
        @SuppressWarnings("java:S2583") // ServerPlayer#level() is @NullMarked but guarded defensively against partial teardown
        public @Nullable PlayerViewContext resolvePlayerContext(final UUID playerId) {
            final ServerPlayer player = resolvePlayer(playerId);
            if (player == null || player.hasDisconnected()) {
                return null;
            }
            final ServerLevel level = player.level();
            if (level == null) {
                return null;
            }
            final String dimKey = level.dimension().identifier().toString();
            final boolean antiXrayActive = level.chunkPacketBlockController != null
                && level.chunkPacketBlockController != ChunkPacketBlockController.NO_OPERATION_INSTANCE;
            return new PlayerViewContext(
                dimKey,
                player.chunkPosition().x(),
                player.chunkPosition().z(),
                level.getMinSectionY(),
                level.getMaxSectionY(),
                WorldUtil.getMinLightSection(level),
                WorldUtil.getTotalLightSections(level),
                level.dimensionType().hasSkyLight(),
                antiXrayActive,
                LcaLodChunkEncoder.serverBlockStateRegistryHash64()
            );
        }

        @Override
        public boolean sendPayload(final UUID playerId, final String channelId, final byte[] payload) {
            return BuiltInTechnicalProtocolHandlers.sendPayload(playerId, channelId, payload);
        }

        @Override
        public LcaRegionFileStorage.PresenceState checkPresenceNonBlocking(
            final String dimensionKey,
            final int chunkX,
            final int chunkZ
        ) {
            final LcaRegionStorageProvider provider = LcaResidencyManager.global().getStorageProvider(dimensionKey);
            if (provider == null) {
                return LcaRegionFileStorage.PresenceState.ABSENT;
            }
            return provider.tryCheckPresenceNonBlocking(chunkX, chunkZ);
        }

        @Override
        public boolean isWithinWorldBorder(final UUID playerId, final int chunkX, final int chunkZ) {
            final ServerPlayer player = resolvePlayer(playerId);
            if (player == null || player.level() == null) {
                return false;
            }
            final WorldBorder border = player.level().getWorldBorder();
            final double blockX = (chunkX << 4) + 8.0D;
            final double blockZ = (chunkZ << 4) + 8.0D;
            return border.isWithinBounds(blockX, blockZ);
        }

        @Override
        public GoldLeafLodWireCodec.@Nullable ChunkDataFrame readAndEncodeOffTick(
            final String dimensionKey,
            final long sessionGen,
            final int chunkX,
            final int chunkZ,
            final long epoch,
            final byte format,
            final byte detailHint,
            final boolean surfaceOnly,
            final PlayerViewContext ctx
        ) {
            final LcaRegionStorageProvider provider = LcaResidencyManager.global().getStorageProvider(dimensionKey);
            if (provider == null) {
                return null;
            }
            try {
                final LcaRegionStorageProvider.VisualStreamReadPayload payload =
                    provider.readDirectOffHeapForVisualStream(chunkX, chunkZ);
                if (payload == null) {
                    return null;
                }
                return LcaLodChunkEncoder.encodeFromVisualPayload(
                    sessionGen,
                    chunkX,
                    chunkZ,
                    epoch,
                    dimensionKey,
                    payload,
                    format,
                    detailHint,
                    surfaceOnly,
                    false,
                    ctx.minSectionY(),
                    ctx.maxSectionY(),
                    ctx.minLightSection(),
                    ctx.lightSectionCount(),
                    ctx.hasSkyLight()
                );
            } catch (final Exception ex) {
                LOGGER.warn("[GoldLeaf-Lod S-004] Failed to read .lca chunk {} ({}, {})", dimensionKey, chunkX, chunkZ, ex);
                return null;
            }
        }

        @Override
        public boolean scheduleDistantGeneration(
            final UUID playerId,
            final String dimensionKey,
            final long sessionGen,
            final int chunkX,
            final int chunkZ,
            final long epoch,
            final byte format,
            final boolean surfaceOnly,
            final boolean hasSkyLight,
            final java.util.function.Consumer<GoldLeafLodWireCodec.@Nullable ChunkDataFrame> onCompleted
        ) {
            final ServerPlayer player = resolvePlayer(playerId);
            if (player == null || player.hasDisconnected() || player.level() == null) {
                return false;
            }
            final ServerLevel level = player.level();
            if (!dimensionKey.equals(level.dimension().identifier().toString())) {
                return false;
            }
            PlatformHooks.get().scheduleChunkLoad(
                level,
                chunkX,
                chunkZ,
                true,
                ChunkStatus.LIGHT,
                true,
                Priority.NORMAL,
                chunkAccess -> {
                    if (chunkAccess == null) {
                        onCompleted.accept(null);
                        return;
                    }
                    final GoldLeafLodWireCodec.ChunkDataFrame frame = LcaLodChunkEncoder.encodeFromChunkAccess(
                        sessionGen, chunkAccess, epoch, format, surfaceOnly, true, hasSkyLight
                    );
                    onCompleted.accept(frame);
                }
            );
            return true;
        }

        @Override
        public double heapUsedRatio() {
            final Runtime rt = Runtime.getRuntime();
            final long max = rt.maxMemory();
            if (max <= 0L) {
                return 0.0D;
            }
            final long used = rt.totalMemory() - rt.freeMemory();
            return Math.min(1.0D, Math.max(0.0D, (double) used / (double) max));
        }

        private static @Nullable ServerPlayer resolvePlayer(final UUID playerId) {
            final MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getPlayerList() == null) {
                return null;
            }
            return server.getPlayerList().getPlayer(playerId);
        }
    }
}
