package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardEngine;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.ShardPlacementPolicy;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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
import java.util.zip.CRC32C;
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
    private static final int FRAGMENT_HEADER_BYTES = 32;
    private static final int STRIPE_BYTES = 65_536;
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

    private record FragmentHeader(
        int dataShards,
        int parityShards,
        int shardIndex,
        long generation,
        int originalLength,
        int originalCrc32c,
        int shardCrc32c,
        int payloadLength
    ) {
    }

    private interface FragmentSource {
        int length();

        void readRange(int offset, byte[] dest, int destOff, int len) throws IOException;
    }

    private static final class FileSliceFragmentSource implements FragmentSource {
        private final FileChannel channel;
        private final long baseOffset;
        private final long availableBytes;
        private final int totalLength;

        FileSliceFragmentSource(
            final FileChannel channel,
            final long baseOffset,
            final long availableBytes,
            final int totalLength
        ) {
            this.channel = channel;
            this.baseOffset = baseOffset;
            this.availableBytes = Math.max(0L, availableBytes);
            this.totalLength = totalLength;
        }

        @Override
        public int length() {
            return this.totalLength;
        }

        @Override
        public void readRange(final int offset, final byte[] dest, final int destOff, final int len) throws IOException {
            if (len <= 0) {
                return;
            }
            final long availFromOffset = Math.max(0L, this.availableBytes - offset);
            final int toRead = (int) Math.min(len, availFromOffset);
            if (toRead > 0) {
                readFullyAt(this.channel, this.baseOffset + offset, dest, destOff, toRead);
            }
            if (toRead < len) {
                Arrays.fill(dest, destOff + toRead, destOff + len, (byte) 0);
            }
        }
    }

    private static final class NativeBlockFragmentSource implements FragmentSource {
        private final NativeOffHeapAllocator.NativeBlock block;
        private final int totalLength;

        NativeBlockFragmentSource(final NativeOffHeapAllocator.NativeBlock block, final int totalLength) {
            this.block = block;
            this.totalLength = totalLength;
        }

        @Override
        public int length() {
            return this.totalLength;
        }

        @Override
        public void readRange(final int offset, final byte[] dest, final int destOff, final int len) {
            if (len <= 0) {
                return;
            }
            MemorySegment.copy(this.block.segment(), ValueLayout.JAVA_BYTE, offset, dest, destOff, len);
        }
    }

    private static final class ChunkedArrayFragmentSource implements FragmentSource {
        private final byte[][] chunks;
        private final int[] offsets;
        private final int totalLength;

        ChunkedArrayFragmentSource(final byte[][] chunks) {
            this.chunks = chunks;
            this.offsets = new int[chunks.length + 1];
            int pos = 0;
            for (int i = 0; i < chunks.length; i++) {
                this.offsets[i] = pos;
                pos += chunks[i].length;
            }
            this.offsets[chunks.length] = pos;
            this.totalLength = pos;
        }

        @Override
        public int length() {
            return this.totalLength;
        }

        @Override
        public void readRange(final int offset, final byte[] dest, final int destOff, final int len) {
            if (len <= 0) {
                return;
            }
            int remaining = len;
            int curOff = offset;
            int outPos = destOff;
            int idx = Arrays.binarySearch(this.offsets, 0, this.chunks.length, curOff);
            if (idx < 0) {
                idx = -idx - 2;
            }
            if (idx < 0) {
                idx = 0;
            }
            while (remaining > 0 && idx < this.chunks.length) {
                final int chunkStart = this.offsets[idx];
                final byte[] chunk = this.chunks[idx];
                final int inChunkOff = curOff - chunkStart;
                final int avail = chunk.length - inChunkOff;
                if (avail > 0) {
                    final int take = Math.min(remaining, avail);
                    System.arraycopy(chunk, inChunkOff, dest, outPos, take);
                    curOff += take;
                    outPos += take;
                    remaining -= take;
                }
                idx++;
            }
            if (remaining > 0) {
                Arrays.fill(dest, outPos, outPos + remaining, (byte) 0);
            }
        }
    }

    private record CollectedFragment(
        FragmentHeader header,
        @Nullable Path localFilePath,
        byte @Nullable [][] remoteChunks
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof CollectedFragment other
                && Objects.equals(this.header, other.header)
                && Objects.equals(this.localFilePath, other.localFilePath)
                && Arrays.deepEquals(this.remoteChunks, other.remoteChunks));
        }

        @Override
        public int hashCode() {
            int result = Objects.hashCode(this.header);
            result = 31 * result + Objects.hashCode(this.localFilePath);
            result = 31 * result + Arrays.deepHashCode(this.remoteChunks);
            return result;
        }

        @Override
        public String toString() {
            return "CollectedFragment[header=" + this.header
                + ", localFilePath=" + this.localFilePath
                + ", remoteChunks=" + (this.remoteChunks != null ? this.remoteChunks.length : -1) + "]";
        }
    }

    private record FetchResult(boolean found, boolean error, @Nullable CollectedFragment fragment) {
        static FetchResult notFound() {
            return new FetchResult(false, false, null);
        }

        static FetchResult errorResult() {
            return new FetchResult(false, true, null);
        }

        static FetchResult of(final CollectedFragment fragment) {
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

        synchronized byte @Nullable [][] addChunk(final int index, final byte[] data) {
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
            return this.chunks;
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
    private final AtomicLong activeParityBytes = new AtomicLong();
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

    long activeParityBytes() {
        return this.activeParityBytes.get();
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

        final long fileLenLong = Files.size(localSource);
        if (fileLenLong > Integer.MAX_VALUE) {
            throw new IOException(
                "Cold region blob exceeds 2 GiB EC protocol bound (" + fileLenLong + " bytes): " + localSource
            );
        }
        final int originalLength = (int) fileLenLong;
        final int shardSize = originalLength == 0 ? 0 : (originalLength + this.dataShards - 1) / this.dataShards;
        final long generation = nextGeneration();

        final NativeOffHeapAllocator.NativeBlock[] parityBlocks = new NativeOffHeapAllocator.NativeBlock[this.parityShards];
        try (FileChannel srcChannel = FileChannel.open(localSource, StandardOpenOption.READ)) {
            final int[] shardCrcs = new int[total];
            final int originalCrc;
            if (shardSize == 0) {
                originalCrc = (int) new CRC32C().getValue();
                for (int i = 0; i < total; i++) {
                    shardCrcs[i] = originalCrc;
                }
            } else {
                for (int p = 0; p < this.parityShards; p++) {
                    parityBlocks[p] = NativeOffHeapAllocator.allocateZeroed(shardSize, 64L, false);
                    this.activeParityBytes.addAndGet(parityBlocks[p].allocatedBytes());
                }
                final int stripeCap = Math.min(STRIPE_BYTES, shardSize);
                final byte[][] dataStripes = new byte[this.dataShards][stripeCap];
                final byte[][] parityStripes = new byte[this.parityShards][stripeCap];
                final CRC32C[] crcs = new CRC32C[total];
                for (int i = 0; i < total; i++) {
                    crcs[i] = new CRC32C();
                }

                // Compute full-blob CRC-32C sequentially using a single <= 64 KiB buffer.
                originalCrc = computeChannelCrc32c(srcChannel, 0L, originalLength, dataStripes[0]);

                // Encode k data shards into m off-heap parity blocks in <= 64 KiB stripes (0 humongous heap).
                for (int off = 0; off < shardSize; off += stripeCap) {
                    final int len = Math.min(stripeCap, shardSize - off);
                    for (int c = 0; c < this.dataShards; c++) {
                        final long shardBase = (long) c * shardSize;
                        final long avail = Math.max(0L, (long) originalLength - shardBase - off);
                        final int toRead = (int) Math.min(len, avail);
                        if (toRead > 0) {
                            readFullyAt(srcChannel, shardBase + off, dataStripes[c], 0, toRead);
                        }
                        if (toRead < len) {
                            Arrays.fill(dataStripes[c], toRead, len, (byte) 0);
                        }
                        crcs[c].update(dataStripes[c], 0, len);
                    }
                    ReedSolomonCodec.encodeStripe(dataStripes, parityStripes, len, this.dataShards, this.parityShards);
                    for (int p = 0; p < this.parityShards; p++) {
                        crcs[this.dataShards + p].update(parityStripes[p], 0, len);
                        MemorySegment.copy(
                            parityStripes[p],
                            0,
                            parityBlocks[p].segment(),
                            ValueLayout.JAVA_BYTE,
                            off,
                            len
                        );
                    }
                }
                for (int i = 0; i < total; i++) {
                    shardCrcs[i] = (int) crcs[i].getValue();
                }
            }

            int committed = 0;
            final List<String> failures = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                final String targetPeer = targets.get(i);
                final FragmentHeader header = new FragmentHeader(
                    this.dataShards,
                    this.parityShards,
                    i,
                    generation,
                    originalLength,
                    originalCrc,
                    shardCrcs[i],
                    shardSize
                );
                final FragmentSource source;
                if (i < this.dataShards) {
                    final long shardBase = (long) i * shardSize;
                    final long avail = Math.max(0L, (long) originalLength - shardBase);
                    source = new FileSliceFragmentSource(srcChannel, shardBase, avail, shardSize);
                } else {
                    source = shardSize == 0
                        ? new ChunkedArrayFragmentSource(new byte[0][])
                        : new NativeBlockFragmentSource(parityBlocks[i - this.dataShards], shardSize);
                }
                if (this.localNodeId.equals(targetPeer)) {
                    writeLocalFragmentStreamAtomic(safeWorld, safeCategory, regionX, regionZ, header, source);
                    committed++;
                } else {
                    if (putFragmentSourceToPeer(targetPeer, safeWorld, safeCategory, regionX, regionZ, header, source)) {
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
        } finally {
            for (final NativeOffHeapAllocator.NativeBlock block : parityBlocks) {
                if (block != null) {
                    final long allocated = block.allocatedBytes();
                    try {
                        block.freeNow();
                    } finally {
                        this.activeParityBytes.addAndGet(-allocated);
                    }
                }
            }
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
        final List<CollectedFragment> collected = new ArrayList<>(targets.size());
        int errorResponses = 0;

        for (final String target : targets) {
            if (this.localNodeId.equals(target)) {
                final Path localPath = resolveFragmentPath(safeWorld, safeCategory, regionX, regionZ);
                final FragmentHeader localHdr = readLocalFragmentHeader(localPath, true);
                if (localHdr != null) {
                    collected.add(new CollectedFragment(localHdr, localPath, null));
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

        final Map<Long, List<CollectedFragment>> byGeneration = new HashMap<>();
        for (final CollectedFragment frag : collected) {
            byGeneration.computeIfAbsent(frag.header().generation(), ignored -> new ArrayList<>()).add(frag);
        }
        final List<Long> generationsDesc = new ArrayList<>(byGeneration.keySet());
        generationsDesc.sort(Comparator.reverseOrder());

        for (final long gen : generationsDesc) {
            final List<CollectedFragment> group = byGeneration.get(gen);
            final FragmentHeader meta = group.get(0).header();
            final int k = meta.dataShards();
            final int m = meta.parityShards();
            final int total = k + m;
            final CollectedFragment[] shardSlots = new CollectedFragment[total];
            final boolean[] present = new boolean[total];
            int validCount = 0;
            for (final CollectedFragment frag : group) {
                final FragmentHeader h = frag.header();
                if (h.dataShards() != k
                    || h.parityShards() != m
                    || h.originalLength() != meta.originalLength()
                    || h.originalCrc32c() != meta.originalCrc32c()
                    || h.payloadLength() != meta.payloadLength()) {
                    continue;
                }
                final int idx = h.shardIndex();
                if (idx >= 0 && idx < total && !present[idx]) {
                    shardSlots[idx] = frag;
                    present[idx] = true;
                    validCount++;
                }
            }
            if (validCount < k) {
                continue;
            }
            reconstructStreamingAtomic(
                safeWorld,
                safeCategory,
                regionX,
                regionZ,
                meta,
                shardSlots,
                present,
                localDestination
            );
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
                final FragmentHeader local = readLocalFragmentHeader(
                    resolveFragmentPath(safeWorld, safeCategory, regionX, regionZ),
                    true
                );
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
                final FragmentHeader local = readLocalFragmentHeader(
                    resolveFragmentPath(safeWorld, safeCategory, regionX, regionZ),
                    true
                );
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
        final byte[][] chunks = assembly.addChunk(op.chunkIndex(), op.payload());
        if (chunks == null) {
            return;
        }
        this.inboundPutAssemblies.remove(op.requestId(), assembly);
        final int actualCrc = computeChunksCrc32c(chunks);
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
            final ChunkedArrayFragmentSource source = new ChunkedArrayFragmentSource(chunks);
            final int expectedShardSize = assembly.originalLength == 0
                ? 0
                : (assembly.originalLength + assembly.dataShards - 1) / assembly.dataShards;
            if (source.length() != expectedShardSize) {
                throw new IllegalArgumentException(
                    "Fragment length mismatch: expected " + expectedShardSize + ", got " + source.length()
                );
            }
            writeLocalFragmentStreamAtomic(
                op.worldId(),
                op.storageCategory(),
                op.regionX(),
                op.regionZ(),
                new FragmentHeader(
                    assembly.dataShards,
                    assembly.parityShards,
                    assembly.shardIndex,
                    assembly.generation,
                    assembly.originalLength,
                    assembly.originalCrc32c,
                    assembly.shardCrc32c,
                    source.length()
                ),
                source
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
        final Path path = resolveFragmentPath(
            req.worldId(),
            req.storageCategory(),
            req.regionX(),
            req.regionZ()
        );
        final FragmentHeader local = readLocalFragmentHeader(path, true);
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
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            final FragmentSource source = new FileSliceFragmentSource(
                ch,
                FRAGMENT_HEADER_BYTES,
                local.payloadLength(),
                local.payloadLength()
            );
            sendChunkedStreamOp(
                req.originShardId(),
                GoldLeafShardPeerTransport.EC_OP_GET_CHUNK,
                req.requestId(),
                req.worldId(),
                req.storageCategory(),
                req.regionX(),
                req.regionZ(),
                local,
                source
            );
        }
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
        final byte[][] chunks = assembly.addChunk(op.chunkIndex(), op.payload());
        if (chunks == null) {
            return;
        }
        this.inboundGetAssemblies.remove(op.requestId(), assembly);
        this.pendingGets.remove(op.requestId(), future);
        final int actualCrc = computeChunksCrc32c(chunks);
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
        int totalLen = 0;
        for (final byte[] chunk : chunks) {
            totalLen += chunk.length;
        }
        final FragmentHeader hdr = new FragmentHeader(
            assembly.dataShards,
            assembly.parityShards,
            assembly.shardIndex,
            assembly.generation,
            assembly.originalLength,
            assembly.originalCrc32c,
            assembly.shardCrc32c,
            totalLen
        );
        future.complete(FetchResult.of(new CollectedFragment(hdr, null, chunks)));
    }

    private void handleInboundProbeReq(final GoldLeafShardPeerTransport.EcBlobOp req) throws IOException {
        final FragmentHeader local = readLocalFragmentHeader(
            resolveFragmentPath(req.worldId(), req.storageCategory(), req.regionX(), req.regionZ()),
            true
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

    private boolean putFragmentSourceToPeer(
        final String targetPeer,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final FragmentHeader header,
        final FragmentSource source
    ) {
        for (int attempt = 0; attempt < PUT_MAX_ATTEMPTS; attempt++) {
            final UUID requestId = UUID.randomUUID();
            final CompletableFuture<Integer> ackFuture = new CompletableFuture<>();
            this.pendingPutAcks.put(requestId, ackFuture);
            try {
                final boolean allSent = sendChunkedStreamOp(
                    targetPeer,
                    GoldLeafShardPeerTransport.EC_OP_PUT_CHUNK,
                    requestId,
                    worldId,
                    storageCategory,
                    regionX,
                    regionZ,
                    header,
                    source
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

    private boolean sendChunkedStreamOp(
        final String targetPeer,
        final int opCode,
        final UUID requestId,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final FragmentHeader header,
        final FragmentSource source
    ) throws IOException {
        final int payloadLen = source.length();
        final int maxChunk = GoldLeafShardPeerTransport.MAX_EC_CHUNK_PAYLOAD_BYTES;
        final int chunkCount = payloadLen == 0 ? 1 : (payloadLen + maxChunk - 1) / maxChunk;
        for (int c = 0; c < chunkCount; c++) {
            final int start = c * maxChunk;
            final int len = payloadLen == 0 ? 0 : Math.min(maxChunk, payloadLen - start);
            final byte[] slice = len == 0 ? new byte[0] : new byte[len];
            if (len > 0) {
                source.readRange(start, slice, 0, len);
            }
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
                    header.shardIndex(),
                    header.dataShards(),
                    header.parityShards(),
                    header.generation(),
                    header.originalLength(),
                    header.originalCrc32c(),
                    header.shardCrc32c(),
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

    private void writeLocalFragmentStreamAtomic(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final FragmentHeader header,
        final FragmentSource source
    ) throws IOException {
        final Path target = resolveFragmentPath(worldId, storageCategory, regionX, regionZ);
        final FragmentHeader existing = readLocalFragmentHeader(target, true);
        if (existing != null && existing.generation() > header.generation()) {
            return;
        }
        final Path abs = target.toAbsolutePath().normalize();
        final Path parent = abs.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final Path tmp = (parent != null ? parent : Path.of("."))
            .resolve(abs.getFileName() + ".ec." + UUID.randomUUID() + ".tmp");
        try {
            final int payloadLen = source.length();
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), STRIPE_BYTES))) {
                out.writeInt(FRAGMENT_MAGIC);
                out.writeByte(FRAGMENT_VERSION);
                out.writeByte(header.dataShards());
                out.writeByte(header.parityShards());
                out.writeByte(header.shardIndex());
                out.writeLong(header.generation());
                out.writeInt(header.originalLength());
                out.writeInt(header.originalCrc32c());
                out.writeInt(header.shardCrc32c());
                out.writeInt(payloadLen);
                if (payloadLen > 0) {
                    final byte[] buf = new byte[Math.min(STRIPE_BYTES, payloadLen)];
                    for (int off = 0; off < payloadLen; off += buf.length) {
                        final int len = Math.min(buf.length, payloadLen - off);
                        source.readRange(off, buf, 0, len);
                        out.write(buf, 0, len);
                    }
                }
            }
            moveAtomicReplace(tmp, abs);
        } catch (final IOException ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        }
        this.knownLocalBlobs.put(
            new BlobKey(normalizeWorld(worldId), normalizeCategory(storageCategory), regionX, regionZ),
            Boolean.TRUE
        );
    }

    private @Nullable FragmentHeader readLocalFragmentHeader(final Path path, final boolean verifyPayloadCrc) {
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path), STRIPE_BYTES))) {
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
            if (verifyPayloadCrc) {
                final CRC32C crc = new CRC32C();
                int remaining = payloadLen;
                if (remaining > 0) {
                    final byte[] buf = new byte[Math.min(STRIPE_BYTES, remaining)];
                    while (remaining > 0) {
                        final int n = in.read(buf, 0, Math.min(buf.length, remaining));
                        if (n < 0) {
                            LOGGER.warn("[GoldLeaf-EC-Store S-004] Truncated EC fragment in {}", path);
                            return null;
                        }
                        crc.update(buf, 0, n);
                        remaining -= n;
                    }
                }
                final int actualCrc = (int) crc.getValue();
                if (actualCrc != shardCrc32c) {
                    LOGGER.warn(
                        "[GoldLeaf-EC-Store S-004] CRC-32C mismatch in EC fragment {} (expected=0x{}, actual=0x{})",
                        path,
                        Integer.toHexString(shardCrc32c),
                        Integer.toHexString(actualCrc)
                    );
                    return null;
                }
            }
            return new FragmentHeader(k, m, shardIdx, generation, originalLength, originalCrc32c, shardCrc32c, payloadLen);
        } catch (final IOException | IllegalArgumentException ex) {
            LOGGER.warn("[GoldLeaf-EC-Store S-004] Failed reading EC fragment {}: {}", path, ex.getMessage());
            return null;
        }
    }

    private void reconstructStreamingAtomic(
        final String safeWorld,
        final String safeCategory,
        final int regionX,
        final int regionZ,
        final FragmentHeader meta,
        final CollectedFragment[] shardSlots,
        final boolean[] present,
        final Path localDestination
    ) throws IOException {
        final int k = meta.dataShards();
        final int m = meta.parityShards();
        final int total = k + m;
        final int originalLength = meta.originalLength();
        final int shardSize = meta.payloadLength();

        final int[] selectedRows = new int[k];
        int selectedCount = 0;
        boolean allDataPresent = true;
        for (int i = 0; i < total; i++) {
            if (present[i]) {
                if (selectedCount < k) {
                    selectedRows[selectedCount++] = i;
                }
            } else if (i < k) {
                allDataPresent = false;
            }
        }

        final Path abs = localDestination.toAbsolutePath().normalize();
        final Path parent = abs.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final Path tmp = (parent != null ? parent : Path.of("."))
            .resolve(abs.getFileName() + ".ec." + UUID.randomUUID() + ".tmp");

        final List<FileChannel> openedChannels = new ArrayList<>(k);
        try {
            final FragmentSource[] selectedSources = new FragmentSource[k];
            for (int r = 0; r < k; r++) {
                final CollectedFragment cf = shardSlots[selectedRows[r]];
                if (cf.localFilePath() != null) {
                    final FileChannel ch = FileChannel.open(cf.localFilePath(), StandardOpenOption.READ);
                    openedChannels.add(ch);
                    selectedSources[r] = new FileSliceFragmentSource(ch, FRAGMENT_HEADER_BYTES, shardSize, shardSize);
                } else {
                    selectedSources[r] = new ChunkedArrayFragmentSource(Objects.requireNonNull(cf.remoteChunks()));
                }
            }

            final int actualCrc;
            if (originalLength == 0) {
                Files.write(tmp, new byte[0]);
                actualCrc = (int) new CRC32C().getValue();
            } else if (allDataPresent) {
                final CRC32C crc = new CRC32C();
                final byte[] buf = new byte[Math.min(STRIPE_BYTES, shardSize)];
                try (BufferedOutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp), STRIPE_BYTES)) {
                    int remainingTotal = originalLength;
                    for (int c = 0; c < k && remainingTotal > 0; c++) {
                        final int toWriteFromShard = Math.min(shardSize, remainingTotal);
                        for (int off = 0; off < toWriteFromShard; off += buf.length) {
                            final int len = Math.min(buf.length, toWriteFromShard - off);
                            selectedSources[c].readRange(off, buf, 0, len);
                            crc.update(buf, 0, len);
                            out.write(buf, 0, len);
                        }
                        remainingTotal -= toWriteFromShard;
                    }
                }
                actualCrc = (int) crc.getValue();
            } else {
                final int[][] inverse = ReedSolomonCodec.buildDecodeMatrix(selectedRows, k, m);
                final int stripeCap = Math.min(STRIPE_BYTES, shardSize);
                final byte[][] inStripes = new byte[k][stripeCap];
                final byte[][] outStripes = new byte[k][stripeCap];
                try (FileChannel outCh = FileChannel.open(
                    tmp,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
                )) {
                    for (int off = 0; off < shardSize; off += stripeCap) {
                        final int len = Math.min(stripeCap, shardSize - off);
                        for (int c = 0; c < k; c++) {
                            selectedSources[c].readRange(off, inStripes[c], 0, len);
                        }
                        ReedSolomonCodec.decodeStripe(inStripes, inverse, outStripes, len, k);
                        for (int d = 0; d < k; d++) {
                            final long filePos = (long) d * shardSize + off;
                            if (filePos >= originalLength) {
                                continue;
                            }
                            final int writeLen = (int) Math.min(len, originalLength - filePos);
                            writeFullyAt(outCh, filePos, outStripes[d], 0, writeLen);
                        }
                    }
                    actualCrc = computeChannelCrc32c(outCh, 0L, originalLength, inStripes[0]);
                }
            }

            if (actualCrc != meta.originalCrc32c()) {
                throw new IOException(
                    "Full-blob CRC-32C mismatch after RAID-5/6 reconstruction for "
                        + safeWorld + ":" + safeCategory + " (" + regionX + "," + regionZ
                        + "): expected=0x" + Integer.toHexString(meta.originalCrc32c())
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            moveAtomicReplace(tmp, abs);
        } catch (final IOException ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        } finally {
            for (final FileChannel ch : openedChannels) {
                try {
                    ch.close();
                } catch (final IOException closeEx) {
                    LOGGER.warn("[GoldLeaf-EC-Store S-004] Failed closing local EC fragment channel: {}", closeEx.getMessage());
                }
            }
        }
    }

    private static int computeChunksCrc32c(final byte[][] chunks) {
        final CRC32C crc = new CRC32C();
        for (final byte[] chunk : chunks) {
            if (chunk != null && chunk.length > 0) {
                crc.update(chunk, 0, chunk.length);
            }
        }
        return (int) crc.getValue();
    }

    private static int computeChannelCrc32c(
        final FileChannel channel,
        final long startPos,
        final int totalLen,
        final byte[] scratch
    ) throws IOException {
        final CRC32C crc = new CRC32C();
        int remaining = totalLen;
        long pos = startPos;
        while (remaining > 0) {
            final int step = Math.min(scratch.length, remaining);
            readFullyAt(channel, pos, scratch, 0, step);
            crc.update(scratch, 0, step);
            pos += step;
            remaining -= step;
        }
        return (int) crc.getValue();
    }

    private static void readFullyAt(
        final FileChannel channel,
        final long startPos,
        final byte[] dest,
        final int destOff,
        final int len
    ) throws IOException {
        final ByteBuffer bb = ByteBuffer.wrap(dest, destOff, len);
        long pos = startPos;
        while (bb.hasRemaining()) {
            final int n = channel.read(bb, pos);
            if (n < 0) {
                throw new IOException("Unexpected EOF reading EC file at offset " + pos);
            }
            pos += n;
        }
    }

    private static void writeFullyAt(
        final FileChannel channel,
        final long startPos,
        final byte[] src,
        final int srcOff,
        final int len
    ) throws IOException {
        final ByteBuffer bb = ByteBuffer.wrap(src, srcOff, len);
        long pos = startPos;
        while (bb.hasRemaining()) {
            final int n = channel.write(bb, pos);
            pos += n;
        }
    }

    private static void moveAtomicReplace(final Path tmp, final Path abs) throws IOException {
        try {
            Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException ignored) {
            Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
        }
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
}
