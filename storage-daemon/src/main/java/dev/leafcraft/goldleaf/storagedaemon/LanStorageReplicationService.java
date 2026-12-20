package dev.leafcraft.goldleaf.storagedaemon;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Always-on consolidated LAN storage replication service for {@code :GoldLeaf:storage-daemon}
 * ({@code goldleaf-ADR-043} §2, §4, {@code STORAGE-01}, {@code STORAGE-02}, {@code STORAGE-06},
 * {@code STORAGE-07}, {@code S-002}, {@code S-004}).
 *
 * <p>Owns the independent {@code S_storage} membership plane ({@code 0x26} heartbeats), RAID-1
 * {@code 0x19}/{@code 0x1A} chunk-delta fan-out and manifest reconciliation into
 * {@link SingleSegmentChunkWal}, RAID-5/6 {@code 0x21} {@code GLEC} v1 Reed-Solomon cold-blob
 * storage with {@code storage-heal-grace-sec}-gated lowest-ID healing, and {@code 0x22}
 * playerdata mirroring. Bounded by the {@code replica-write-max-mbps} token bucket and isolated on
 * its own authenticated {@code storagePort}.</p>
 *
 * @governedBy goldleaf-ADR-036, goldleaf-ADR-043
 * @trace REQ-GL-SHARD-008, S-002, S-004
 */
public final class LanStorageReplicationService implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(LanStorageReplicationService.class);

    public static final int GLEC_FRAGMENT_MAGIC = 0x474C4543; // "GLEC"
    public static final byte GLEC_FRAGMENT_VERSION = 1;
    private static final int EC_WIRE_CHUNK_BYTES = 40_000;
    private static final long DEFAULT_RPC_TIMEOUT_MS = 3_000L;

    /** Injectable peer datagram sender (live UDP by default, loopback in Gate 1 tests). */
    @FunctionalInterface
    public interface PeerFrameSender {
        boolean send(String targetNodeId, byte[] frameBytes) throws IOException;
    }

    /** Immutable snapshot of a peer's {@code S_storage} membership state. */
    public record PeerStorageState(
        String storageNodeId,
        String localeGroup,
        String storageHost,
        int storagePort,
        long storageEpoch,
        long lastFrameSeq,
        int storageState,
        long lastSeenMs,
        long degradedSinceMs,
        long nvmeFreeMb,
        long walBacklogBytes,
        int replicaRegionCount,
        int ecFragmentCount,
        byte[] warmRegionBloom,
        long nvmeTotalMb,
        int storageWeightMilli
    ) {
        /** Backward-compatible 14-arg constructor deriving weight from {@code nvmeFreeMb}. */
        public PeerStorageState(
            final String storageNodeId,
            final String localeGroup,
            final String storageHost,
            final int storagePort,
            final long storageEpoch,
            final long lastFrameSeq,
            final int storageState,
            final long lastSeenMs,
            final long degradedSinceMs,
            final long nvmeFreeMb,
            final long walBacklogBytes,
            final int replicaRegionCount,
            final int ecFragmentCount,
            final byte[] warmRegionBloom
        ) {
            this(
                storageNodeId, localeGroup, storageHost, storagePort, storageEpoch, lastFrameSeq,
                storageState, lastSeenMs, degradedSinceMs, nvmeFreeMb, walBacklogBytes,
                replicaRegionCount, ecFragmentCount, warmRegionBloom,
                0L, DaemonStoragePlacement.computeStorageWeightMilli(nvmeFreeMb, 0L)
            );
        }

        public PeerStorageState {
            warmRegionBloom = warmRegionBloom == null
                ? new byte[DaemonStorageWireCodec.WARM_REGION_BLOOM_BYTES]
                : warmRegionBloom.clone();
            storageWeightMilli = storageWeightMilli <= 0
                ? DaemonStoragePlacement.computeStorageWeightMilli(nvmeFreeMb, nvmeTotalMb)
                : DaemonStoragePlacement.clampWeightMilli(storageWeightMilli);
        }

        @Override
        public byte[] warmRegionBloom() {
            return this.warmRegionBloom.clone();
        }

        public DaemonStoragePlacement.StorageMember toMember() {
            return new DaemonStoragePlacement.StorageMember(
                this.storageNodeId,
                this.localeGroup,
                this.storageWeightMilli,
                this.storageState
            );
        }

        public DaemonStoragePlacement.StorageHealCandidate toHealCandidate() {
            return new DaemonStoragePlacement.StorageHealCandidate(
                this.storageNodeId,
                this.localeGroup,
                this.storageState,
                this.nvmeFreeMb,
                this.nvmeTotalMb,
                this.ecFragmentCount,
                this.walBacklogBytes,
                this.storageWeightMilli
            );
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof PeerStorageState other)) {
                return false;
            }
            return this.storagePort == other.storagePort
                && this.storageEpoch == other.storageEpoch
                && this.lastFrameSeq == other.lastFrameSeq
                && this.storageState == other.storageState
                && this.lastSeenMs == other.lastSeenMs
                && this.degradedSinceMs == other.degradedSinceMs
                && this.nvmeFreeMb == other.nvmeFreeMb
                && this.walBacklogBytes == other.walBacklogBytes
                && this.replicaRegionCount == other.replicaRegionCount
                && this.ecFragmentCount == other.ecFragmentCount
                && this.nvmeTotalMb == other.nvmeTotalMb
                && this.storageWeightMilli == other.storageWeightMilli
                && Objects.equals(this.storageNodeId, other.storageNodeId)
                && Objects.equals(this.localeGroup, other.localeGroup)
                && Objects.equals(this.storageHost, other.storageHost)
                && Arrays.equals(this.warmRegionBloom, other.warmRegionBloom);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.storageNodeId, this.localeGroup, this.storageHost, this.storagePort,
                this.storageEpoch, this.lastFrameSeq, this.storageState, this.lastSeenMs,
                this.degradedSinceMs, this.nvmeFreeMb, this.walBacklogBytes, this.replicaRegionCount,
                this.ecFragmentCount, this.nvmeTotalMb, this.storageWeightMilli
            );
            return 31 * result + Arrays.hashCode(this.warmRegionBloom);
        }

        @Override
        public String toString() {
            return "PeerStorageState[storageNodeId=" + this.storageNodeId
                + ", localeGroup=" + this.localeGroup
                + ", storageHost=" + this.storageHost
                + ", storagePort=" + this.storagePort
                + ", storageEpoch=" + this.storageEpoch
                + ", lastFrameSeq=" + this.lastFrameSeq
                + ", storageState=" + this.storageState
                + ", lastSeenMs=" + this.lastSeenMs
                + ", degradedSinceMs=" + this.degradedSinceMs
                + ", nvmeFreeMb=" + this.nvmeFreeMb
                + ", walBacklogBytes=" + this.walBacklogBytes
                + ", replicaRegionCount=" + this.replicaRegionCount
                + ", ecFragmentCount=" + this.ecFragmentCount
                + ", warmRegionBloom=" + Arrays.toString(this.warmRegionBloom)
                + ", nvmeTotalMb=" + this.nvmeTotalMb
                + ", storageWeightMilli=" + this.storageWeightMilli + "]";
        }
    }

    /** Self-describing {@code GLEC} v1 fragment persisted under {@code <storage-root>/ec-shards/}. */
    public record StoredEcFragment(
        int dataShards,
        int parityShards,
        int shardIndex,
        long generation,
        int originalLength,
        int originalCrc32c,
        int shardCrc32c,
        byte[] payload
    ) {
        public StoredEcFragment {
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public byte[] payload() {
            return this.payload.clone();
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof StoredEcFragment other)) {
                return false;
            }
            return this.dataShards == other.dataShards
                && this.parityShards == other.parityShards
                && this.shardIndex == other.shardIndex
                && this.generation == other.generation
                && this.originalLength == other.originalLength
                && this.originalCrc32c == other.originalCrc32c
                && this.shardCrc32c == other.shardCrc32c
                && Arrays.equals(this.payload, other.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.dataShards, this.parityShards, this.shardIndex, this.generation,
                this.originalLength, this.originalCrc32c, this.shardCrc32c
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "StoredEcFragment[dataShards=" + this.dataShards
                + ", parityShards=" + this.parityShards
                + ", shardIndex=" + this.shardIndex
                + ", generation=" + this.generation
                + ", originalLength=" + this.originalLength
                + ", originalCrc32c=" + this.originalCrc32c
                + ", shardCrc32c=" + this.shardCrc32c
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    /** Persisted playerdata mirror record ({@code 0x22}). */
    public record StoredPlayerData(UUID playerId, long savedAtMillis, byte[] payload) {
        public StoredPlayerData {
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public byte[] payload() {
            return this.payload.clone();
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof StoredPlayerData other)) {
                return false;
            }
            return this.savedAtMillis == other.savedAtMillis
                && Objects.equals(this.playerId, other.playerId)
                && Arrays.equals(this.payload, other.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.playerId, this.savedAtMillis);
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "StoredPlayerData[playerId=" + this.playerId
                + ", savedAtMillis=" + this.savedAtMillis
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    /** Summary of one grace-gated offline healing pass ({@code STORAGE-06}). */
    public record HealReport(
        boolean healerAuthorized,
        int offlinePeersCount,
        int degradedPeersCount,
        int blobsInspected,
        int shardsHealed,
        long bytesHealed,
        int blobsThrottled
    ) {
    }

    private record EcBlobKey(String worldId, String storageCategory, int regionX, int regionZ) {
    }

    private record TrackedEcStripe(
        EcBlobKey key,
        int dataShards,
        int parityShards,
        long generation,
        int originalLength,
        int originalCrc32c,
        Map<Integer, String> shardOwners
    ) {
    }

    private static final class EcChunkAssembly {
        final int dataShards;
        final int parityShards;
        final int shardIndex;
        final long generation;
        final int originalLength;
        final int originalCrc32c;
        final int shardCrc32c;
        final int chunkCount;
        final byte[] @Nullable [] chunks;
        int received;

        EcChunkAssembly(final DaemonStorageWireCodec.EcBlobOp first) {
            this.dataShards = first.dataShards();
            this.parityShards = first.parityShards();
            this.shardIndex = first.shardIndex();
            this.generation = first.generation();
            this.originalLength = first.originalLength();
            this.originalCrc32c = first.originalCrc32c();
            this.shardCrc32c = first.shardCrc32c();
            this.chunkCount = Math.max(1, first.chunkCount());
            this.chunks = new byte[this.chunkCount][];
        }

        synchronized byte @Nullable [] addAndAssemble(final int index, final byte[] data) {
            if (index < 0 || index >= this.chunkCount) {
                return null;
            }
            if (this.chunks[index] == null) {
                this.chunks[index] = data;
                this.received++;
            }
            if (this.received < this.chunkCount) {
                return null;
            }
            int total = 0;
            for (final byte[] part : this.chunks) {
                if (part != null) {
                    total += part.length;
                }
            }
            final byte[] joined = new byte[total];
            int off = 0;
            for (final byte[] part : this.chunks) {
                if (part != null) {
                    System.arraycopy(part, 0, joined, off, part.length);
                    off += part.length;
                }
            }
            return joined;
        }
    }

    private final StorageDaemonConfig config;
    private final SingleSegmentChunkWal wal;
    private final RegionWalCompactor compactor;
    private final Path ecShardsRoot;
    private final Path playerDataRoot;
    private final LongSupplier wallClockMs;
    private final LongSupplier nanoClock;
    private final long storageEpoch;
    private final @Nullable PeerFrameSender customSender;

    private final ConcurrentHashMap<String, InetSocketAddress> peerEndpoints = new ConcurrentHashMap<>();
    private final List<InetSocketAddress> quicksilverSeedEndpoints;
    private final ConcurrentHashMap<String, PeerStorageState> peerStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> computeHibernatedHints = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<EcBlobKey, TrackedEcStripe> trackedEcStripes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, EcChunkAssembly> inboundEcPutAssemblies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, EcChunkAssembly> inboundEcGetAssemblies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<Integer>> pendingEcPutAcks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<StoredEcFragment>> pendingEcGets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<StoredPlayerData>> pendingPlayerGets =
        new ConcurrentHashMap<>();

    // Token-bucket write ceiling (STORAGE-06)
    private final Object pacingLock = new Object();
    private final double maxBytesPerSec;
    private final double bucketBurstBytes;
    private double availableWriteTokens;
    private long lastTokenRefillNanos;

    private final AtomicLong heartbeatSeq = new AtomicLong(0L);
    private final AtomicLong ecGenerationClock = new AtomicLong(1L);
    private final AtomicLong framesSent = new AtomicLong(0L);
    private final AtomicLong framesReceived = new AtomicLong(0L);
    private final AtomicLong framesRejected = new AtomicLong(0L);
    private final AtomicLong deltasReplicatedOut = new AtomicLong(0L);
    private final AtomicLong deltasIngestedIn = new AtomicLong(0L);
    private final AtomicLong raidRemapsOnComputeSleep = new AtomicLong(0L);
    private final AtomicLong pacingThrottles = new AtomicLong(0L);
    private final AtomicLong localEcFragmentCount = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private @Nullable DatagramChannel udpChannel;
    private @Nullable Thread udpIoThread;

    public LanStorageReplicationService(
        final StorageDaemonConfig config,
        final SingleSegmentChunkWal wal,
        final RegionWalCompactor compactor
    ) throws IOException {
        this(config, wal, compactor, null, System::currentTimeMillis, System::nanoTime);
    }

    public LanStorageReplicationService(
        final StorageDaemonConfig config,
        final SingleSegmentChunkWal wal,
        final RegionWalCompactor compactor,
        final @Nullable PeerFrameSender customSender,
        final LongSupplier wallClockMs,
        final LongSupplier nanoClock
    ) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        this.wal = Objects.requireNonNull(wal, "wal");
        this.compactor = Objects.requireNonNull(compactor, "compactor");
        this.customSender = customSender;
        this.wallClockMs = Objects.requireNonNull(wallClockMs, "wallClockMs");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.storageEpoch = Math.max(1L, wallClockMs.getAsLong());

        final Path root = config.resolvedStorageRoot();
        this.ecShardsRoot = root.resolve("ec-shards").toAbsolutePath().normalize();
        this.playerDataRoot = root.resolve("playerdata-mirror").toAbsolutePath().normalize();
        Files.createDirectories(this.ecShardsRoot);
        Files.createDirectories(this.playerDataRoot);

        this.maxBytesPerSec = (double) config.raid().replicaWriteMaxMbps() * 1024.0D * 1024.0D;
        this.bucketBurstBytes = Math.max(this.maxBytesPerSec, 1024.0D * 1024.0D);
        this.availableWriteTokens = this.bucketBurstBytes;
        this.lastTokenRefillNanos = nanoClock.getAsLong();

        this.quicksilverSeedEndpoints = parseConfiguredPeers();
        seedExistingEcFragments();
    }

    /** Binds the dedicated authenticated UDP {@code storagePort} listener ({@code STORAGE-07}). */
    public synchronized void startUdpListener() throws IOException {
        if (this.closed.get()) {
            throw new IllegalStateException("LanStorageReplicationService is closed");
        }
        if (this.udpChannel != null) {
            return;
        }
        final DatagramChannel ch = DatagramChannel.open();
        try {
            ch.bind(new InetSocketAddress(this.config.daemon().bindHost(), this.config.daemon().storagePort()));
            ch.configureBlocking(true);
        } catch (final IOException ex) {
            try {
                ch.close();
            } catch (final IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
        this.udpChannel = ch;
        final Thread thread = new Thread(() -> runUdpReceiveLoop(ch), "GoldLeaf-StorageDaemon-LAN");
        thread.setDaemon(true);
        this.udpIoThread = thread;
        thread.start();
    }

    /** Returns the actually bound local UDP port when {@link #startUdpListener()} is active, or config port. */
    public synchronized int boundStoragePort() {
        if (this.udpChannel != null) {
            try {
                final SocketAddress local = this.udpChannel.getLocalAddress();
                if (local instanceof final InetSocketAddress inet) {
                    return inet.getPort();
                }
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-LAN S-004] Failed reading local bound UDP storage port: {}", ex.getMessage());
                return this.config.daemon().storagePort();
            }
        }
        return this.config.daemon().storagePort();
    }

    /** Registers or updates a static/dynamic peer storage daemon endpoint. */
    public void registerPeer(
        final String peerNodeId,
        final String localeGroup,
        final String host,
        final int port,
        final long nowMs
    ) {
        Objects.requireNonNull(peerNodeId, "peerNodeId");
        if (peerNodeId.equals(this.config.daemon().nodeId())) {
            return;
        }
        this.peerEndpoints.put(peerNodeId, new InetSocketAddress(host, port));
        this.peerStates.computeIfAbsent(peerNodeId, id -> new PeerStorageState(
            id,
            localeGroup,
            host,
            port,
            1L,
            0L,
            DaemonStoragePlacement.STORAGE_STATE_ONLINE,
            nowMs,
            0L,
            0L,
            0L,
            0,
            0,
            new byte[DaemonStorageWireCodec.WARM_REGION_BLOOM_BYTES]
        ));
    }

    /**
     * Records an informational {@code S_compute} hibernation/wake hint without altering
     * {@code S_storage} placement or triggering any RAID/EC remapping ({@code STORAGE-02}).
     */
    public void recordComputeStateHint(final String nodeId, final boolean computeHibernated) {
        Objects.requireNonNull(nodeId, "nodeId");
        this.computeHibernatedHints.put(nodeId, computeHibernated);
        // STORAGE-02: Compute sleep/wake never removes a node from S_storage and triggers 0 remaps.
    }

    public boolean isComputeHibernatedHint(final String nodeId) {
        return Boolean.TRUE.equals(this.computeHibernatedHints.get(nodeId));
    }

    /** Returns the full current {@code S_storage} membership view (self + known peers). */
    public List<DaemonStoragePlacement.StorageMember> currentStorageMembers() {
        final List<DaemonStoragePlacement.StorageMember> members = new ArrayList<>(this.peerStates.size() + 1);
        final long[] localSpace = probeLocalNvmeSpaceMb();
        final int localWeight = DaemonStoragePlacement.computeStorageWeightMilli(localSpace[0], localSpace[1]);
        members.add(new DaemonStoragePlacement.StorageMember(
            this.config.daemon().nodeId(),
            this.config.daemon().localeGroup(),
            localWeight,
            DaemonStoragePlacement.STORAGE_STATE_ONLINE
        ));
        for (final PeerStorageState state : this.peerStates.values()) {
            members.add(state.toMember());
        }
        return List.copyOf(members);
    }

    private List<DaemonStoragePlacement.StorageHealCandidate> currentHealCandidates() {
        final List<DaemonStoragePlacement.StorageHealCandidate> candidates = new ArrayList<>(this.peerStates.size() + 1);
        final long[] localSpace = probeLocalNvmeSpaceMb();
        final int localWeight = DaemonStoragePlacement.computeStorageWeightMilli(localSpace[0], localSpace[1]);
        candidates.add(new DaemonStoragePlacement.StorageHealCandidate(
            this.config.daemon().nodeId(),
            this.config.daemon().localeGroup(),
            DaemonStoragePlacement.STORAGE_STATE_ONLINE,
            localSpace[0],
            localSpace[1],
            (int) Math.min(Integer.MAX_VALUE, this.localEcFragmentCount.get()),
            this.wal.totalWalDiskBytes(),
            localWeight
        ));
        for (final PeerStorageState state : this.peerStates.values()) {
            candidates.add(state.toHealCandidate());
        }
        return candidates;
    }

    private long[] probeLocalNvmeSpaceMb() {
        try {
            final var store = Files.getFileStore(this.config.resolvedStorageRoot());
            final long freeMb = Math.max(0L, store.getUsableSpace() / (1024L * 1024L));
            final long totalMb = Math.max(freeMb, store.getTotalSpace() / (1024L * 1024L));
            return new long[] {freeMb, totalMb};
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-LAN S-004] Failed probing usable NVMe space on storage root: {}", ex.getMessage());
            return new long[] {0L, 0L};
        }
    }

    public @Nullable PeerStorageState peerState(final String peerNodeId) {
        return this.peerStates.get(peerNodeId);
    }

    /**
     * Emits an authenticated {@code 0x26} {@code FRAME_STORAGE_HEARTBEAT} to all peers and
     * Quicksilver seeds ({@code goldleaf-ADR-043} §4.2).
     */
    public int emitStorageHeartbeat(final long nowMs) throws IOException {
        ensureOpen();
        final DaemonStorageWireCodec.StorageHeartbeat hb = buildLocalHeartbeat(nowMs);
        final byte[] wire = DaemonStorageWireCodec.encodeStorageHeartbeat(hb, this.config.daemon().clusterSecret());
        int sent = 0;
        for (final String peerId : this.peerEndpoints.keySet()) {
            if (sendToPeer(peerId, wire)) {
                sent++;
            }
        }
        if (this.udpChannel != null && !this.quicksilverSeedEndpoints.isEmpty()) {
            for (final InetSocketAddress seed : this.quicksilverSeedEndpoints) {
                try {
                    this.udpChannel.send(ByteBuffer.wrap(wire), seed);
                    sent++;
                } catch (final IOException ex) {
                    LOGGER.debug("[GoldLeaf-LAN] Seed heartbeat send failed to {}: {}", seed, ex.getMessage());
                }
            }
        }
        return sent;
    }

    public DaemonStorageWireCodec.StorageHeartbeat buildLocalHeartbeat(final long nowMs) {
        final long[] localSpace = probeLocalNvmeSpaceMb();
        final long freeMb = localSpace[0];
        final long totalMb = localSpace[1];
        final int weightMilli = DaemonStoragePlacement.computeStorageWeightMilli(freeMb, totalMb);
        return new DaemonStorageWireCodec.StorageHeartbeat(
            this.config.daemon().nodeId(),
            this.config.daemon().localeGroup(),
            this.config.daemon().bindHost(),
            boundStoragePort(),
            this.storageEpoch,
            this.heartbeatSeq.incrementAndGet(),
            DaemonStoragePlacement.STORAGE_STATE_ONLINE,
            freeMb,
            this.wal.totalWalDiskBytes(),
            this.compactor.warmRegionCount(),
            (int) Math.min(Integer.MAX_VALUE, this.localEcFragmentCount.get()),
            nowMs,
            this.compactor.buildWarmRegionBloom(),
            totalMb,
            weightMilli
        );
    }

    /**
     * Advances the {@code S_storage} peer state machine ({@code ONLINE -> DEGRADED} at
     * {@code storage-suspect-timeout-ms}, {@code DEGRADED -> OFFLINE} only after continuous
     * {@code storage-heal-grace-sec}) ({@code STORAGE-06}).
     */
    public void evaluatePeerHealth(final long nowMs) {
        final long suspectMs = this.config.raid().storageSuspectTimeoutMs();
        final long healGraceMs = (long) this.config.raid().storageHealGraceSec() * 1_000L;
        for (final Map.Entry<String, PeerStorageState> entry : this.peerStates.entrySet()) {
            final PeerStorageState cur = entry.getValue();
            final long silentMs = Math.max(0L, nowMs - cur.lastSeenMs());
            if (cur.storageState() == DaemonStoragePlacement.STORAGE_STATE_ONLINE && silentMs >= suspectMs) {
                entry.setValue(new PeerStorageState(
                    cur.storageNodeId(), cur.localeGroup(), cur.storageHost(), cur.storagePort(),
                    cur.storageEpoch(), cur.lastFrameSeq(), DaemonStoragePlacement.STORAGE_STATE_DEGRADED,
                    cur.lastSeenMs(), nowMs, cur.nvmeFreeMb(), cur.walBacklogBytes(),
                    cur.replicaRegionCount(), cur.ecFragmentCount(), cur.warmRegionBloom()
                ));
            } else if (cur.storageState() == DaemonStoragePlacement.STORAGE_STATE_DEGRADED) {
                final long degradedBase = cur.degradedSinceMs() > 0L ? cur.degradedSinceMs() : cur.lastSeenMs();
                if ((nowMs - degradedBase) >= healGraceMs) {
                    entry.setValue(new PeerStorageState(
                        cur.storageNodeId(), cur.localeGroup(), cur.storageHost(), cur.storagePort(),
                        cur.storageEpoch(), cur.lastFrameSeq(), DaemonStoragePlacement.STORAGE_STATE_OFFLINE,
                        cur.lastSeenMs(), degradedBase, cur.nvmeFreeMb(), cur.walBacklogBytes(),
                        cur.replicaRegionCount(), cur.ecFragmentCount(), cur.warmRegionBloom()
                    ));
                }
            }
        }
    }

    /**
     * Fans out one dirty chunk delta ({@code 0x1A} inside {@code 0x24}) to the {@code RF - 1}
     * designated {@code STORAGE_ONLINE} backup peers selected over {@code S_storage}
     * ({@code STORAGE-01}, {@code STORAGE-02}, {@code STORAGE-06}).
     */
    public List<String> replicateChunkDelta(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final int chunkIndex,
        final byte[] payload
    ) throws IOException {
        ensureOpen();
        final List<String> backups = DaemonStoragePlacement.selectBackupStorageNodes(
            worldId,
            regionX,
            regionZ,
            this.config.daemon().nodeId(),
            currentStorageMembers(),
            this.config.raid().replicationFactor()
        );
        if (backups.isEmpty()) {
            return List.of();
        }
        final long contentHash = DaemonStorageWireCodec.computeContentHash64(payload);
        final int crc32c = DaemonStorageWireCodec.computeCrc32c(payload);
        final byte[] inner = DaemonStorageWireCodec.encodeLcaChunkDelta(
            new DaemonStorageWireCodec.LcaChunkDelta(
                worldId, storageCategory, regionX, regionZ, chunkIndex, contentHash, crc32c, payload
            )
        );
        final byte[] wire = DaemonStorageWireCodec.wrapPeerFrame(inner, this.config.daemon().clusterSecret());
        final List<String> delivered = new ArrayList<>(backups.size());
        for (final String peerId : backups) {
            if (!tryConsumeWriteTokens(wire.length)) {
                this.pacingThrottles.incrementAndGet();
                break;
            }
            if (sendToPeer(peerId, wire)) {
                delivered.add(peerId);
                this.deltasReplicatedOut.incrementAndGet();
            }
        }
        return List.copyOf(delivered);
    }

    /**
     * Sends an authenticated {@code 0x19} manifest request to {@code targetPeerId} so the peer
     * streams back only missing or mismatched {@code 0x1A} chunks.
     */
    public boolean requestManifestReconciliation(
        final String targetPeerId,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) throws IOException {
        ensureOpen();
        final RegionWalCompactor.RegionManifest local = this.compactor.buildRegionManifest(
            worldId, storageCategory, regionX, regionZ
        );
        final byte[] inner = DaemonStorageWireCodec.encodeLcaManifestSync(
            new DaemonStorageWireCodec.LcaManifestSync(
                worldId,
                storageCategory,
                regionX,
                regionZ,
                this.config.daemon().nodeId(),
                local.chunkIndices(),
                local.contentHashes()
            )
        );
        final byte[] wire = DaemonStorageWireCodec.wrapPeerFrame(inner, this.config.daemon().clusterSecret());
        return sendToPeer(targetPeerId, wire);
    }

    /**
     * Erasure-encodes a cold {@code .lca} blob into {@code k + m} systematic Cauchy shards and
     * distributes them across {@code STORAGE_ONLINE} {@code S_storage} peers via {@code 0x21}
     * ({@code STORAGE-01}, {@code STORAGE-02}, {@code STORAGE-06}).
     */
    public boolean archiveColdBlobErasure(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final byte[] blobBytes
    ) throws IOException {
        ensureOpen();
        Objects.requireNonNull(blobBytes, "blobBytes");
        final int k = this.config.raid().ecDataShards();
        final int m = this.config.raid().ecParityShards();
        final int total = k + m;
        final List<String> targets = DaemonStoragePlacement.selectEcStripeNodes(
            worldId, regionX, regionZ, currentStorageMembers(), k, m
        );
        if (targets.size() < total) {
            LOGGER.warn(
                "[GoldLeaf-LAN STORAGE-02] Insufficient STORAGE_ONLINE peers for ({}+{}) EC stripe: have {}",
                k, m, targets.size()
            );
            return false;
        }
        final byte[][] shards = DaemonReedSolomonCodec.encode(blobBytes, k, m);
        final long generation = this.ecGenerationClock.incrementAndGet();
        final int originalCrc = DaemonStorageWireCodec.computeCrc32c(blobBytes);
        final long nowMs = this.wallClockMs.getAsLong();
        final Map<Integer, String> owners = new LinkedHashMap<>();
        int storedCount = 0;

        for (int shardIdx = 0; shardIdx < total; shardIdx++) {
            final String targetNode = targets.get(shardIdx);
            final byte[] shardPayload = shards[shardIdx];
            final int shardCrc = DaemonStorageWireCodec.computeCrc32c(shardPayload);
            final StoredEcFragment fragment = new StoredEcFragment(
                k, m, shardIdx, generation, blobBytes.length, originalCrc, shardCrc, shardPayload
            );
            if (targetNode.equals(this.config.daemon().nodeId())) {
                writeLocalEcFragment(worldId, storageCategory, regionX, regionZ, fragment);
                owners.put(shardIdx, targetNode);
                storedCount++;
            } else {
                if (!tryConsumeWriteTokens(shardPayload.length)) {
                    this.pacingThrottles.incrementAndGet();
                    continue;
                }
                if (putRemoteEcFragment(targetNode, worldId, storageCategory, regionX, regionZ, fragment, nowMs)) {
                    owners.put(shardIdx, targetNode);
                    storedCount++;
                }
            }
        }
        if (storedCount < k) {
            return false;
        }
        final EcBlobKey key = new EcBlobKey(
            RegionWalCompactor.sanitizeSegment(worldId, "worldId"),
            RegionWalCompactor.sanitizeSegment(storageCategory, "storageCategory"),
            regionX,
            regionZ
        );
        this.trackedEcStripes.put(
            key,
            new TrackedEcStripe(key, k, m, generation, blobBytes.length, originalCrc, owners)
        );
        return true;
    }

    /**
     * Reconstructs a cold {@code .lca} blob from any {@code >= k} healthy {@code GLEC} shards across
     * local NVMe and {@code STORAGE_ONLINE} peers, verifying {@code originalCrc32c} fail-closed
     * ({@code S-004}).
     */
    public byte @Nullable [] fetchAndReconstructColdBlob(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) throws IOException {
        ensureOpen();
        final EcBlobKey key = new EcBlobKey(
            RegionWalCompactor.sanitizeSegment(worldId, "worldId"),
            RegionWalCompactor.sanitizeSegment(storageCategory, "storageCategory"),
            regionX,
            regionZ
        );
        final TrackedEcStripe stripe = this.trackedEcStripes.get(key);
        final int k = stripe != null ? stripe.dataShards() : this.config.raid().ecDataShards();
        final int m = stripe != null ? stripe.parityShards() : this.config.raid().ecParityShards();
        final int total = k + m;
        final List<String> candidates = new ArrayList<>();
        if (stripe != null) {
            for (final String owner : stripe.shardOwners().values()) {
                if (!candidates.contains(owner)) {
                    candidates.add(owner);
                }
            }
        }
        for (final DaemonStoragePlacement.StorageMember member : currentStorageMembers()) {
            if (member.isOnline() && !candidates.contains(member.storageNodeId())) {
                candidates.add(member.storageNodeId());
            }
        }

        final byte[][] shardPayloads = new byte[total][];
        final boolean[] present = new boolean[total];
        int presentCount = 0;
        long bestGen = stripe != null ? stripe.generation() : -1L;
        int originalLength = stripe != null ? stripe.originalLength() : -1;
        int originalCrc = stripe != null ? stripe.originalCrc32c() : 0;

        for (final String nodeId : candidates) {
            if (presentCount >= k) {
                break;
            }
            final StoredEcFragment frag;
            if (nodeId.equals(this.config.daemon().nodeId())) {
                frag = readLatestLocalEcFragment(key.worldId(), key.storageCategory(), regionX, regionZ);
            } else {
                final PeerStorageState ps = this.peerStates.get(nodeId);
                if (ps != null && ps.storageState() != DaemonStoragePlacement.STORAGE_STATE_ONLINE) {
                    continue;
                }
                frag = fetchRemoteEcFragment(nodeId, key.worldId(), key.storageCategory(), regionX, regionZ);
            }
            if (frag == null || frag.shardIndex() < 0 || frag.shardIndex() >= total) {
                continue;
            }
            if (bestGen >= 0L && frag.generation() < bestGen) {
                continue;
            }
            if (frag.generation() > bestGen) {
                Arrays.fill(shardPayloads, null);
                Arrays.fill(present, false);
                presentCount = 0;
                bestGen = frag.generation();
                originalLength = frag.originalLength();
                originalCrc = frag.originalCrc32c();
            } else if (originalLength < 0) {
                originalLength = frag.originalLength();
                originalCrc = frag.originalCrc32c();
            }
            if (!present[frag.shardIndex()]) {
                shardPayloads[frag.shardIndex()] = frag.payload();
                present[frag.shardIndex()] = true;
                presentCount++;
            }
        }
        if (presentCount < k || originalLength < 0) {
            return null;
        }
        final byte[] reconstructed = DaemonReedSolomonCodec.reconstruct(
            shardPayloads, present, k, m, originalLength
        );
        final int actualCrc = DaemonStorageWireCodec.computeCrc32c(reconstructed);
        if (actualCrc != originalCrc) {
            throw new IOException(
                "Reconstructed EC blob CRC-32C mismatch for " + key + " (expected=0x"
                    + Integer.toHexString(originalCrc) + ", actual=0x" + Integer.toHexString(actualCrc) + ", S-004)"
            );
        }
        return reconstructed;
    }

    /**
     * Grace-gated offline RAID/EC healing ({@code goldleaf-ADR-043} §4.2, {@code STORAGE-06}):
     * executes only after at least one peer has transitioned to {@code STORAGE_OFFLINE}
     * ({@code >= storage-heal-grace-sec}) and only on the lowest-ID {@code STORAGE_ONLINE} daemon,
     * bounded by {@code replica-write-max-mbps}.
     */
    public HealReport healDegradedBlobs(final long nowMs) throws IOException {
        ensureOpen();
        evaluatePeerHealth(nowMs);
        int offlineCount = 0;
        int degradedCount = 0;
        for (final PeerStorageState state : this.peerStates.values()) {
            if (state.storageState() == DaemonStoragePlacement.STORAGE_STATE_OFFLINE) {
                offlineCount++;
            } else if (state.storageState() == DaemonStoragePlacement.STORAGE_STATE_DEGRADED) {
                degradedCount++;
            }
        }
        final String healer = DaemonStoragePlacement.selectHealerCoordinator(currentStorageMembers());
        final boolean authorized = this.config.daemon().nodeId().equals(healer);
        if (!authorized || offlineCount == 0) {
            return new HealReport(authorized, offlineCount, degradedCount, 0, 0, 0L, 0);
        }

        int blobsInspected = 0;
        int shardsHealed = 0;
        long bytesHealed = 0L;
        int blobsThrottled = 0;

        for (final TrackedEcStripe stripe : new ArrayList<>(this.trackedEcStripes.values())) {
            blobsInspected++;
            final List<String> onlineTargets = DaemonStoragePlacement.selectEcStripeNodes(
                stripe.key().worldId(),
                stripe.key().regionX(),
                stripe.key().regionZ(),
                currentStorageMembers(),
                stripe.dataShards(),
                stripe.parityShards()
            );
            final int total = stripe.dataShards() + stripe.parityShards();
            if (onlineTargets.size() < total) {
                continue;
            }
            final List<Integer> missingShards = new ArrayList<>();
            for (int shardIdx = 0; shardIdx < total; shardIdx++) {
                final String currentOwner = stripe.shardOwners().get(shardIdx);
                if (currentOwner == null || isPeerOffline(currentOwner)) {
                    missingShards.add(shardIdx);
                }
            }
            if (missingShards.isEmpty()) {
                continue;
            }
            final byte[] reconstructed = fetchAndReconstructColdBlob(
                stripe.key().worldId(),
                stripe.key().storageCategory(),
                stripe.key().regionX(),
                stripe.key().regionZ()
            );
            if (reconstructed == null) {
                continue;
            }
            final byte[][] fullShards = DaemonReedSolomonCodec.encode(
                reconstructed, stripe.dataShards(), stripe.parityShards()
            );
            final Map<Integer, String> updatedOwners = new LinkedHashMap<>(stripe.shardOwners());
            for (final int shardIdx : missingShards) {
                final byte[] shardPayload = fullShards[shardIdx];
                if (!tryConsumeWriteTokens(shardPayload.length)) {
                    this.pacingThrottles.incrementAndGet();
                    blobsThrottled++;
                    break;
                }
                final List<String> rankedReplacements = DaemonStoragePlacement.selectHeadroomRankedHealTargets(
                    stripe.key().worldId(),
                    stripe.key().regionX(),
                    stripe.key().regionZ(),
                    currentHealCandidates(),
                    updatedOwners.values(),
                    1,
                    DaemonStoragePlacement.DEFAULT_WAL_SOFT_CAP_BYTES
                );
                final String replacementOwner = !rankedReplacements.isEmpty()
                    ? rankedReplacements.get(0)
                    : pickReplacementOwner(onlineTargets, updatedOwners, shardIdx);
                if (replacementOwner == null) {
                    continue;
                }
                final StoredEcFragment healedFrag = new StoredEcFragment(
                    stripe.dataShards(),
                    stripe.parityShards(),
                    shardIdx,
                    stripe.generation(),
                    reconstructed.length,
                    stripe.originalCrc32c(),
                    DaemonStorageWireCodec.computeCrc32c(shardPayload),
                    shardPayload
                );
                final boolean ok;
                if (replacementOwner.equals(this.config.daemon().nodeId())) {
                    writeLocalEcFragment(
                        stripe.key().worldId(), stripe.key().storageCategory(),
                        stripe.key().regionX(), stripe.key().regionZ(), healedFrag
                    );
                    ok = true;
                } else {
                    ok = putRemoteEcFragment(
                        replacementOwner, stripe.key().worldId(), stripe.key().storageCategory(),
                        stripe.key().regionX(), stripe.key().regionZ(), healedFrag, nowMs
                    );
                }
                if (ok) {
                    updatedOwners.put(shardIdx, replacementOwner);
                    shardsHealed++;
                    bytesHealed += shardPayload.length;
                }
            }
            this.trackedEcStripes.put(
                stripe.key(),
                new TrackedEcStripe(
                    stripe.key(), stripe.dataShards(), stripe.parityShards(),
                    stripe.generation(), stripe.originalLength(), stripe.originalCrc32c(), updatedOwners
                )
            );
        }
        return new HealReport(
            true, offlineCount, degradedCount, blobsInspected, shardsHealed, bytesHealed, blobsThrottled
        );
    }

    /**
     * Persists playerdata locally (LWW by {@code savedAtMillis}) and mirrors via {@code 0x22} to
     * {@code RF - 1} {@code STORAGE_ONLINE} backup daemons ({@code STORAGE-01}).
     */
    public List<String> replicatePlayerData(
        final UUID playerId,
        final long savedAtMillis,
        final byte[] payload,
        final long nowMs
    ) throws IOException {
        ensureOpen();
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(payload, "payload");
        writeLocalPlayerData(playerId, savedAtMillis, payload, nowMs);
        final int bucketX = (int) (playerId.getMostSignificantBits() >>> 32);
        final int bucketZ = (int) (playerId.getLeastSignificantBits() >>> 32);
        final List<String> backups = DaemonStoragePlacement.selectBackupStorageNodes(
            "playerdata",
            bucketX,
            bucketZ,
            this.config.daemon().nodeId(),
            currentStorageMembers(),
            this.config.raid().replicationFactor()
        );
        if (backups.isEmpty()) {
            return List.of();
        }
        final DaemonStorageWireCodec.PlayerDataBackupOp op = new DaemonStorageWireCodec.PlayerDataBackupOp(
            DaemonStorageWireCodec.PLAYER_DATA_OP_PUT,
            UUID.randomUUID(),
            this.config.daemon().nodeId(),
            playerId,
            savedAtMillis,
            true,
            nowMs,
            payload
        );
        final byte[] wire = DaemonStorageWireCodec.encodePlayerDataBackupOp(op, this.config.daemon().clusterSecret());
        final List<String> delivered = new ArrayList<>(backups.size());
        for (final String peerId : backups) {
            if (!tryConsumeWriteTokens(wire.length)) {
                this.pacingThrottles.incrementAndGet();
                break;
            }
            if (sendToPeer(peerId, wire)) {
                delivered.add(peerId);
            }
        }
        return List.copyOf(delivered);
    }

    /** Fetches playerdata from local mirror first, falling back to a {@code 0x22} peer GET. */
    public @Nullable StoredPlayerData fetchPlayerData(
        final UUID playerId,
        final @Nullable String fallbackPeerId
    ) throws IOException {
        ensureOpen();
        final StoredPlayerData local = readLocalPlayerData(playerId);
        if (local != null || fallbackPeerId == null) {
            return local;
        }
        final UUID reqId = UUID.randomUUID();
        final CompletableFuture<StoredPlayerData> future = new CompletableFuture<>();
        this.pendingPlayerGets.put(reqId, future);
        try {
            final byte[] wire = DaemonStorageWireCodec.encodePlayerDataBackupOp(
                new DaemonStorageWireCodec.PlayerDataBackupOp(
                    DaemonStorageWireCodec.PLAYER_DATA_OP_GET,
                    reqId,
                    this.config.daemon().nodeId(),
                    playerId,
                    0L,
                    false,
                    this.wallClockMs.getAsLong(),
                    new byte[0]
                ),
                this.config.daemon().clusterSecret()
            );
            if (!sendToPeer(fallbackPeerId, wire)) {
                return null;
            }
            return future.get(DEFAULT_RPC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOGGER.warn("[GoldLeaf-LAN S-004] 0x22 playerdata GET interrupted for {} from {}: {}",
                playerId, fallbackPeerId, ex.getMessage());
            return null;
        } catch (final Exception ex) {
            LOGGER.warn("[GoldLeaf-LAN S-004] 0x22 playerdata GET failed for {} from {}: {}",
                playerId, fallbackPeerId, ex.getMessage());
            return null;
        } finally {
            this.pendingPlayerGets.remove(reqId);
        }
    }

    /**
     * Authenticates and dispatches a single inbound {@code LSHD} v1 LAN storage frame
     * ({@code 0x24}-wrapped {@code 0x19}/{@code 0x1A}, {@code 0x21}, {@code 0x22}, {@code 0x26})
     * fail-closed ({@code STORAGE-07}, {@code S-004}).
     */
    public boolean handleInboundFrame(final byte[] frameBytes) {
        if (this.closed.get() || frameBytes == null || frameBytes.length < 6) {
            this.framesRejected.incrementAndGet();
            return false;
        }
        this.framesReceived.incrementAndGet();
        final String secret = this.config.daemon().clusterSecret();
        try {
            final byte outerType = DaemonHistoryWireCodec.peekFrameType(frameBytes);
            switch (outerType) {
                case DaemonStorageWireCodec.FRAME_AUTHENTICATED_ENVELOPE -> {
                    final byte[] inner = DaemonStorageWireCodec.unwrapPeerFrame(frameBytes, secret);
                    final byte innerType = DaemonHistoryWireCodec.peekFrameType(inner);
                    if (innerType == DaemonStorageWireCodec.FRAME_LCA_CHUNK_DELTA) {
                        handleInboundChunkDelta(DaemonStorageWireCodec.decodeLcaChunkDelta(inner));
                        return true;
                    }
                    if (innerType == DaemonStorageWireCodec.FRAME_LCA_MANIFEST_SYNC) {
                        handleInboundManifestSync(DaemonStorageWireCodec.decodeLcaManifestSync(inner));
                        return true;
                    }
                    this.framesRejected.incrementAndGet();
                    return false;
                }
                case DaemonStorageWireCodec.FRAME_EC_BLOB_OP -> {
                    final DaemonStorageWireCodec.EcBlobOp op =
                        DaemonStorageWireCodec.decodeEcBlobOp(frameBytes, secret);
                    verifyClockSkew(op.timestampMillis());
                    handleInboundEcBlobOp(op);
                    return true;
                }
                case DaemonStorageWireCodec.FRAME_PLAYER_DATA_BACKUP -> {
                    final DaemonStorageWireCodec.PlayerDataBackupOp op =
                        DaemonStorageWireCodec.decodePlayerDataBackupOp(frameBytes, secret);
                    verifyClockSkew(op.timestampMillis());
                    handleInboundPlayerDataOp(op);
                    return true;
                }
                case DaemonStorageWireCodec.FRAME_STORAGE_HEARTBEAT -> {
                    final DaemonStorageWireCodec.StorageHeartbeat hb =
                        DaemonStorageWireCodec.decodeStorageHeartbeat(frameBytes, secret);
                    verifyClockSkew(hb.timestampMillis());
                    handleInboundHeartbeat(hb);
                    return true;
                }
                default -> {
                    this.framesRejected.incrementAndGet();
                    LOGGER.warn(
                        "[GoldLeaf-LAN STORAGE-07 S-004] Rejected unauthenticated or unsupported frame type 0x{}",
                        Integer.toHexString(outerType & 0xFF)
                    );
                    return false;
                }
            }
        } catch (final IOException | IllegalArgumentException ex) {
            this.framesRejected.incrementAndGet();
            LOGGER.warn("[GoldLeaf-LAN STORAGE-07 S-004] Rejected inbound LAN frame: {}", ex.getMessage());
            return false;
        }
    }

    public @Nullable StoredEcFragment readLatestLocalEcFragment(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) throws IOException {
        final Path dir = this.ecShardsRoot
            .resolve(RegionWalCompactor.sanitizeSegment(worldId, "worldId"))
            .resolve(RegionWalCompactor.sanitizeSegment(storageCategory, "storageCategory"));
        if (!Files.isDirectory(dir)) {
            return null;
        }
        final String prefix = "r." + regionX + "." + regionZ + ".g";
        StoredEcFragment best = null;
        try (var stream = Files.list(dir)) {
            for (final Path candidate : stream.toList()) {
                final String name = candidate.getFileName().toString();
                if (!name.startsWith(prefix) || !name.endsWith(".ec")) {
                    continue;
                }
                final StoredEcFragment frag = readGlecFragmentFile(candidate);
                if (frag != null && (best == null || frag.generation() > best.generation())) {
                    best = frag;
                }
            }
        }
        return best;
    }

    public @Nullable StoredPlayerData readLocalPlayerData(final UUID playerId) throws IOException {
        Objects.requireNonNull(playerId, "playerId");
        final Path dataPath = this.playerDataRoot.resolve(playerId + ".dat");
        final Path metaPath = this.playerDataRoot.resolve(playerId + ".meta");
        if (!Files.isRegularFile(dataPath)) {
            return null;
        }
        final byte[] payload = Files.readAllBytes(dataPath);
        long savedAt = Files.getLastModifiedTime(dataPath).toMillis();
        if (Files.isRegularFile(metaPath)) {
            try (DataInputStream in = new DataInputStream(Files.newInputStream(metaPath))) {
                savedAt = in.readLong();
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-LAN S-004] Corrupt playerdata meta for {}: {}", playerId, ex.getMessage());
            }
        }
        return new StoredPlayerData(playerId, savedAt, payload);
    }

    public long framesSent() {
        return this.framesSent.get();
    }

    public long framesReceived() {
        return this.framesReceived.get();
    }

    public long framesRejected() {
        return this.framesRejected.get();
    }

    public long deltasReplicatedOut() {
        return this.deltasReplicatedOut.get();
    }

    public long deltasIngestedIn() {
        return this.deltasIngestedIn.get();
    }

    public long raidRemapsOnComputeSleep() {
        return this.raidRemapsOnComputeSleep.get();
    }

    public long pacingThrottles() {
        return this.pacingThrottles.get();
    }

    public long localEcFragmentCount() {
        return this.localEcFragmentCount.get();
    }

    @Override
    public void close() throws IOException {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        final DatagramChannel ch;
        final Thread io;
        synchronized (this) {
            ch = this.udpChannel;
            io = this.udpIoThread;
            this.udpChannel = null;
            this.udpIoThread = null;
        }
        IOException firstError = null;
        if (ch != null) {
            try {
                ch.close();
            } catch (final IOException ex) {
                firstError = ex;
            }
        }
        if (io != null) {
            io.interrupt();
            try {
                io.join(2_000L);
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        for (final CompletableFuture<Integer> f : this.pendingEcPutAcks.values()) {
            f.cancel(false);
        }
        this.pendingEcPutAcks.clear();
        for (final CompletableFuture<StoredEcFragment> f : this.pendingEcGets.values()) {
            f.cancel(false);
        }
        this.pendingEcGets.clear();
        for (final CompletableFuture<StoredPlayerData> f : this.pendingPlayerGets.values()) {
            f.cancel(false);
        }
        this.pendingPlayerGets.clear();
        if (firstError != null) {
            throw firstError;
        }
    }

    private void handleInboundChunkDelta(final DaemonStorageWireCodec.LcaChunkDelta delta) throws IOException {
        final String safeWorld = RegionWalCompactor.sanitizeSegment(delta.worldId(), "worldId");
        final String safeCat = RegionWalCompactor.sanitizeSegment(delta.storageCategory(), "storageCategory");
        final long nowMs = this.wallClockMs.getAsLong();
        this.wal.append(
            safeWorld,
            safeCat,
            delta.regionX(),
            delta.regionZ(),
            delta.chunkIndex(),
            delta.contentHash(),
            delta.chunkPayload(),
            nowMs
        );
        this.deltasIngestedIn.incrementAndGet();
        // Trigger size-based compaction only if this region crossed compact-region-mb (STORAGE-05).
        this.compactor.compactEligibleRegions();
    }

    private void handleInboundManifestSync(final DaemonStorageWireCodec.LcaManifestSync req) throws IOException {
        final String safeWorld = RegionWalCompactor.sanitizeSegment(req.worldId(), "worldId");
        final String safeCat = RegionWalCompactor.sanitizeSegment(req.storageCategory(), "storageCategory");
        final RegionWalCompactor.RegionManifest local = this.compactor.buildRegionManifest(
            safeWorld, safeCat, req.regionX(), req.regionZ()
        );
        final Map<Integer, Long> requesterHashes = new LinkedHashMap<>();
        final int[] reqIdx = req.chunkIndices();
        final long[] reqHashes = req.contentHashes();
        for (int i = 0; i < reqIdx.length; i++) {
            requesterHashes.put(reqIdx[i], reqHashes[i]);
        }
        final int[] localIdx = local.chunkIndices();
        final long[] localHashes = local.contentHashes();
        for (int i = 0; i < localIdx.length; i++) {
            final int idx = localIdx[i];
            final Long remoteHash = requesterHashes.get(idx);
            if (remoteHash != null && remoteHash == localHashes[i]) {
                continue;
            }
            final byte[] payload = this.compactor.readLatestChunkPayload(
                safeWorld, safeCat, req.regionX(), req.regionZ(), idx
            );
            if (payload == null || payload.length == 0
                || payload.length > DaemonStorageWireCodec.MAX_LCA_CHUNK_DELTA_BYTES) {
                continue;
            }
            final byte[] inner = DaemonStorageWireCodec.encodeLcaChunkDelta(
                new DaemonStorageWireCodec.LcaChunkDelta(
                    safeWorld,
                    safeCat,
                    req.regionX(),
                    req.regionZ(),
                    idx,
                    DaemonStorageWireCodec.computeContentHash64(payload),
                    DaemonStorageWireCodec.computeCrc32c(payload),
                    payload
                )
            );
            final byte[] wire = DaemonStorageWireCodec.wrapPeerFrame(inner, this.config.daemon().clusterSecret());
            sendToPeer(req.requesterShardId(), wire);
        }
    }

    private void handleInboundEcBlobOp(final DaemonStorageWireCodec.EcBlobOp op) throws IOException {
        final String secret = this.config.daemon().clusterSecret();
        final long nowMs = this.wallClockMs.getAsLong();
        switch (op.op()) {
            case DaemonStorageWireCodec.EC_OP_PUT_CHUNK -> {
                final EcChunkAssembly assembly = this.inboundEcPutAssemblies.computeIfAbsent(
                    op.requestId(), id -> new EcChunkAssembly(op)
                );
                final byte[] assembled = assembly.addAndAssemble(op.chunkIndex(), op.payload());
                if (assembled == null) {
                    return;
                }
                this.inboundEcPutAssemblies.remove(op.requestId());
                final int actualCrc = DaemonStorageWireCodec.computeCrc32c(assembled);
                final int ackStatus;
                if (actualCrc != assembly.shardCrc32c) {
                    ackStatus = DaemonStorageWireCodec.EC_STATUS_ERROR;
                } else {
                    writeLocalEcFragment(
                        op.worldId(),
                        op.storageCategory(),
                        op.regionX(),
                        op.regionZ(),
                        new StoredEcFragment(
                            assembly.dataShards, assembly.parityShards, assembly.shardIndex,
                            assembly.generation, assembly.originalLength, assembly.originalCrc32c,
                            assembly.shardCrc32c, assembled
                        )
                    );
                    ackStatus = DaemonStorageWireCodec.EC_STATUS_OK;
                }
                final byte[] ackWire = DaemonStorageWireCodec.encodeEcBlobOp(
                    new DaemonStorageWireCodec.EcBlobOp(
                        DaemonStorageWireCodec.EC_OP_PUT_ACK, op.requestId(), this.config.daemon().nodeId(),
                        op.worldId(), op.storageCategory(), op.regionX(), op.regionZ(),
                        op.shardIndex(), op.dataShards(), op.parityShards(), op.generation(),
                        op.originalLength(), op.originalCrc32c(), op.shardCrc32c(),
                        0, 1, ackStatus, nowMs, new byte[0]
                    ),
                    secret
                );
                sendToPeer(op.originShardId(), ackWire);
            }
            case DaemonStorageWireCodec.EC_OP_PUT_ACK -> {
                final CompletableFuture<Integer> fut = this.pendingEcPutAcks.remove(op.requestId());
                if (fut != null) {
                    fut.complete(op.status());
                }
            }
            case DaemonStorageWireCodec.EC_OP_GET_REQ -> {
                final StoredEcFragment frag = readLatestLocalEcFragment(
                    op.worldId(), op.storageCategory(), op.regionX(), op.regionZ()
                );
                if (frag == null) {
                    final byte[] notFoundWire = DaemonStorageWireCodec.encodeEcBlobOp(
                        new DaemonStorageWireCodec.EcBlobOp(
                            DaemonStorageWireCodec.EC_OP_GET_CHUNK, op.requestId(), this.config.daemon().nodeId(),
                            op.worldId(), op.storageCategory(), op.regionX(), op.regionZ(),
                            -1, 1, 1, 0L, 0, 0, 0, 0, 1, DaemonStorageWireCodec.EC_STATUS_NOT_FOUND, nowMs, new byte[0]
                        ),
                        secret
                    );
                    sendToPeer(op.originShardId(), notFoundWire);
                    return;
                }
                final byte[] payload = frag.payload();
                final int chunkCount = Math.max(1, (payload.length + EC_WIRE_CHUNK_BYTES - 1) / EC_WIRE_CHUNK_BYTES);
                for (int i = 0; i < chunkCount; i++) {
                    final int off = i * EC_WIRE_CHUNK_BYTES;
                    final int len = Math.min(EC_WIRE_CHUNK_BYTES, Math.max(0, payload.length - off));
                    final byte[] slice = len == 0 ? new byte[0] : Arrays.copyOfRange(payload, off, off + len);
                    final byte[] chunkWire = DaemonStorageWireCodec.encodeEcBlobOp(
                        new DaemonStorageWireCodec.EcBlobOp(
                            DaemonStorageWireCodec.EC_OP_GET_CHUNK, op.requestId(), this.config.daemon().nodeId(),
                            op.worldId(), op.storageCategory(), op.regionX(), op.regionZ(),
                            frag.shardIndex(), frag.dataShards(), frag.parityShards(), frag.generation(),
                            frag.originalLength(), frag.originalCrc32c(), frag.shardCrc32c(),
                            i, chunkCount, DaemonStorageWireCodec.EC_STATUS_OK, nowMs, slice
                        ),
                        secret
                    );
                    sendToPeer(op.originShardId(), chunkWire);
                }
            }
            case DaemonStorageWireCodec.EC_OP_GET_CHUNK -> {
                if (op.status() != DaemonStorageWireCodec.EC_STATUS_OK) {
                    final CompletableFuture<StoredEcFragment> fut = this.pendingEcGets.remove(op.requestId());
                    if (fut != null) {
                        fut.complete(null);
                    }
                    return;
                }
                final EcChunkAssembly assembly = this.inboundEcGetAssemblies.computeIfAbsent(
                    op.requestId(), id -> new EcChunkAssembly(op)
                );
                final byte[] assembled = assembly.addAndAssemble(op.chunkIndex(), op.payload());
                if (assembled == null) {
                    return;
                }
                this.inboundEcGetAssemblies.remove(op.requestId());
                final CompletableFuture<StoredEcFragment> fut = this.pendingEcGets.remove(op.requestId());
                if (fut != null) {
                    if (DaemonStorageWireCodec.computeCrc32c(assembled) != assembly.shardCrc32c) {
                        fut.complete(null);
                    } else {
                        fut.complete(new StoredEcFragment(
                            assembly.dataShards, assembly.parityShards, assembly.shardIndex,
                            assembly.generation, assembly.originalLength, assembly.originalCrc32c,
                            assembly.shardCrc32c, assembled
                        ));
                    }
                }
            }
            case DaemonStorageWireCodec.EC_OP_PROBE_REQ -> {
                final StoredEcFragment frag = readLatestLocalEcFragment(
                    op.worldId(), op.storageCategory(), op.regionX(), op.regionZ()
                );
                final DaemonStorageWireCodec.EcBlobOp resp = frag == null
                    ? new DaemonStorageWireCodec.EcBlobOp(
                        DaemonStorageWireCodec.EC_OP_PROBE_RESP, op.requestId(), this.config.daemon().nodeId(),
                        op.worldId(), op.storageCategory(), op.regionX(), op.regionZ(),
                        -1, 1, 1, 0L, 0, 0, 0, 0, 1, DaemonStorageWireCodec.EC_STATUS_NOT_FOUND, nowMs, new byte[0]
                    )
                    : new DaemonStorageWireCodec.EcBlobOp(
                        DaemonStorageWireCodec.EC_OP_PROBE_RESP, op.requestId(), this.config.daemon().nodeId(),
                        op.worldId(), op.storageCategory(), op.regionX(), op.regionZ(),
                        frag.shardIndex(), frag.dataShards(), frag.parityShards(), frag.generation(),
                        frag.originalLength(), frag.originalCrc32c(), frag.shardCrc32c(),
                        0, 1, DaemonStorageWireCodec.EC_STATUS_OK, nowMs, new byte[0]
                    );
                sendToPeer(op.originShardId(), DaemonStorageWireCodec.encodeEcBlobOp(resp, secret));
            }
            default -> {
                // EC_OP_PROBE_RESP or unknown no-op
            }
        }
    }

    private void handleInboundPlayerDataOp(final DaemonStorageWireCodec.PlayerDataBackupOp op) throws IOException {
        final String secret = this.config.daemon().clusterSecret();
        final long nowMs = this.wallClockMs.getAsLong();
        switch (op.op()) {
            case DaemonStorageWireCodec.PLAYER_DATA_OP_PUT ->
                writeLocalPlayerData(op.playerId(), op.savedAtMillis(), op.payload(), nowMs);
            case DaemonStorageWireCodec.PLAYER_DATA_OP_GET -> {
                final StoredPlayerData local = readLocalPlayerData(op.playerId());
                final DaemonStorageWireCodec.PlayerDataBackupOp resp = local != null
                    ? new DaemonStorageWireCodec.PlayerDataBackupOp(
                        DaemonStorageWireCodec.PLAYER_DATA_OP_GET_RESP, op.requestId(),
                        this.config.daemon().nodeId(), op.playerId(), local.savedAtMillis(), true, nowMs, local.payload()
                    )
                    : new DaemonStorageWireCodec.PlayerDataBackupOp(
                        DaemonStorageWireCodec.PLAYER_DATA_OP_GET_RESP, op.requestId(),
                        this.config.daemon().nodeId(), op.playerId(), 0L, false, nowMs, new byte[0]
                    );
                sendToPeer(op.originShardId(), DaemonStorageWireCodec.encodePlayerDataBackupOp(resp, secret));
            }
            case DaemonStorageWireCodec.PLAYER_DATA_OP_GET_RESP -> {
                final CompletableFuture<StoredPlayerData> fut = this.pendingPlayerGets.remove(op.requestId());
                if (fut != null) {
                    fut.complete(op.found()
                        ? new StoredPlayerData(op.playerId(), op.savedAtMillis(), op.payload())
                        : null);
                }
            }
            default -> throw new IOException("Unsupported 0x22 op: " + op.op());
        }
    }

    private void handleInboundHeartbeat(final DaemonStorageWireCodec.StorageHeartbeat hb) {
        if (hb.storageNodeId().equals(this.config.daemon().nodeId())) {
            return;
        }
        final long nowMs = this.wallClockMs.getAsLong();
        this.peerEndpoints.putIfAbsent(hb.storageNodeId(), new InetSocketAddress(hb.storageHost(), hb.storagePort()));
        this.peerStates.compute(hb.storageNodeId(), (id, prev) -> {
            if (prev != null && hb.storageEpoch() == prev.storageEpoch() && hb.frameSeq() <= prev.lastFrameSeq()) {
                return prev;
            }
            return new PeerStorageState(
                hb.storageNodeId(),
                hb.localeGroup(),
                hb.storageHost(),
                hb.storagePort(),
                hb.storageEpoch(),
                hb.frameSeq(),
                hb.storageState(),
                nowMs,
                hb.storageState() == DaemonStoragePlacement.STORAGE_STATE_ONLINE ? 0L : nowMs,
                hb.nvmeFreeMb(),
                hb.walBacklogBytes(),
                hb.replicaRegionCount(),
                hb.ecFragmentCount(),
                hb.warmRegionBloom(),
                hb.nvmeTotalMb(),
                hb.storageWeightMilli()
            );
        });
    }

    private boolean putRemoteEcFragment(
        final String targetNode,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final StoredEcFragment frag,
        final long nowMs
    ) throws IOException {
        final UUID reqId = UUID.randomUUID();
        final CompletableFuture<Integer> ackFuture = new CompletableFuture<>();
        this.pendingEcPutAcks.put(reqId, ackFuture);
        try {
            final byte[] payload = frag.payload();
            final int chunkCount = Math.max(1, (payload.length + EC_WIRE_CHUNK_BYTES - 1) / EC_WIRE_CHUNK_BYTES);
            final String secret = this.config.daemon().clusterSecret();
            for (int i = 0; i < chunkCount; i++) {
                final int off = i * EC_WIRE_CHUNK_BYTES;
                final int len = Math.min(EC_WIRE_CHUNK_BYTES, Math.max(0, payload.length - off));
                final byte[] slice = len == 0 ? new byte[0] : Arrays.copyOfRange(payload, off, off + len);
                final byte[] wire = DaemonStorageWireCodec.encodeEcBlobOp(
                    new DaemonStorageWireCodec.EcBlobOp(
                        DaemonStorageWireCodec.EC_OP_PUT_CHUNK, reqId, this.config.daemon().nodeId(),
                        worldId, storageCategory, regionX, regionZ,
                        frag.shardIndex(), frag.dataShards(), frag.parityShards(), frag.generation(),
                        frag.originalLength(), frag.originalCrc32c(), frag.shardCrc32c(),
                        i, chunkCount, DaemonStorageWireCodec.EC_STATUS_OK, nowMs, slice
                    ),
                    secret
                );
                if (!sendToPeer(targetNode, wire)) {
                    return false;
                }
            }
            final Integer status = ackFuture.get(DEFAULT_RPC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return status != null && status == DaemonStorageWireCodec.EC_STATUS_OK;
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOGGER.warn("[GoldLeaf-LAN S-004] 0x21 PUT_CHUNK interrupted to {}: {}", targetNode, ex.getMessage());
            return false;
        } catch (final Exception ex) {
            LOGGER.warn("[GoldLeaf-LAN S-004] 0x21 PUT_CHUNK failed to {}: {}", targetNode, ex.getMessage());
            return false;
        } finally {
            this.pendingEcPutAcks.remove(reqId);
        }
    }

    private @Nullable StoredEcFragment fetchRemoteEcFragment(
        final String targetNode,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final UUID reqId = UUID.randomUUID();
        final CompletableFuture<StoredEcFragment> fut = new CompletableFuture<>();
        this.pendingEcGets.put(reqId, fut);
        try {
            final byte[] wire = DaemonStorageWireCodec.encodeEcBlobOp(
                new DaemonStorageWireCodec.EcBlobOp(
                    DaemonStorageWireCodec.EC_OP_GET_REQ, reqId, this.config.daemon().nodeId(),
                    worldId, storageCategory, regionX, regionZ,
                    -1, 1, 1, 0L, 0, 0, 0, 0, 1, DaemonStorageWireCodec.EC_STATUS_OK,
                    this.wallClockMs.getAsLong(), new byte[0]
                ),
                this.config.daemon().clusterSecret()
            );
            if (!sendToPeer(targetNode, wire)) {
                return null;
            }
            return fut.get(DEFAULT_RPC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOGGER.warn("[GoldLeaf-LAN S-004] 0x21 GET_REQ interrupted from {}: {}", targetNode, ex.getMessage());
            return null;
        } catch (final Exception ex) {
            LOGGER.warn("[GoldLeaf-LAN S-004] 0x21 GET_REQ failed from {}: {}", targetNode, ex.getMessage());
            return null;
        } finally {
            this.pendingEcGets.remove(reqId);
        }
    }

    private void writeLocalEcFragment(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final StoredEcFragment frag
    ) throws IOException {
        final String safeWorld = RegionWalCompactor.sanitizeSegment(worldId, "worldId");
        final String safeCat = RegionWalCompactor.sanitizeSegment(storageCategory, "storageCategory");
        final Path dir = this.ecShardsRoot.resolve(safeWorld).resolve(safeCat);
        Files.createDirectories(dir);
        final Path target = dir.resolve(
            "r." + regionX + "." + regionZ + ".g" + frag.generation() + ".s" + frag.shardIndex() + ".ec"
        );
        final boolean existed = Files.isRegularFile(target);
        final Path tmp = dir.resolve(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            final byte[] payload = frag.payload();
            try (DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(tmp), 65_536)
            )) {
                out.writeInt(GLEC_FRAGMENT_MAGIC);
                out.writeByte(GLEC_FRAGMENT_VERSION);
                out.writeByte(frag.dataShards());
                out.writeByte(frag.parityShards());
                out.writeByte(frag.shardIndex());
                out.writeLong(frag.generation());
                out.writeInt(frag.originalLength());
                out.writeInt(frag.originalCrc32c());
                out.writeInt(frag.shardCrc32c());
                out.writeInt(payload.length);
                if (payload.length > 0) {
                    out.write(payload);
                }
            }
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException ex) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            RegionWalCompactor.fsyncParentDirectory(dir);
            if (!existed) {
                this.localEcFragmentCount.incrementAndGet();
            }
        } catch (final IOException | RuntimeException ex) {
            try {
                Files.deleteIfExists(tmp);
            } catch (final IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    private @Nullable StoredEcFragment readGlecFragmentFile(final Path path) {
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path), 65_536))) {
            final int magic = in.readInt();
            final byte version = in.readByte();
            if (magic != GLEC_FRAGMENT_MAGIC || version != GLEC_FRAGMENT_VERSION) {
                LOGGER.warn("[GoldLeaf-LAN S-004] Corrupt GLEC fragment header in {}", path);
                return null;
            }
            final int k = in.readUnsignedByte();
            final int m = in.readUnsignedByte();
            final int shardIdx = in.readUnsignedByte();
            final long generation = in.readLong();
            final int originalLength = in.readInt();
            final int originalCrc = in.readInt();
            final int shardCrc = in.readInt();
            final int payloadLen = in.readInt();
            DaemonReedSolomonCodec.validateParams(k, m);
            if (shardIdx >= k + m || originalLength < 0 || payloadLen < 0) {
                return null;
            }
            final int expectedShardSize = originalLength == 0 ? 0 : (originalLength + k - 1) / k;
            if (payloadLen != expectedShardSize) {
                return null;
            }
            final byte[] payload = in.readNBytes(payloadLen);
            if (payload.length != payloadLen) {
                return null;
            }
            if (DaemonStorageWireCodec.computeCrc32c(payload) != shardCrc) {
                LOGGER.warn("[GoldLeaf-LAN S-004] Corrupt GLEC fragment CRC-32C in {}", path);
                return null;
            }
            return new StoredEcFragment(k, m, shardIdx, generation, originalLength, originalCrc, shardCrc, payload);
        } catch (final IOException | IllegalArgumentException ex) {
            LOGGER.warn("[GoldLeaf-LAN S-004] Failed reading GLEC fragment {}: {}", path, ex.getMessage());
            return null;
        }
    }

    private void writeLocalPlayerData(
        final UUID playerId,
        final long savedAtMillis,
        final byte[] payload,
        final long nowMs
    ) throws IOException {
        final StoredPlayerData existing = readLocalPlayerData(playerId);
        if (existing != null && existing.savedAtMillis() > savedAtMillis) {
            return;
        }
        final Path dataPath = this.playerDataRoot.resolve(playerId + ".dat");
        final Path metaPath = this.playerDataRoot.resolve(playerId + ".meta");
        atomicWriteBytes(dataPath, payload);
        final ByteArrayOutputStream metaBuf = new ByteArrayOutputStream(8);
        try (DataOutputStream out = new DataOutputStream(metaBuf)) {
            out.writeLong(savedAtMillis);
        }
        atomicWriteBytes(metaPath, metaBuf.toByteArray());
        // Mirror playerdata into GWAL so DaemonPitrArchiver captures Layer 3 history automatically.
        if (payload.length > 0) {
            final ByteArrayOutputStream walRecord = new ByteArrayOutputStream(24 + payload.length);
            try (DataOutputStream out = new DataOutputStream(walRecord)) {
                out.writeLong(playerId.getMostSignificantBits());
                out.writeLong(playerId.getLeastSignificantBits());
                out.writeLong(savedAtMillis);
                out.write(payload);
            }
            final byte[] walBytes = walRecord.toByteArray();
            this.wal.append(
                "playerdata",
                SingleSegmentChunkWal.CAT_PLAYERDATA,
                0,
                0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                DaemonStorageWireCodec.computeContentHash64(walBytes),
                walBytes,
                nowMs
            );
        }
    }

    private static void atomicWriteBytes(final Path destination, final byte[] bytes) throws IOException {
        final Path parent = destination.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final Path tmp = (parent != null ? parent : Path.of("."))
            .resolve(destination.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                final ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            try {
                Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException ex) {
                Files.move(tmp, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            RegionWalCompactor.fsyncParentDirectory(parent);
        } catch (final IOException | RuntimeException ex) {
            try {
                Files.deleteIfExists(tmp);
            } catch (final IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    private boolean sendToPeer(final String targetNodeId, final byte[] frameBytes) throws IOException {
        if (this.customSender != null) {
            final boolean ok = this.customSender.send(targetNodeId, frameBytes);
            if (ok) {
                this.framesSent.incrementAndGet();
            }
            return ok;
        }
        final InetSocketAddress addr = this.peerEndpoints.get(targetNodeId);
        final DatagramChannel ch = this.udpChannel;
        if (addr == null || ch == null || !ch.isOpen()) {
            return false;
        }
        ch.send(ByteBuffer.wrap(frameBytes), addr);
        this.framesSent.incrementAndGet();
        return true;
    }

    private void runUdpReceiveLoop(final DatagramChannel ch) {
        final ByteBuffer buf = ByteBuffer.allocate(DaemonHistoryWireCodec.MAX_UDP_DATAGRAM_BYTES);
        while (!this.closed.get() && ch.isOpen()) {
            try {
                buf.clear();
                final SocketAddress from = ch.receive(buf);
                if (from == null) {
                    continue;
                }
                buf.flip();
                final byte[] datagram = new byte[buf.remaining()];
                buf.get(datagram);
                handleInboundFrame(datagram);
            } catch (final ClosedChannelException ex) {
                break;
            } catch (final IOException ex) {
                if (!this.closed.get()) {
                    LOGGER.warn("[GoldLeaf-LAN S-004] UDP receive error: {}", ex.getMessage());
                }
            }
        }
    }

    private boolean tryConsumeWriteTokens(final long bytes) {
        synchronized (this.pacingLock) {
            final long nowNanos = this.nanoClock.getAsLong();
            final long elapsedNanos = Math.max(0L, nowNanos - this.lastTokenRefillNanos);
            this.lastTokenRefillNanos = nowNanos;
            final double refill = (elapsedNanos / 1_000_000_000.0D) * this.maxBytesPerSec;
            this.availableWriteTokens = Math.min(this.bucketBurstBytes, this.availableWriteTokens + refill);
            final double cost = Math.max(1.0D, (double) bytes);
            if (cost <= this.availableWriteTokens) {
                this.availableWriteTokens -= cost;
                return true;
            }
            return false;
        }
    }

    private void verifyClockSkew(final long frameTimestampMs) throws IOException {
        final long skew = Math.abs(this.wallClockMs.getAsLong() - frameTimestampMs);
        if (skew > this.config.daemon().clockSkewMaxMs()) {
            throw new IOException(
                "Clock skew exceeded (" + skew + " ms > " + this.config.daemon().clockSkewMaxMs() + " ms, S-004)"
            );
        }
    }

    private boolean isPeerOffline(final String nodeId) {
        if (nodeId.equals(this.config.daemon().nodeId())) {
            return false;
        }
        final PeerStorageState state = this.peerStates.get(nodeId);
        return state == null || state.storageState() == DaemonStoragePlacement.STORAGE_STATE_OFFLINE;
    }

    private static @Nullable String pickReplacementOwner(
        final List<String> onlineTargets,
        final Map<Integer, String> currentOwners,
        final int shardIdx
    ) {
        final String preferred = shardIdx < onlineTargets.size() ? onlineTargets.get(shardIdx) : null;
        if (preferred != null && !currentOwners.containsValue(preferred)) {
            return preferred;
        }
        for (final String candidate : onlineTargets) {
            if (!currentOwners.containsValue(candidate)) {
                return candidate;
            }
        }
        return preferred;
    }

    private List<InetSocketAddress> parseConfiguredPeers() {
        final long nowMs = this.wallClockMs.getAsLong();
        for (final Map.Entry<String, String> entry : this.config.peers().staticPeers().entrySet()) {
            final InetSocketAddress parsed = parseHostPort(entry.getValue());
            if (parsed != null && !entry.getKey().equals(this.config.daemon().nodeId())) {
                registerPeer(
                    entry.getKey(),
                    this.config.daemon().localeGroup(),
                    parsed.getHostString(),
                    parsed.getPort(),
                    nowMs
                );
            }
        }
        final List<InetSocketAddress> seeds = new ArrayList<>();
        for (final String seed : this.config.peers().quicksilverSeeds()) {
            final InetSocketAddress parsed = parseHostPort(seed);
            if (parsed != null) {
                seeds.add(parsed);
            }
        }
        return List.copyOf(seeds);
    }

    private static @Nullable InetSocketAddress parseHostPort(final String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        final int colon = raw.lastIndexOf(':');
        if (colon <= 0 || colon >= raw.length() - 1) {
            return null;
        }
        try {
            final String host = raw.substring(0, colon).trim();
            final int port = Integer.parseInt(raw.substring(colon + 1).trim());
            if (port < 1024 || port > 65535) {
                return null;
            }
            return new InetSocketAddress(host, port);
        } catch (final NumberFormatException ex) {
            return null;
        }
    }

    private void seedExistingEcFragments() throws IOException {
        if (!Files.isDirectory(this.ecShardsRoot)) {
            return;
        }
        try (var stream = Files.walk(this.ecShardsRoot, 3)) {
            final long count = stream
                .filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().endsWith(".ec"))
                .count();
            this.localEcFragmentCount.set(count);
        }
    }

    private void ensureOpen() throws IOException {
        if (this.closed.get()) {
            throw new IOException("LanStorageReplicationService is closed");
        }
    }
}
