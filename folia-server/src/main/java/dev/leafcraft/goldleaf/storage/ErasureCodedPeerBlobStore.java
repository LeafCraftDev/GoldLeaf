package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.sharding.GoldLeafShardEngine;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.ShardPlacementPolicy;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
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
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * NAS-less RAID-5 / RAID-6 Reed-Solomon erasure-coded implementation of {@link ColdRegionBlobStore}
 * ({@code goldleaf-ADR-036} §3.7, §3.10, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Distributes cold, evicted {@code .lca} region blobs across {@code k + m} distinct healthy
 * cluster peers chosen deterministically via {@link ShardPlacementPolicy#rankCandidatesForRegion}
 * (E-HRW). Each fragment is self-describing ({@code GLEC} v1 header + per-fragment and full-blob
 * CRC-32C) and persisted atomically to each host's local NVMe shard directory.</p>
 *
 * <p><b>Hard boundary ({@code goldleaf-ADR-036} §3.7):</b> Never used on hot playable regions or
 * live primary failover paths; all encode, decode, disk I/O, and {@code 0x21} RPC operations run
 * strictly off-tick ({@code S-005}).</p>
 */
public final class ErasureCodedPeerBlobStore implements ColdRegionBlobStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(ErasureCodedPeerBlobStore.class);

    public static final int FRAGMENT_MAGIC = 0x474C4543; // "GLEC"
    public static final byte FRAGMENT_VERSION = 1;
    private static final int PUT_MAX_ATTEMPTS = 2;
    private static final long ASSEMBLY_STALE_TTL_MS = 60_000L;

    @FunctionalInterface
    public interface PeerOpSender {
        boolean send(String targetShardId, GoldLeafShardPeerTransport.EcBlobOp op) throws IOException;
    }

    public record StoredFragment(
        int dataShards,
        int parityShards,
        int shardIndex,
        long generation,
        int originalLength,
        int originalCrc32c,
        int shardCrc32c,
        byte[] payload
    ) {
        public StoredFragment {
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof StoredFragment that)) {
                return false;
            }
            return this.dataShards == that.dataShards
                && this.parityShards == that.parityShards
                && this.shardIndex == that.shardIndex
                && this.generation == that.generation
                && this.originalLength == that.originalLength
                && this.originalCrc32c == that.originalCrc32c
                && this.shardCrc32c == that.shardCrc32c
                && Arrays.equals(this.payload, that.payload);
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
            return "StoredFragment[dataShards=" + this.dataShards
                + ", parityShards=" + this.parityShards
                + ", shardIndex=" + this.shardIndex
                + ", generation=" + this.generation
                + ", originalLength=" + this.originalLength
                + ", originalCrc32c=" + this.originalCrc32c
                + ", shardCrc32c=" + this.shardCrc32c
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    private record ProbeResult(
        boolean found,
        boolean error,
        int dataShards,
        int parityShards,
        int shardIndex,
        long generation,
        int originalLength,
        int originalCrc32c,
        int shardCrc32c
    ) {
        static ProbeResult notFound() {
            return new ProbeResult(false, false, 0, 0, -1, 0L, 0, 0, 0);
        }

        static ProbeResult errorResult() {
            return new ProbeResult(false, true, 0, 0, -1, 0L, 0, 0, 0);
        }
    }

    private record FetchResult(boolean found, boolean error, @Nullable StoredFragment fragment) {
        static FetchResult notFound() {
            return new FetchResult(false, false, null);
        }

        static FetchResult errorResult() {
            return new FetchResult(false, true, null);
        }

        static FetchResult of(final StoredFragment fragment) {
            return new FetchResult(true, false, fragment);
        }
    }

    private static final class ChunkAssembly {
        final int dataShards;
        final int parityShards;
        final int shardIndex;
        final long generation;
        final int originalLength;
        final int originalCrc32c;
        final int shardCrc32c;
        final int chunkCount;
        final long createdAtMs;
        final byte[][] chunks;
        int receivedCount;

        ChunkAssembly(final GoldLeafShardPeerTransport.EcBlobOp first, final long nowMs) {
            this.dataShards = first.dataShards();
            this.parityShards = first.parityShards();
            this.shardIndex = first.shardIndex();
            this.generation = first.generation();
            this.originalLength = first.originalLength();
            this.originalCrc32c = first.originalCrc32c();
            this.shardCrc32c = first.shardCrc32c();
            this.chunkCount = first.chunkCount();
            this.createdAtMs = nowMs;
            this.chunks = new byte[first.chunkCount()][];
        }

        synchronized @Nullable byte[] addChunk(final int index, final byte[] data) {
            if (index < 0 || index >= this.chunkCount) {
                return null;
            }
            if (this.chunks[index] == null) {
                this.chunks[index] = data;
                this.receivedCount++;
            }
            if (this.receivedCount < this.chunkCount) {
                return null;
            }
            int totalLen = 0;
            for (final byte[] chunk : this.chunks) {
                totalLen += chunk.length;
            }
            final byte[] assembled = new byte[totalLen];
            int pos = 0;
            for (final byte[] chunk : this.chunks) {
                System.arraycopy(chunk, 0, assembled, pos, chunk.length);
                pos += chunk.length;
            }
            return assembled;
        }
    }

    private final String localNodeId;
    private final Path shardStorageDir;
    private final int dataShards;
    private final int parityShards;
    private final long rpcTimeoutMs;
    private final Supplier<List<ShardPlacementPolicy.ShardCandidate>> candidateSupplier;
    private final PeerOpSender opSender;
    private final LongSupplier clockMs;
    private final @Nullable GoldLeafShardEngine attachedEngine;

    private final AtomicLong generationClock = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentHashMap<UUID, CompletableFuture<Integer>> pendingPutAcks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<FetchResult>> pendingGets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<ProbeResult>> pendingProbes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ChunkAssembly> inboundPutAssemblies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ChunkAssembly> inboundGetAssemblies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BlobKey, Boolean> knownLocalBlobs = new ConcurrentHashMap<>();

    private record BlobKey(String worldId, String storageCategory, int regionX, int regionZ) {
    }

    public ErasureCodedPeerBlobStore(
        final GoldLeafShardEngine engine,
        final Path shardStorageDir,
        final int dataShards,
        final int parityShards,
        final long rpcTimeoutMs
    ) throws IOException {
        this(
            Objects.requireNonNull(engine, "engine").localNodeId(),
            shardStorageDir,
            dataShards,
            parityShards,
            rpcTimeoutMs,
            engine::collectHealthyPlacementCandidates,
            engine::sendEcBlobOp,
            engine::currentTimeMillis,
            engine
        );
        engine.setEcBlobOpListener(this::handleInboundOp);
    }

    public ErasureCodedPeerBlobStore(
        final String localNodeId,
        final Path shardStorageDir,
        final int dataShards,
        final int parityShards,
        final long rpcTimeoutMs,
        final Supplier<List<ShardPlacementPolicy.ShardCandidate>> candidateSupplier,
        final PeerOpSender opSender,
        final LongSupplier clockMs
    ) throws IOException {
        this(
            localNodeId,
            shardStorageDir,
            dataShards,
            parityShards,
            rpcTimeoutMs,
            candidateSupplier,
            opSender,
            clockMs,
            null
        );
    }

    private ErasureCodedPeerBlobStore(
        final String localNodeId,
        final Path shardStorageDir,
        final int dataShards,
        final int parityShards,
        final long rpcTimeoutMs,
        final Supplier<List<ShardPlacementPolicy.ShardCandidate>> candidateSupplier,
        final PeerOpSender opSender,
        final LongSupplier clockMs,
        final @Nullable GoldLeafShardEngine attachedEngine
    ) throws IOException {
        this.localNodeId = Objects.requireNonNull(localNodeId, "localNodeId");
        if (this.localNodeId.isBlank()) {
            throw new IllegalArgumentException("localNodeId must not be blank");
        }
        ReedSolomonCodec.validateParams(dataShards, parityShards);
        if (rpcTimeoutMs <= 0L) {
            throw new IllegalArgumentException("rpcTimeoutMs must be > 0, got " + rpcTimeoutMs);
        }
        this.shardStorageDir = Objects.requireNonNull(shardStorageDir, "shardStorageDir").toAbsolutePath().normalize();
        Files.createDirectories(this.shardStorageDir);
        this.dataShards = dataShards;
        this.parityShards = parityShards;
        this.rpcTimeoutMs = rpcTimeoutMs;
        this.candidateSupplier = Objects.requireNonNull(candidateSupplier, "candidateSupplier");
        this.opSender = Objects.requireNonNull(opSender, "opSender");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.attachedEngine = attachedEngine;
    }

    public int dataShards() {
        return this.dataShards;
    }

    public int parityShards() {
        return this.parityShards;
    }

    public int totalShards() {
        return this.dataShards + this.parityShards;
    }

    public Path shardStorageDir() {
        return this.shardStorageDir;
    }

    @Override
    public void uploadRegionAtomic(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path localSource
    ) throws IOException {
        ensureOpen();
        Objects.requireNonNull(localSource, "localSource");
        if (!Files.isRegularFile(localSource)) {
            return;
        }
        final String safeWorld = normalizeWorld(worldId);
        final String safeCategory = normalizeCategory(storageCategory);
        final int total = totalShards();
        final List<String> targets = selectTargets(safeWorld, regionX, regionZ, total);
        if (targets.size() < total) {
            throw new IOException(
                "Insufficient healthy shards for RAID-5/6 cold upload of " + safeWorld + ":" + safeCategory
                    + " (" + regionX + "," + regionZ + "): need " + total + ", available " + targets.size()
            );
        }

        final byte[] blobBytes = Files.readAllBytes(localSource);
        final int originalCrc = GoldLeafShardPeerTransport.computeCrc32c(blobBytes);
        final long generation = nextGeneration();
        final byte[][] encodedShards = ReedSolomonCodec.encode(blobBytes, this.dataShards, this.parityShards);

        int committed = 0;
        final List<String> failures = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            final String targetPeer = targets.get(i);
            final byte[] shardPayload = encodedShards[i];
            final int shardCrc = GoldLeafShardPeerTransport.computeCrc32c(shardPayload);
            final StoredFragment fragment = new StoredFragment(
                this.dataShards,
                this.parityShards,
                i,
                generation,
                blobBytes.length,
                originalCrc,
                shardCrc,
                shardPayload
            );
            if (this.localNodeId.equals(targetPeer)) {
                writeLocalFragmentAtomic(safeWorld, safeCategory, regionX, regionZ, fragment);
                committed++;
            } else {
                if (putFragmentToPeer(targetPeer, safeWorld, safeCategory, regionX, regionZ, fragment)) {
                    committed++;
                } else {
                    failures.add(targetPeer + "[shard=" + i + "]");
                }
            }
        }
        if (committed < total) {
            throw new IOException(
                "Failed to commit full RAID-5/6 stripe (" + committed + "/" + total + ") for "
                    + safeWorld + ":" + safeCategory + " (" + regionX + "," + regionZ
                    + "); failed targets=" + failures
            );
        }
    }

    @Override
    public boolean fetchRegionIfPresent(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path localDestination
    ) throws IOException {
        ensureOpen();
        Objects.requireNonNull(localDestination, "localDestination");
        final String safeWorld = normalizeWorld(worldId);
        final String safeCategory = normalizeCategory(storageCategory);
        final List<String> targets = selectTargets(safeWorld, regionX, regionZ, Math.max(totalShards() * 2, 32));
        if (targets.isEmpty()) {
            return false;
        }

        final Map<String, CompletableFuture<FetchResult>> futures = new HashMap<>(targets.size() * 2);
        final List<StoredFragment> collected = new ArrayList<>(targets.size());
        int errorResponses = 0;

        for (final String target : targets) {
            if (this.localNodeId.equals(target)) {
                final StoredFragment local = readLocalFragment(safeWorld, safeCategory, regionX, regionZ);
                if (local != null) {
                    collected.add(local);
                }
            } else {
                futures.put(target, requestFragmentFromPeer(target, safeWorld, safeCategory, regionX, regionZ));
            }
        }

        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(this.rpcTimeoutMs);
        for (final var entry : futures.entrySet()) {
            final long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
                final FetchResult result = entry.getValue().get(remainingMs, TimeUnit.MILLISECONDS);
                if (result.found() && result.fragment() != null) {
                    collected.add(result.fragment());
                } else if (result.error()) {
                    errorResponses++;
                }
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                errorResponses++;
                break;
            } catch (final Exception ex) {
                errorResponses++;
            }
        }

        if (collected.isEmpty()) {
            return false;
        }

        final Map<Long, List<StoredFragment>> byGeneration = new HashMap<>();
        for (final StoredFragment frag : collected) {
            byGeneration.computeIfAbsent(frag.generation(), ignored -> new ArrayList<>()).add(frag);
        }
        final List<Long> generationsDesc = new ArrayList<>(byGeneration.keySet());
        generationsDesc.sort(Comparator.reverseOrder());

        for (final long gen : generationsDesc) {
            final List<StoredFragment> group = byGeneration.get(gen);
            final StoredFragment meta = group.get(0);
            final int k = meta.dataShards();
            final int m = meta.parityShards();
            final int total = k + m;
            final byte[][] shardSlots = new byte[total][];
            final boolean[] present = new boolean[total];
            int validCount = 0;
            for (final StoredFragment frag : group) {
                if (frag.dataShards() != k
                    || frag.parityShards() != m
                    || frag.originalLength() != meta.originalLength()
                    || frag.originalCrc32c() != meta.originalCrc32c()) {
                    continue;
                }
                final int idx = frag.shardIndex();
                if (idx >= 0 && idx < total && !present[idx]) {
                    shardSlots[idx] = frag.payload();
                    present[idx] = true;
                    validCount++;
                }
            }
            if (validCount < k) {
                continue;
            }
            final byte[] reconstructed = ReedSolomonCodec.reconstruct(
                shardSlots,
                present,
                k,
                m,
                meta.originalLength()
            );
            final int actualCrc = GoldLeafShardPeerTransport.computeCrc32c(reconstructed);
            if (actualCrc != meta.originalCrc32c()) {
                throw new IOException(
                    "Full-blob CRC-32C mismatch after RAID-5/6 reconstruction for "
                        + safeWorld + ":" + safeCategory + " (" + regionX + "," + regionZ
                        + "): expected=0x" + Integer.toHexString(meta.originalCrc32c())
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            writeFileAtomic(localDestination, reconstructed);
            return true;
        }

        throw new IOException(
            "Insufficient erasure-coded fragments to reconstruct " + safeWorld + ":" + safeCategory
                + " (" + regionX + "," + regionZ + "): collected=" + collected.size()
                + ", errors=" + errorResponses + ", required=" + this.dataShards
        );
    }

    @Override
    public boolean hasRegion(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) throws IOException {
        ensureOpen();
        final String safeWorld = normalizeWorld(worldId);
        final String safeCategory = normalizeCategory(storageCategory);
        final List<String> targets = selectTargets(safeWorld, regionX, regionZ, totalShards());
        if (targets.isEmpty()) {
            return false;
        }

        final Map<String, CompletableFuture<ProbeResult>> futures = new HashMap<>(targets.size() * 2);
        final List<ProbeResult> foundProbes = new ArrayList<>(targets.size());

        for (final String target : targets) {
            if (this.localNodeId.equals(target)) {
                final StoredFragment local = readLocalFragment(safeWorld, safeCategory, regionX, regionZ);
                if (local != null) {
                    foundProbes.add(new ProbeResult(
                        true,
                        false,
                        local.dataShards(),
                        local.parityShards(),
                        local.shardIndex(),
                        local.generation(),
                        local.originalLength(),
                        local.originalCrc32c(),
                        local.shardCrc32c()
                    ));
                }
            } else {
                futures.put(target, probePeer(target, safeWorld, safeCategory, regionX, regionZ));
            }
        }

        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(this.rpcTimeoutMs);
        for (final var entry : futures.entrySet()) {
            final long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
                final ProbeResult result = entry.getValue().get(remainingMs, TimeUnit.MILLISECONDS);
                if (result.found()) {
                    foundProbes.add(result);
                }
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (final Exception ignored) {
                // Fail-closed: unreachable peers simply do not contribute to quorum.
            }
        }

        final Map<Long, Map<Integer, ProbeResult>> byGen = new HashMap<>();
        for (final ProbeResult probe : foundProbes) {
            byGen.computeIfAbsent(probe.generation(), ignored -> new HashMap<>())
                .putIfAbsent(probe.shardIndex(), probe);
        }
        for (final Map<Integer, ProbeResult> group : byGen.values()) {
            if (group.isEmpty()) {
                continue;
            }
            final ProbeResult first = group.values().iterator().next();
            if (first.dataShards() > 0 && group.size() >= first.dataShards()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether a single cold region blob's current E-HRW stripe is degraded (fewer than
     * {@code k + m} valid fragments on the current target peers, but at least {@code k} recoverable
     * fragments across healthy cluster peers) and, if {@code k + m} healthy peers are available,
     * reconstructs and re-uploads a fresh healed stripe off-tick ({@code goldleaf-ADR-036} §3.7).
     *
     * @return {@code true} if the blob was degraded and successfully healed to a full {@code k + m} stripe
     */
    public boolean healBlobIfDegraded(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) throws IOException {
        ensureOpen();
        final String safeWorld = normalizeWorld(worldId);
        final String safeCategory = normalizeCategory(storageCategory);
        final int total = totalShards();
        final List<String> targets = selectTargets(safeWorld, regionX, regionZ, total);
        if (targets.size() < total) {
            return false;
        }

        final Map<String, CompletableFuture<ProbeResult>> futures = new HashMap<>(targets.size() * 2);
        final List<ProbeResult> foundProbes = new ArrayList<>(targets.size());
        for (final String target : targets) {
            if (this.localNodeId.equals(target)) {
                final StoredFragment local = readLocalFragment(safeWorld, safeCategory, regionX, regionZ);
                if (local != null) {
                    foundProbes.add(new ProbeResult(
                        true,
                        false,
                        local.dataShards(),
                        local.parityShards(),
                        local.shardIndex(),
                        local.generation(),
                        local.originalLength(),
                        local.originalCrc32c(),
                        local.shardCrc32c()
                    ));
                }
            } else {
                futures.put(target, probePeer(target, safeWorld, safeCategory, regionX, regionZ));
            }
        }
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(this.rpcTimeoutMs);
        for (final var entry : futures.entrySet()) {
            final long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
                final ProbeResult result = entry.getValue().get(remainingMs, TimeUnit.MILLISECONDS);
                if (result.found()) {
                    foundProbes.add(result);
                }
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (final Exception ignored) {
                // Unreachable or missing fragment -> counts toward degraded stripe.
            }
        }

        long maxGen = -1L;
        final Map<Long, Map<Integer, ProbeResult>> byGen = new HashMap<>();
        for (final ProbeResult probe : foundProbes) {
            if (probe.generation() > maxGen) {
                maxGen = probe.generation();
            }
            byGen.computeIfAbsent(probe.generation(), ignored -> new HashMap<>())
                .putIfAbsent(probe.shardIndex(), probe);
        }
        final int healthyAtLatest = maxGen >= 0L ? byGen.getOrDefault(maxGen, Map.of()).size() : 0;
        if (healthyAtLatest >= total) {
            return false;
        }

        final Path tempRebuilt = Files.createTempFile(this.shardStorageDir, "ec-heal-", ".lca");
        try {
            if (!fetchRegionIfPresent(safeWorld, safeCategory, regionX, regionZ, tempRebuilt)) {
                return false;
            }
            uploadRegionAtomic(safeWorld, safeCategory, regionX, regionZ, tempRebuilt);
            LOGGER.info(
                "[GoldLeaf-EC-Store] Healed degraded RAID-{}/{} stripe for {}:{} ({},{}) (was {}/{} fragments)",
                this.dataShards,
                this.parityShards,
                safeWorld,
                safeCategory,
                regionX,
                regionZ,
                healthyAtLatest,
                total
            );
            return true;
        } finally {
            Files.deleteIfExists(tempRebuilt);
        }
    }

    /**
     * Scans all locally tracked EC blobs off-tick and heals any degraded stripes onto current
     * healthy E-HRW peers ({@code goldleaf-ADR-036} §3.7, {@code S-004}, {@code S-005}).
     *
     * @return number of degraded blobs healed in this sweep
     */
    public int healDegradedBlobs() {
        if (this.closed.get()) {
            return 0;
        }
        int healed = 0;
        for (final BlobKey key : this.knownLocalBlobs.keySet()) {
            try {
                if (healBlobIfDegraded(key.worldId(), key.storageCategory(), key.regionX(), key.regionZ())) {
                    healed++;
                }
            } catch (final IOException ex) {
                LOGGER.warn(
                    "[GoldLeaf-EC-Store S-004] Could not heal {}:{} ({},{}): {}",
                    key.worldId(),
                    key.storageCategory(),
                    key.regionX(),
                    key.regionZ(),
                    ex.getMessage()
                );
            }
        }
        return healed;
    }

    /**
     * Handles an inbound authenticated {@code 0x21} ({@link GoldLeafShardPeerTransport#FRAME_EC_BLOB_OP})
     * message off-tick ({@code S-004}, {@code S-005}).
     */
    public void handleInboundOp(final GoldLeafShardPeerTransport.EcBlobOp op) {
        if (this.closed.get() || op == null) {
            return;
        }
        evictStaleAssemblies();
        try {
            switch (op.op()) {
                case GoldLeafShardPeerTransport.EC_OP_PUT_CHUNK -> handleInboundPutChunk(op);
                case GoldLeafShardPeerTransport.EC_OP_PUT_ACK -> handleInboundPutAck(op);
                case GoldLeafShardPeerTransport.EC_OP_GET_REQ -> handleInboundGetReq(op);
                case GoldLeafShardPeerTransport.EC_OP_GET_CHUNK -> handleInboundGetChunk(op);
                case GoldLeafShardPeerTransport.EC_OP_PROBE_REQ -> handleInboundProbeReq(op);
                case GoldLeafShardPeerTransport.EC_OP_PROBE_RESP -> handleInboundProbeResp(op);
                default -> LOGGER.warn(
                    "[GoldLeaf-EC-Store S-004] Ignoring unknown 0x21 op {} from '{}'",
                    op.op(),
                    op.originShardId()
                );
            }
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-EC-Store S-004] Error handling 0x21 op {} from '{}': {}",
                op.op(),
                op.originShardId(),
                ex.getMessage()
            );
        }
    }

    private void handleInboundPutChunk(final GoldLeafShardPeerTransport.EcBlobOp op) throws IOException {
        if (op.chunkCount() <= 0 || op.shardIndex() < 0) {
            sendPutAck(op, GoldLeafShardPeerTransport.EC_STATUS_ERROR);
            return;
        }
        final ChunkAssembly assembly = this.inboundPutAssemblies.computeIfAbsent(
            op.requestId(),
            ignored -> new ChunkAssembly(op, this.clockMs.getAsLong())
        );
        final byte[] complete = assembly.addChunk(op.chunkIndex(), op.payload());
        if (complete == null) {
            return;
        }
        this.inboundPutAssemblies.remove(op.requestId(), assembly);
        final int actualCrc = GoldLeafShardPeerTransport.computeCrc32c(complete);
        if (actualCrc != assembly.shardCrc32c) {
            LOGGER.warn(
                "[GoldLeaf-EC-Store S-004] Rejected corrupt 0x21 PUT_CHUNK for {}:{}:({},{}) shard={}: CRC mismatch",
                op.worldId(),
                op.storageCategory(),
                op.regionX(),
                op.regionZ(),
                assembly.shardIndex
            );
            sendPutAck(op, GoldLeafShardPeerTransport.EC_STATUS_ERROR);
            return;
        }
        try {
            ReedSolomonCodec.validateParams(assembly.dataShards, assembly.parityShards);
            if (assembly.shardIndex >= assembly.dataShards + assembly.parityShards) {
                throw new IllegalArgumentException("shardIndex out of range");
            }
            writeLocalFragmentAtomic(
                op.worldId(),
                op.storageCategory(),
                op.regionX(),
                op.regionZ(),
                new StoredFragment(
                    assembly.dataShards,
                    assembly.parityShards,
                    assembly.shardIndex,
                    assembly.generation,
                    assembly.originalLength,
                    assembly.originalCrc32c,
                    assembly.shardCrc32c,
                    complete
                )
            );
            sendPutAck(op, GoldLeafShardPeerTransport.EC_STATUS_OK);
        } catch (final RuntimeException | IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-EC-Store S-004] Failed to persist 0x21 fragment for {}:{}:({},{}): {}",
                op.worldId(),
                op.storageCategory(),
                op.regionX(),
                op.regionZ(),
                ex.getMessage()
            );
            sendPutAck(op, GoldLeafShardPeerTransport.EC_STATUS_ERROR);
        }
    }

    private void sendPutAck(final GoldLeafShardPeerTransport.EcBlobOp req, final int status) throws IOException {
        this.opSender.send(
            req.originShardId(),
            new GoldLeafShardPeerTransport.EcBlobOp(
                GoldLeafShardPeerTransport.EC_OP_PUT_ACK,
                req.requestId(),
                this.localNodeId,
                req.worldId(),
                req.storageCategory(),
                req.regionX(),
                req.regionZ(),
                req.shardIndex(),
                req.dataShards(),
                req.parityShards(),
                req.generation(),
                req.originalLength(),
                req.originalCrc32c(),
                req.shardCrc32c(),
                0,
                0,
                status,
                this.clockMs.getAsLong(),
                new byte[0]
            )
        );
    }

    private void handleInboundPutAck(final GoldLeafShardPeerTransport.EcBlobOp op) {
        final CompletableFuture<Integer> future = this.pendingPutAcks.remove(op.requestId());
        if (future != null) {
            future.complete(op.status());
        }
    }

    private void handleInboundGetReq(final GoldLeafShardPeerTransport.EcBlobOp req) throws IOException {
        final StoredFragment local = readLocalFragment(
            req.worldId(),
            req.storageCategory(),
            req.regionX(),
            req.regionZ()
        );
        if (local == null) {
            this.opSender.send(
                req.originShardId(),
                new GoldLeafShardPeerTransport.EcBlobOp(
                    GoldLeafShardPeerTransport.EC_OP_GET_CHUNK,
                    req.requestId(),
                    this.localNodeId,
                    req.worldId(),
                    req.storageCategory(),
                    req.regionX(),
                    req.regionZ(),
                    -1,
                    0,
                    0,
                    0L,
                    0,
                    0,
                    0,
                    0,
                    0,
                    GoldLeafShardPeerTransport.EC_STATUS_NOT_FOUND,
                    this.clockMs.getAsLong(),
                    new byte[0]
                )
            );
            return;
        }
        sendChunkedOp(
            req.originShardId(),
            GoldLeafShardPeerTransport.EC_OP_GET_CHUNK,
            req.requestId(),
            req.worldId(),
            req.storageCategory(),
            req.regionX(),
            req.regionZ(),
            local
        );
    }

    private void handleInboundGetChunk(final GoldLeafShardPeerTransport.EcBlobOp op) {
        final CompletableFuture<FetchResult> future = this.pendingGets.get(op.requestId());
        if (future == null) {
            return;
        }
        if (op.status() == GoldLeafShardPeerTransport.EC_STATUS_NOT_FOUND) {
            this.pendingGets.remove(op.requestId(), future);
            this.inboundGetAssemblies.remove(op.requestId());
            future.complete(FetchResult.notFound());
            return;
        }
        if (op.status() != GoldLeafShardPeerTransport.EC_STATUS_OK || op.chunkCount() <= 0) {
            this.pendingGets.remove(op.requestId(), future);
            this.inboundGetAssemblies.remove(op.requestId());
            future.complete(FetchResult.errorResult());
            return;
        }
        final ChunkAssembly assembly = this.inboundGetAssemblies.computeIfAbsent(
            op.requestId(),
            ignored -> new ChunkAssembly(op, this.clockMs.getAsLong())
        );
        final byte[] complete = assembly.addChunk(op.chunkIndex(), op.payload());
        if (complete == null) {
            return;
        }
        this.inboundGetAssemblies.remove(op.requestId(), assembly);
        this.pendingGets.remove(op.requestId(), future);
        final int actualCrc = GoldLeafShardPeerTransport.computeCrc32c(complete);
        if (actualCrc != assembly.shardCrc32c) {
            LOGGER.warn(
                "[GoldLeaf-EC-Store S-004] Rejected corrupt 0x21 GET_CHUNK from '{}' for {}:{}:({},{}): CRC mismatch",
                op.originShardId(),
                op.worldId(),
                op.storageCategory(),
                op.regionX(),
                op.regionZ()
            );
            future.complete(FetchResult.errorResult());
            return;
        }
        future.complete(FetchResult.of(new StoredFragment(
            assembly.dataShards,
            assembly.parityShards,
            assembly.shardIndex,
            assembly.generation,
            assembly.originalLength,
            assembly.originalCrc32c,
            assembly.shardCrc32c,
            complete
        )));
    }

    private void handleInboundProbeReq(final GoldLeafShardPeerTransport.EcBlobOp req) throws IOException {
        final StoredFragment local = readLocalFragment(
            req.worldId(),
            req.storageCategory(),
            req.regionX(),
            req.regionZ()
        );
        if (local == null) {
            this.opSender.send(
                req.originShardId(),
                new GoldLeafShardPeerTransport.EcBlobOp(
                    GoldLeafShardPeerTransport.EC_OP_PROBE_RESP,
                    req.requestId(),
                    this.localNodeId,
                    req.worldId(),
                    req.storageCategory(),
                    req.regionX(),
                    req.regionZ(),
                    -1,
                    0,
                    0,
                    0L,
                    0,
                    0,
                    0,
                    0,
                    0,
                    GoldLeafShardPeerTransport.EC_STATUS_NOT_FOUND,
                    this.clockMs.getAsLong(),
                    new byte[0]
                )
            );
            return;
        }
        this.opSender.send(
            req.originShardId(),
            new GoldLeafShardPeerTransport.EcBlobOp(
                GoldLeafShardPeerTransport.EC_OP_PROBE_RESP,
                req.requestId(),
                this.localNodeId,
                req.worldId(),
                req.storageCategory(),
                req.regionX(),
                req.regionZ(),
                local.shardIndex(),
                local.dataShards(),
                local.parityShards(),
                local.generation(),
                local.originalLength(),
                local.originalCrc32c(),
                local.shardCrc32c(),
                0,
                0,
                GoldLeafShardPeerTransport.EC_STATUS_OK,
                this.clockMs.getAsLong(),
                new byte[0]
            )
        );
    }

    private void handleInboundProbeResp(final GoldLeafShardPeerTransport.EcBlobOp op) {
        final CompletableFuture<ProbeResult> future = this.pendingProbes.remove(op.requestId());
        if (future == null) {
            return;
        }
        if (op.status() == GoldLeafShardPeerTransport.EC_STATUS_OK && op.shardIndex() >= 0) {
            future.complete(new ProbeResult(
                true,
                false,
                op.dataShards(),
                op.parityShards(),
                op.shardIndex(),
                op.generation(),
                op.originalLength(),
                op.originalCrc32c(),
                op.shardCrc32c()
            ));
        } else if (op.status() == GoldLeafShardPeerTransport.EC_STATUS_NOT_FOUND) {
            future.complete(ProbeResult.notFound());
        } else {
            future.complete(ProbeResult.errorResult());
        }
    }

    private boolean putFragmentToPeer(
        final String targetPeer,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final StoredFragment fragment
    ) {
        for (int attempt = 0; attempt < PUT_MAX_ATTEMPTS; attempt++) {
            final UUID requestId = UUID.randomUUID();
            final CompletableFuture<Integer> ackFuture = new CompletableFuture<>();
            this.pendingPutAcks.put(requestId, ackFuture);
            try {
                final boolean allSent = sendChunkedOp(
                    targetPeer,
                    GoldLeafShardPeerTransport.EC_OP_PUT_CHUNK,
                    requestId,
                    worldId,
                    storageCategory,
                    regionX,
                    regionZ,
                    fragment
                );
                if (!allSent) {
                    this.pendingPutAcks.remove(requestId, ackFuture);
                    continue;
                }
                final Integer status = ackFuture.get(this.rpcTimeoutMs, TimeUnit.MILLISECONDS);
                if (status != null && status == GoldLeafShardPeerTransport.EC_STATUS_OK) {
                    return true;
                }
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                this.pendingPutAcks.remove(requestId, ackFuture);
                return false;
            } catch (final Exception ignored) {
                this.pendingPutAcks.remove(requestId, ackFuture);
            }
        }
        return false;
    }

    private CompletableFuture<FetchResult> requestFragmentFromPeer(
        final String targetPeer,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final UUID requestId = UUID.randomUUID();
        final CompletableFuture<FetchResult> future = new CompletableFuture<>();
        this.pendingGets.put(requestId, future);
        try {
            final boolean sent = this.opSender.send(
                targetPeer,
                new GoldLeafShardPeerTransport.EcBlobOp(
                    GoldLeafShardPeerTransport.EC_OP_GET_REQ,
                    requestId,
                    this.localNodeId,
                    worldId,
                    storageCategory,
                    regionX,
                    regionZ,
                    -1,
                    0,
                    0,
                    0L,
                    0,
                    0,
                    0,
                    0,
                    0,
                    GoldLeafShardPeerTransport.EC_STATUS_OK,
                    this.clockMs.getAsLong(),
                    new byte[0]
                )
            );
            if (!sent) {
                this.pendingGets.remove(requestId, future);
                future.complete(FetchResult.errorResult());
            }
        } catch (final IOException ex) {
            this.pendingGets.remove(requestId, future);
            future.complete(FetchResult.errorResult());
        }
        return future;
    }

    private CompletableFuture<ProbeResult> probePeer(
        final String targetPeer,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final UUID requestId = UUID.randomUUID();
        final CompletableFuture<ProbeResult> future = new CompletableFuture<>();
        this.pendingProbes.put(requestId, future);
        try {
            final boolean sent = this.opSender.send(
                targetPeer,
                new GoldLeafShardPeerTransport.EcBlobOp(
                    GoldLeafShardPeerTransport.EC_OP_PROBE_REQ,
                    requestId,
                    this.localNodeId,
                    worldId,
                    storageCategory,
                    regionX,
                    regionZ,
                    -1,
                    0,
                    0,
                    0L,
                    0,
                    0,
                    0,
                    0,
                    0,
                    GoldLeafShardPeerTransport.EC_STATUS_OK,
                    this.clockMs.getAsLong(),
                    new byte[0]
                )
            );
            if (!sent) {
                this.pendingProbes.remove(requestId, future);
                future.complete(ProbeResult.errorResult());
            }
        } catch (final IOException ex) {
            this.pendingProbes.remove(requestId, future);
            future.complete(ProbeResult.errorResult());
        }
        return future;
    }

    private boolean sendChunkedOp(
        final String targetPeer,
        final int opCode,
        final UUID requestId,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final StoredFragment fragment
    ) throws IOException {
        final byte[] payload = fragment.payload();
        final int maxChunk = GoldLeafShardPeerTransport.MAX_EC_CHUNK_PAYLOAD_BYTES;
        final int chunkCount = payload.length == 0 ? 1 : (payload.length + maxChunk - 1) / maxChunk;
        for (int c = 0; c < chunkCount; c++) {
            final int start = c * maxChunk;
            final int end = Math.min(payload.length, start + maxChunk);
            final byte[] slice = payload.length == 0 ? new byte[0] : Arrays.copyOfRange(payload, start, end);
            final boolean sent = this.opSender.send(
                targetPeer,
                new GoldLeafShardPeerTransport.EcBlobOp(
                    opCode,
                    requestId,
                    this.localNodeId,
                    worldId,
                    storageCategory,
                    regionX,
                    regionZ,
                    fragment.shardIndex(),
                    fragment.dataShards(),
                    fragment.parityShards(),
                    fragment.generation(),
                    fragment.originalLength(),
                    fragment.originalCrc32c(),
                    fragment.shardCrc32c(),
                    c,
                    chunkCount,
                    GoldLeafShardPeerTransport.EC_STATUS_OK,
                    this.clockMs.getAsLong(),
                    slice
                )
            );
            if (!sent) {
                return false;
            }
        }
        return true;
    }

    public Path resolveFragmentPath(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final String safeWorld = sanitizeSegment(normalizeWorld(worldId));
        final String safeCategory = sanitizeSegment(normalizeCategory(storageCategory));
        return this.shardStorageDir
            .resolve(safeWorld)
            .resolve(safeCategory)
            .resolve("r." + regionX + "." + regionZ + ".ec.frag");
    }

    private void writeLocalFragmentAtomic(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final StoredFragment fragment
    ) throws IOException {
        final StoredFragment existing = readLocalFragment(worldId, storageCategory, regionX, regionZ);
        if (existing != null && existing.generation() > fragment.generation()) {
            return;
        }
        final Path target = resolveFragmentPath(worldId, storageCategory, regionX, regionZ);
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(32 + fragment.payload().length);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(FRAGMENT_MAGIC);
            out.writeByte(FRAGMENT_VERSION);
            out.writeByte(fragment.dataShards());
            out.writeByte(fragment.parityShards());
            out.writeByte(fragment.shardIndex());
            out.writeLong(fragment.generation());
            out.writeInt(fragment.originalLength());
            out.writeInt(fragment.originalCrc32c());
            out.writeInt(fragment.shardCrc32c());
            out.writeInt(fragment.payload().length);
            out.write(fragment.payload());
        }
        writeFileAtomic(target, baos.toByteArray());
        this.knownLocalBlobs.put(
            new BlobKey(normalizeWorld(worldId), normalizeCategory(storageCategory), regionX, regionZ),
            Boolean.TRUE
        );
    }

    public @Nullable StoredFragment readLocalFragment(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final Path path = resolveFragmentPath(worldId, storageCategory, regionX, regionZ);
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(Files.newInputStream(path))) {
            final int magic = in.readInt();
            final byte version = in.readByte();
            if (magic != FRAGMENT_MAGIC || version != FRAGMENT_VERSION) {
                LOGGER.warn("[GoldLeaf-EC-Store S-004] Corrupt EC fragment header in {}", path);
                return null;
            }
            final int k = in.readUnsignedByte();
            final int m = in.readUnsignedByte();
            final int shardIdx = in.readUnsignedByte();
            final long generation = in.readLong();
            final int originalLength = in.readInt();
            final int originalCrc32c = in.readInt();
            final int shardCrc32c = in.readInt();
            final int payloadLen = in.readInt();
            ReedSolomonCodec.validateParams(k, m);
            if (shardIdx >= k + m || originalLength < 0 || payloadLen < 0) {
                LOGGER.warn("[GoldLeaf-EC-Store S-004] Out-of-bounds EC fragment metadata in {}", path);
                return null;
            }
            final int expectedShardSize = originalLength == 0 ? 0 : (originalLength + k - 1) / k;
            if (payloadLen != expectedShardSize) {
                LOGGER.warn("[GoldLeaf-EC-Store S-004] EC fragment length mismatch in {}", path);
                return null;
            }
            final byte[] payload = payloadLen == 0 ? new byte[0] : in.readNBytes(payloadLen);
            if (payload.length != payloadLen) {
                LOGGER.warn("[GoldLeaf-EC-Store S-004] Truncated EC fragment in {}", path);
                return null;
            }
            final int actualCrc = GoldLeafShardPeerTransport.computeCrc32c(payload);
            if (actualCrc != shardCrc32c) {
                LOGGER.warn(
                    "[GoldLeaf-EC-Store S-004] CRC-32C mismatch in EC fragment {} (expected=0x{}, actual=0x{})",
                    path,
                    Integer.toHexString(shardCrc32c),
                    Integer.toHexString(actualCrc)
                );
                return null;
            }
            return new StoredFragment(k, m, shardIdx, generation, originalLength, originalCrc32c, shardCrc32c, payload);
        } catch (final IOException | IllegalArgumentException ex) {
            LOGGER.warn("[GoldLeaf-EC-Store S-004] Failed reading EC fragment {}: {}", path, ex.getMessage());
            return null;
        }
    }

    private List<String> selectTargets(
        final String worldId,
        final int regionX,
        final int regionZ,
        final int limit
    ) {
        final List<ShardPlacementPolicy.ShardCandidate> candidates = this.candidateSupplier.get();
        return ShardPlacementPolicy.rankCandidatesForRegion(worldId, regionX, regionZ, candidates, limit);
    }

    private long nextGeneration() {
        final long now = Math.max(1L, this.clockMs.getAsLong());
        return this.generationClock.updateAndGet(prev -> Math.max(now, prev + 1L));
    }

    private void evictStaleAssemblies() {
        final long cutoff = this.clockMs.getAsLong() - ASSEMBLY_STALE_TTL_MS;
        this.inboundPutAssemblies.entrySet().removeIf(e -> e.getValue().createdAtMs < cutoff);
        this.inboundGetAssemblies.entrySet().removeIf(e -> e.getValue().createdAtMs < cutoff);
    }

    private void ensureOpen() throws IOException {
        if (this.closed.get()) {
            throw new IOException("ErasureCodedPeerBlobStore is closed");
        }
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        if (this.attachedEngine != null) {
            this.attachedEngine.setEcBlobOpListener(null);
        }
        this.pendingPutAcks.values().forEach(f -> f.cancel(true));
        this.pendingPutAcks.clear();
        this.pendingGets.values().forEach(f -> f.cancel(true));
        this.pendingGets.clear();
        this.pendingProbes.values().forEach(f -> f.cancel(true));
        this.pendingProbes.clear();
        this.inboundPutAssemblies.clear();
        this.inboundGetAssemblies.clear();
    }

    private static String normalizeWorld(final @Nullable String worldId) {
        return worldId == null || worldId.isBlank() ? LcaResidencyManager.DEFAULT_WORLD_ID : worldId;
    }

    private static String normalizeCategory(final @Nullable String storageCategory) {
        return storageCategory == null || storageCategory.isBlank() ? "region" : storageCategory;
    }

    private static String sanitizeSegment(final String raw) {
        return raw.replace(':', '_').replace('/', '_').replace('\\', '_');
    }

    private static void writeFileAtomic(final Path target, final byte[] bytes) throws IOException {
        final Path abs = target.toAbsolutePath().normalize();
        final Path parent = abs.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final Path tmp = (parent != null ? parent : Path.of("."))
            .resolve(abs.getFileName() + ".ec." + UUID.randomUUID() + ".tmp");
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        }
    }
}
