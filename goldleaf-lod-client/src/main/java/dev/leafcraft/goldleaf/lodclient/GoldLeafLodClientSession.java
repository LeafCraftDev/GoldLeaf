package dev.leafcraft.goldleaf.lodclient;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client-side spiral LOD requester and off-render-thread decoder session for {@code goldleaf:lod_v1}
 * ({@code goldleaf-ADR-052}).
 *
 * <p>Requests chunks in expanding square rings outside vanilla view distance up to the server's
 * negotiated {@code maxRadiusChunks}, caches local chunk epochs for {@code sync-on-load} skips,
 * re-requests mutated chunks on {@code OP_CHUNK_INVALIDATE}, and cancels stale work on large
 * teleports or dimension switches.</p>
 */
public final class GoldLeafLodClientSession {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafLodClientSession.class);
    private static final int REANCHOR_MOVE_CHUNKS = 4;
    private static final int TELEPORT_RESET_CHUNKS = 32;
    private static final int DEFAULT_DESIRED_RADIUS = 256;
    private static final int DEFAULT_MAX_INFLIGHT = 512;
    private static final int TILE_SIZE = 4;
    private static final int MAX_UNSETTLED_TILE_RING_LEAD = 1;
    private static final int MAX_PENDING_DECODE = 128;
    private static final int MAX_SINK_BACKLOG_SECTIONS = 2048;
    private static final int MAX_RETRY_QUEUE = 4096;
    private static final int RATE_LIMIT_BACKOFF_TICKS = 1;
    private static final long INFLIGHT_TIMEOUT_MS = 30_000L;

    private final List<LodChunkSink> sinks;
    private final Consumer<byte[]> packetSender;
    private final ExecutorService decodePool;
    private final AtomicInteger pendingDecodeChunks = new AtomicInteger();

    private final Map<Long, Long> knownChunkEpochs = new ConcurrentHashMap<>();
    private final Set<Long> inFlightKeys = ConcurrentHashMap.newKeySet();
    private final Map<Long, Long> inFlightSentMillis = new ConcurrentHashMap<>();
    private final Map<Long, Integer> inFlightTileRings = new ConcurrentHashMap<>();
    private final Set<Long> settledKeys = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Long> priorityInvalidated = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> retryRateLimited = new ConcurrentLinkedQueue<>();
    private final Set<Long> retryRateLimitedSet = ConcurrentHashMap.newKeySet();

    private final Object spiralLock = new Object();
    private volatile @Nullable GoldLeafLodWireCodec.SessionConfigPayload config;
    private volatile long activeSessionGen;
    private volatile String activeWorldId = "";
    private int anchorChunkX;
    private int anchorChunkZ;
    private int spiralTileRing = -1;
    private int activePopulatedTileRing = -1;
    private final List<Long> activeRingChunks = new ArrayList<>();
    private int activeRingCursor = 0;
    private int rateLimitBackoffTicks = 0;

    public GoldLeafLodClientSession(final List<LodChunkSink> sinks, final Consumer<byte[]> packetSender) {
        this.sinks = List.copyOf(sinks);
        this.packetSender = packetSender;
        final AtomicInteger idx = new AtomicInteger(1);
        this.decodePool = Executors.newFixedThreadPool(
            Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)),
            r -> {
                final Thread t = new Thread(r, "GoldLeaf-LodClient-" + idx.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        );
    }

    public void startHandshake(final int playerChunkX, final int playerChunkZ) {
        resetState(playerChunkX, playerChunkZ);
        int caps = GoldLeafLodWireCodec.CAP_LCA_V3_RAW
            | GoldLeafLodWireCodec.CAP_VANILLA_SECTIONS
            | GoldLeafLodWireCodec.CAP_REALTIME_DELTA
            | GoldLeafLodWireCodec.CAP_DISTANT_GEN
            | GoldLeafLodWireCodec.CAP_SYNC_ON_LOAD;
        for (final LodChunkSink sink : this.sinks) {
            if (sink.isAvailable()) {
                caps |= sink.capabilityBit();
            }
        }
        final GoldLeafLodWireCodec.HelloPayload hello = new GoldLeafLodWireCodec.HelloPayload(
            GoldLeafLodWireCodec.PROTOCOL_VERSION,
            caps,
            DEFAULT_DESIRED_RADIUS,
            DEFAULT_MAX_INFLIGHT,
            computeClientRegistryHash64()
        );
        this.packetSender.accept(GoldLeafLodWireCodec.encodeHello(hello));
    }

    public void onDisconnect() {
        this.activeSessionGen = -1L;
        this.config = null;
        this.activeWorldId = "";
        this.inFlightKeys.clear();
        this.inFlightSentMillis.clear();
        this.inFlightTileRings.clear();
        this.settledKeys.clear();
        this.priorityInvalidated.clear();
        this.retryRateLimited.clear();
        this.retryRateLimitedSet.clear();
        synchronized (this.spiralLock) {
            this.rateLimitBackoffTicks = 0;
            this.spiralTileRing = -1;
            this.activePopulatedTileRing = -1;
            this.activeRingChunks.clear();
            this.activeRingCursor = 0;
        }
    }

    public void onServerPayload(final @Nullable ClientLevel level, final byte[] payload) {
        final byte op = GoldLeafLodWireCodec.peekOpcode(payload);
        switch (op) {
            case GoldLeafLodWireCodec.OP_SESSION_CONFIG -> handleSessionConfigPayload(payload);
            case GoldLeafLodWireCodec.OP_CHUNK_DATA -> handleChunkDataPayload(level, payload);
            case GoldLeafLodWireCodec.OP_CHUNK_STATUS_BATCH -> handleStatusBatchPayload(payload);
            case GoldLeafLodWireCodec.OP_CHUNK_INVALIDATE -> handleInvalidatePayload(payload);
            default -> {
            }
        }
    }

    private void handleSessionConfigPayload(final byte[] payload) {
        final GoldLeafLodWireCodec.SessionConfigPayload cfg = GoldLeafLodWireCodec.decodeSessionConfig(payload);
        if (cfg == null) {
            return;
        }
        this.config = cfg;
        this.activeSessionGen = cfg.sessionGen();
        if (!cfg.worldId().equals(this.activeWorldId)) {
            this.activeWorldId = cfg.worldId();
            this.knownChunkEpochs.clear();
        }
        this.inFlightKeys.clear();
        this.inFlightSentMillis.clear();
        this.inFlightTileRings.clear();
        this.settledKeys.clear();
        this.priorityInvalidated.clear();
        this.retryRateLimited.clear();
        this.retryRateLimitedSet.clear();
        synchronized (this.spiralLock) {
            this.rateLimitBackoffTicks = 0;
            this.spiralTileRing = -1;
            this.activePopulatedTileRing = -1;
            this.activeRingChunks.clear();
            this.activeRingCursor = 0;
        }
        LOGGER.info(
            "[GoldLeaf-Lod] Negotiated {} (format={}, radius={}, distantGen={}, realtime={})",
            cfg.worldId(),
            cfg.preferredFormat() == GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW ? "LCA_V3_RAW" : "VANILLA",
            cfg.maxRadiusChunks(),
            cfg.distantGenAllowed(),
            cfg.realtimeUpdatesEnabled()
        );
    }

    private void handleChunkDataPayload(final @Nullable ClientLevel level, final byte[] payload) {
        if (level == null || payload == null || payload.length < 35) {
            return;
        }
        // Lightweight header peek on Render thread; full wire & .lca v3 decode runs off-thread (S-005).
        final long frameGen = readLongBE(payload, 1);
        if (frameGen != this.activeSessionGen) {
            return;
        }
        final int cx = readIntBE(payload, 9);
        final int cz = readIntBE(payload, 13);
        final long epoch = readLongBE(payload, 17);
        final long key = packChunkKey(cx, cz);
        this.inFlightKeys.remove(key);
        this.inFlightSentMillis.remove(key);
        this.inFlightTileRings.remove(key);
        this.retryRateLimitedSet.remove(key);
        this.settledKeys.add(key);
        this.knownChunkEpochs.put(key, epoch);
        this.pendingDecodeChunks.incrementAndGet();
        try {
            this.decodePool.execute(() -> {
                try {
                    if (this.config == null || this.activeSessionGen != frameGen) {
                        return;
                    }
                    final GoldLeafLodWireCodec.ChunkDataFrame frame = GoldLeafLodWireCodec.decodeChunkData(payload);
                    if (frame == null || frame.sessionGen() != frameGen) {
                        this.settledKeys.remove(key);
                        return;
                    }
                    final LcaV3ClientSectionDecoder.DecodedLodChunk decoded =
                        LcaV3ClientSectionDecoder.decode(level, frame);
                    if (decoded == null) {
                        this.settledKeys.remove(key);
                        return;
                    }
                    if (this.config == null || this.activeSessionGen != frameGen) {
                        return;
                    }
                    for (final LodChunkSink sink : this.sinks) {
                        if (sink.isAvailable()) {
                            sink.ingest(level, decoded);
                        }
                    }
                } catch (final Throwable t) {
                    this.settledKeys.remove(key);
                    LOGGER.warn(
                        "[GoldLeaf-Lod S-004] Failed to decode/ingest LOD chunk ({}, {})",
                        cx, cz, t
                    );
                } finally {
                    this.pendingDecodeChunks.decrementAndGet();
                }
            });
        } catch (final RuntimeException rejected) {
            this.pendingDecodeChunks.decrementAndGet();
            this.settledKeys.remove(key);
            LOGGER.warn("[GoldLeaf-Lod S-004] Decode pool rejected LOD chunk ({}, {})", cx, cz, rejected);
        }
    }

    private void handleStatusBatchPayload(final byte[] payload) {
        final GoldLeafLodWireCodec.ChunkStatusBatch batch = GoldLeafLodWireCodec.decodeStatusBatch(payload);
        if (batch == null || batch.sessionGen() != this.activeSessionGen) {
            return;
        }
        final long nowMs = System.currentTimeMillis();
        int rateLimitedCount = 0;
        int nonRateLimitedCount = 0;
        for (final GoldLeafLodWireCodec.ChunkStatusEntry e : batch.entries()) {
            final long key = packChunkKey(e.chunkX(), e.chunkZ());
            if (e.status() == GoldLeafLodWireCodec.STATUS_QUEUED_GEN) {
                if (!this.settledKeys.contains(key) && this.inFlightKeys.contains(key)) {
                    this.inFlightSentMillis.put(key, nowMs);
                }
                nonRateLimitedCount++;
                continue;
            }
            this.inFlightKeys.remove(key);
            this.inFlightSentMillis.remove(key);
            this.inFlightTileRings.remove(key);
            if (e.status() == GoldLeafLodWireCodec.STATUS_RATE_LIMITED) {
                rateLimitedCount++;
                enqueueRateLimitedRetry(key);
                continue;
            }
            nonRateLimitedCount++;
            this.retryRateLimitedSet.remove(key);
            if (e.status() == GoldLeafLodWireCodec.STATUS_UNCHANGED
                || e.status() == GoldLeafLodWireCodec.STATUS_MISSING
                || e.status() == GoldLeafLodWireCodec.STATUS_UNLIT_SKIPPED
                || e.status() == GoldLeafLodWireCodec.STATUS_OUT_OF_BOUNDS) {
                this.settledKeys.add(key);
                if (e.serverEpoch() > 0L) {
                    this.knownChunkEpochs.put(key, e.serverEpoch());
                }
            }
        }
        if (rateLimitedCount > 0 && nonRateLimitedCount == 0) {
            synchronized (this.spiralLock) {
                this.rateLimitBackoffTicks = Math.max(this.rateLimitBackoffTicks, RATE_LIMIT_BACKOFF_TICKS);
            }
        }
    }

    private void handleInvalidatePayload(final byte[] payload) {
        final GoldLeafLodWireCodec.ChunkInvalidateBatch batch = GoldLeafLodWireCodec.decodeInvalidateBatch(payload);
        if (batch == null || batch.sessionGen() != this.activeSessionGen) {
            return;
        }
        for (final GoldLeafLodWireCodec.ChunkStatusEntry e : batch.entries()) {
            final long key = packChunkKey(e.chunkX(), e.chunkZ());
            this.settledKeys.remove(key);
            this.priorityInvalidated.offer(key);
        }
    }

    public void onClientTick(final int playerChunkX, final int playerChunkZ, final int vanillaViewDistance) {
        onClientTick(null, playerChunkX, playerChunkZ, vanillaViewDistance, 0.0F);
    }

    public void onClientTick(
        final int playerChunkX,
        final int playerChunkZ,
        final int vanillaViewDistance,
        final float playerYawDegrees
    ) {
        onClientTick(null, playerChunkX, playerChunkZ, vanillaViewDistance, playerYawDegrees);
    }

    public void onClientTick(
        final @Nullable ClientLevel level,
        final int playerChunkX,
        final int playerChunkZ,
        final int vanillaViewDistance,
        final float playerYawDegrees
    ) {
        final GoldLeafLodWireCodec.SessionConfigPayload cfg = this.config;
        if (cfg == null) {
            return;
        }
        final int moveCheb;
        synchronized (this.spiralLock) {
            moveCheb = Math.max(Math.abs(playerChunkX - this.anchorChunkX), Math.abs(playerChunkZ - this.anchorChunkZ));
            if (moveCheb >= REANCHOR_MOVE_CHUNKS && moveCheb < TELEPORT_RESET_CHUNKS) {
                // Smooth rolling re-anchor keeps spiral centered on the player without losing settledKeys
                // (prevents (0,0) join-anchor holes and ensures newly exposed near chunks fill first).
                this.anchorChunkX = playerChunkX;
                this.anchorChunkZ = playerChunkZ;
                this.spiralTileRing = -1;
                this.activePopulatedTileRing = -1;
                this.activeRingChunks.clear();
                this.activeRingCursor = 0;
                this.inFlightTileRings.clear();
            }
        }
        if (moveCheb >= TELEPORT_RESET_CHUNKS) {
            final long nextGen = this.activeSessionGen + 1L;
            this.packetSender.accept(GoldLeafLodWireCodec.encodeCancelRequests(
                new GoldLeafLodWireCodec.CancelRequestsPayload(nextGen)
            ));
            startHandshake(playerChunkX, playerChunkZ);
            return;
        }

        final long nowMs = System.currentTimeMillis();
        evictTimedOutInFlight(nowMs);

        if (hasClientBackpressure(level)) {
            return;
        }

        synchronized (this.spiralLock) {
            if (this.rateLimitBackoffTicks > 0) {
                this.rateLimitBackoffTicks--;
                return;
            }
        }

        final int availableWindow = cfg.maxInflightPerPlayer() - this.inFlightKeys.size();
        if (availableWindow <= 0) {
            return;
        }
        final int budget = Math.min(availableWindow, Math.min(cfg.maxBatchSize(), GoldLeafLodWireCodec.MAX_REQUEST_BATCH_LIMIT));
        final List<GoldLeafLodWireCodec.ChunkRequestEntry> batch = new ArrayList<>(budget);

        // 1. Drain high-priority real-time invalidations first
        while (batch.size() < budget) {
            final Long key = this.priorityInvalidated.poll();
            if (key == null) {
                break;
            }
            if (this.inFlightKeys.add(key)) {
                this.inFlightSentMillis.put(key, nowMs);
                final int cx = unpackChunkX(key);
                final int cz = unpackChunkZ(key);
                batch.add(new GoldLeafLodWireCodec.ChunkRequestEntry(cx, cz, (byte) 0, 0L));
            }
        }

        // 2. Drain rate-limited chunks strictly in FIFO order before advancing the spiral so
        // inner rings fill contiguously with zero skipped holes.
        while (batch.size() < budget) {
            final Long key = this.retryRateLimited.poll();
            if (key == null) {
                break;
            }
            this.retryRateLimitedSet.remove(key);
            if (this.settledKeys.contains(key) || !this.inFlightKeys.add(key)) {
                continue;
            }
            this.inFlightSentMillis.put(key, nowMs);
            final int cx = unpackChunkX(key);
            final int cz = unpackChunkZ(key);
            this.inFlightTileRings.put(key, tileRingForChunk(cx, cz));
            final long knownEpoch = this.knownChunkEpochs.getOrDefault(key, 0L);
            batch.add(new GoldLeafLodWireCodec.ChunkRequestEntry(cx, cz, (byte) 0, knownEpoch));
        }

        // 3. Advance look-prioritized 4x4-tile spiral rings only when retry queue is drained and
        // within MAX_UNSETTLED_TILE_RING_LEAD of the innermost unsettled tile ring so outer rings
        // never race far ahead of unrendered closer terrain.
        if (this.retryRateLimited.isEmpty()) {
            synchronized (this.spiralLock) {
                final int minRing = vanillaViewDistance >= 8
                    ? vanillaViewDistance - 2
                    : Math.max(1, vanillaViewDistance - 1);
                final int maxRadius = cfg.maxRadiusChunks();
                final int minTileRing = Math.max(0, (minRing - (TILE_SIZE - 1)) / TILE_SIZE);
                final int maxTileRing = (maxRadius + TILE_SIZE) / TILE_SIZE;
                if (this.spiralTileRing < minTileRing) {
                    this.spiralTileRing = minTileRing;
                    this.activePopulatedTileRing = -1;
                    this.activeRingChunks.clear();
                    this.activeRingCursor = 0;
                }
                while (batch.size() < budget) {
                    if (this.activeRingCursor >= this.activeRingChunks.size()) {
                        if (this.spiralTileRing > maxTileRing) {
                            break;
                        }
                        final int minUnsettled = minUnsettledTileRing();
                        if (minUnsettled != Integer.MAX_VALUE
                            && this.spiralTileRing > minUnsettled + MAX_UNSETTLED_TILE_RING_LEAD) {
                            break;
                        }
                        populateTileRingLocked(this.spiralTileRing, minRing, maxRadius, playerYawDegrees);
                        this.activePopulatedTileRing = this.spiralTileRing;
                        this.spiralTileRing++;
                        continue;
                    }
                    final long key = this.activeRingChunks.get(this.activeRingCursor++);
                    if (this.settledKeys.contains(key) || !this.inFlightKeys.add(key)) {
                        continue;
                    }
                    this.inFlightSentMillis.put(key, nowMs);
                    if (this.activePopulatedTileRing >= 0) {
                        this.inFlightTileRings.put(key, this.activePopulatedTileRing);
                    }
                    final int cx = unpackChunkX(key);
                    final int cz = unpackChunkZ(key);
                    final long knownEpoch = this.knownChunkEpochs.getOrDefault(key, 0L);
                    batch.add(new GoldLeafLodWireCodec.ChunkRequestEntry(cx, cz, (byte) 0, knownEpoch));
                }
            }
        }

        if (!batch.isEmpty()) {
            this.packetSender.accept(GoldLeafLodWireCodec.encodeChunkRequestBatch(
                new GoldLeafLodWireCodec.ChunkRequestBatch(this.activeSessionGen, batch)
            ));
        }
    }

    private boolean hasClientBackpressure(final @Nullable ClientLevel level) {
        if (this.pendingDecodeChunks.get() >= MAX_PENDING_DECODE) {
            return true;
        }
        for (final LodChunkSink sink : this.sinks) {
            if (sink.isAvailable() && sink.pendingBacklog(level) >= MAX_SINK_BACKLOG_SECTIONS) {
                return true;
            }
        }
        return false;
    }

    private int minUnsettledTileRing() {
        int min = Integer.MAX_VALUE;
        for (final Integer ring : this.inFlightTileRings.values()) {
            if (ring != null && ring < min) {
                min = ring;
            }
        }
        return min;
    }

    private int tileRingForChunk(final int cx, final int cz) {
        synchronized (this.spiralLock) {
            final int dtx = Math.abs(Math.floorDiv(cx, TILE_SIZE) - Math.floorDiv(this.anchorChunkX, TILE_SIZE));
            final int dtz = Math.abs(Math.floorDiv(cz, TILE_SIZE) - Math.floorDiv(this.anchorChunkZ, TILE_SIZE));
            return Math.max(dtx, dtz);
        }
    }

    private void populateTileRingLocked(
        final int tileRing,
        final int minRing,
        final int maxRadius,
        final float playerYawDegrees
    ) {
        this.activeRingChunks.clear();
        this.activeRingCursor = 0;
        final int anchorTileX = Math.floorDiv(this.anchorChunkX, TILE_SIZE);
        final int anchorTileZ = Math.floorDiv(this.anchorChunkZ, TILE_SIZE);
        final double rad = Math.toRadians(playerYawDegrees);
        final double lookX = -Math.sin(rad);
        final double lookZ = Math.cos(rad);

        final int tileCount = tileRing == 0 ? 1 : tileRing * 8;
        final List<long[]> scoredTiles = new ArrayList<>(tileCount);
        for (int i = 0; i < tileCount; i++) {
            final int tx;
            final int tz;
            if (tileRing == 0) {
                tx = anchorTileX;
                tz = anchorTileZ;
            } else {
                final int[] d = ringDelta(tileRing, i);
                tx = anchorTileX + d[0];
                tz = anchorTileZ + d[1];
            }
            final double dx = (tx * TILE_SIZE + 1.5D) - this.anchorChunkX;
            final double dz = (tz * TILE_SIZE + 1.5D) - this.anchorChunkZ;
            final double dist = Math.hypot(dx, dz);
            final double cos = dist > 1.0e-6D ? (dx * lookX + dz * lookZ) / dist : 1.0D;
            final double score = dist * (1.35D - 0.35D * cos);
            scoredTiles.add(new long[] {tx, tz, Double.doubleToLongBits(score)});
        }
        scoredTiles.sort(Comparator.comparingDouble(a -> Double.longBitsToDouble(a[2])));

        for (final long[] tile : scoredTiles) {
            final int baseX = (int) tile[0] * TILE_SIZE;
            final int baseZ = (int) tile[1] * TILE_SIZE;
            // Emit 4x4 tile in 2x2 Voxy WorldSection sub-cell order for optimal spatial locality.
            for (int cellZ = 0; cellZ < TILE_SIZE; cellZ += 2) {
                for (int cellX = 0; cellX < TILE_SIZE; cellX += 2) {
                    for (int lz = 0; lz < 2; lz++) {
                        for (int lx = 0; lx < 2; lx++) {
                            final int cx = baseX + cellX + lx;
                            final int cz = baseZ + cellZ + lz;
                            final int cheb = Math.max(Math.abs(cx - this.anchorChunkX), Math.abs(cz - this.anchorChunkZ));
                            if (cheb >= minRing && cheb <= maxRadius) {
                                this.activeRingChunks.add(packChunkKey(cx, cz));
                            }
                        }
                    }
                }
            }
        }
    }

    public @Nullable GoldLeafLodWireCodec.SessionConfigPayload currentConfig() {
        return this.config;
    }

    private void enqueueRateLimitedRetry(final long key) {
        if (this.settledKeys.contains(key)) {
            return;
        }
        if (this.retryRateLimitedSet.size() >= MAX_RETRY_QUEUE) {
            return;
        }
        if (this.retryRateLimitedSet.add(key)) {
            this.retryRateLimited.offer(key);
        }
    }

    private void evictTimedOutInFlight(final long nowMs) {
        if (this.inFlightSentMillis.isEmpty()) {
            return;
        }
        for (final Map.Entry<Long, Long> entry : this.inFlightSentMillis.entrySet()) {
            if (nowMs - entry.getValue() >= INFLIGHT_TIMEOUT_MS) {
                final Long key = entry.getKey();
                if (this.inFlightSentMillis.remove(key, entry.getValue())) {
                    this.inFlightKeys.remove(key);
                    this.inFlightTileRings.remove(key);
                    enqueueRateLimitedRetry(key);
                }
            }
        }
    }

    private void resetState(final int cx, final int cz) {
        synchronized (this.spiralLock) {
            this.anchorChunkX = cx;
            this.anchorChunkZ = cz;
            this.spiralTileRing = -1;
            this.activePopulatedTileRing = -1;
            this.activeRingChunks.clear();
            this.activeRingCursor = 0;
            this.rateLimitBackoffTicks = 0;
        }
        this.inFlightKeys.clear();
        this.inFlightSentMillis.clear();
        this.inFlightTileRings.clear();
        this.settledKeys.clear();
        this.priorityInvalidated.clear();
        this.retryRateLimited.clear();
        this.retryRateLimitedSet.clear();
    }

    private static int readIntBE(final byte[] buf, final int off) {
        return ((buf[off] & 0xFF) << 24)
            | ((buf[off + 1] & 0xFF) << 16)
            | ((buf[off + 2] & 0xFF) << 8)
            | (buf[off + 3] & 0xFF);
    }

    private static long readLongBE(final byte[] buf, final int off) {
        return (((long) readIntBE(buf, off)) << 32) | (readIntBE(buf, off + 4) & 0xFFFF_FFFFL);
    }

    static int[] ringDelta(final int ring, final int index) {
        final int side = ring * 2;
        final int edge = index / side;
        final int offset = index % side;
        return switch (edge) {
            case 0 -> new int[] {-ring + offset, -ring};
            case 1 -> new int[] {ring, -ring + offset};
            case 2 -> new int[] {ring - offset, ring};
            default -> new int[] {-ring, ring - offset};
        };
    }

    static long packChunkKey(final int cx, final int cz) {
        return (((long) cz) << 32) | (cx & 0xFFFF_FFFFL);
    }

    static int unpackChunkX(final long key) {
        return (int) key;
    }

    static int unpackChunkZ(final long key) {
        return (int) (key >>> 32);
    }

    private static long computeClientRegistryHash64() {
        final int size = Block.BLOCK_STATE_REGISTRY.size();
        if (size <= 0) {
            return 0L;
        }
        final List<String> names = new ArrayList<>(size);
        for (int id = 0; id < size; id++) {
            final BlockState st = Block.BLOCK_STATE_REGISTRY.byId(id);
            names.add(st != null ? st.toString() : "");
        }
        return GoldLeafLodWireCodec.computeRegistryHash64(names);
    }
}
