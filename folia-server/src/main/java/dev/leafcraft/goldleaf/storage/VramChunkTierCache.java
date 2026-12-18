package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Off-tick clean-{@code .lca} discrete-GPU VRAM L2 chunk cache sitting between RAM
 * ({@code ActiveSlab}) and durable SSD {@code .lca} archives ({@code goldleaf-ADR-038},
 * {@code goldleaf-ADR-045}, {@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Only clean chunks that are already durable on SSD are cached in VRAM; SSD remains 100%
 * authoritative for crash durability. Concurrent SSD writes are fenced per chunk via two-phase
 * {@link #beginWrite(String, int, int)} / {@link #commitWrite} / {@link #abortWrite} so in-flight
 * writes never serve stale VRAM bytes and failed pre-SSD writes never discard valid durable cache
 * entries. All PCIe DMA transfers run strictly off {@link TickThread} ({@code S-005}), allocate
 * zero host {@code calloc} staging during slab creation, store {@code <= 80 B} of host metadata per
 * chunk, and auto-disable on CPU-only hosts and unified-memory GPUs/APUs.</p>
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-045, goldleaf-ADR-017
 * @trace S-001, S-002, S-004, S-005
 */
@NullMarked
public final class VramChunkTierCache implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VramChunkTierCache.class);

    public static final int DEFAULT_SLAB_BYTES = 64 * 1024 * 1024;
    public static final int MAX_ENTRY_BYTES = 4 * 1024 * 1024;
    public static final int INITIAL_STAGING_BYTES = 128 * 1024;
    public static final int MAX_AUTO_VRAM_MB = 2048;
    private static final long MIB = 1024L * 1024L;
    private static final int META_CODEC_MAGIC = 0x474C5631; // "GLV1"
    private static final long SLAB_WRAP_DRAIN_NANOS = 2_000_000L;

    /**
     * Injectable discrete-VRAM slab backend so Gate 1 tests exercise ring wrap-around, coherence,
     * error handling, and unified-memory auto-disable identically on CPU-only CI and GPU hosts.
     */
    public interface VramSlabBackend {
        boolean isDiscreteGpuAvailable();

        long deviceGlobalMemBytes();

        @Nullable VramSlabHandle allocateSlab(int sizeBytes);
    }

    /**
     * Single fixed-size discrete VRAM slab handle with bounds-checked slice read/write.
     */
    public interface VramSlabHandle extends AutoCloseable {
        int sizeBytes();

        boolean writeSlice(int vramOffset, ByteBuffer srcDirectBuf, int srcOffset, int length);

        boolean readSlice(int vramOffset, ByteBuffer dstDirectBuf, int dstOffset, int length);

        @Override
        void close();
    }

    /**
     * Hydrated clean chunk pair returned on a VRAM L2 hit.
     */
    public record VramCachedChunk(
        RawChunkFrameSnapshot frame,
        LcaDecodedChunkMeta meta
    ) {
    }

    /**
     * Compact per-chunk host index entry ({@code <= 80 B} object footprint on compressed-oops JVMs;
     * {@code sharedDictIdToRuntimeId} is shared by reference across all 1,024 chunks in a region).
     */
    private static final class VramChunkEntry {
        final int slabIdx;
        final long slabGen;
        final int vramOffset;
        final int frameLen;
        final int metaLen;
        final int dataVersion;
        final int minSectionY;
        final int sectionCount;
        final int residualNbtRelOffset;
        final int formatVersion;
        final int @Nullable [] sharedDictIdToRuntimeId;

        VramChunkEntry(
            final int slabIdx,
            final long slabGen,
            final int vramOffset,
            final int frameLen,
            final int metaLen,
            final int dataVersion,
            final int minSectionY,
            final int sectionCount,
            final int residualNbtRelOffset,
            final int formatVersion,
            final int @Nullable [] sharedDictIdToRuntimeId
        ) {
            this.slabIdx = slabIdx;
            this.slabGen = slabGen;
            this.vramOffset = vramOffset;
            this.frameLen = frameLen;
            this.metaLen = metaLen;
            this.dataVersion = dataVersion;
            this.minSectionY = minSectionY;
            this.sectionCount = sectionCount;
            this.residualNbtRelOffset = residualNbtRelOffset;
            this.formatVersion = formatVersion;
            this.sharedDictIdToRuntimeId = sharedDictIdToRuntimeId;
        }
    }

    private record SlabEntryRef(String worldId, long chunkKey, VramChunkEntry entry) {
    }

    private static final class WriteFenceState {
        volatile int activeWrites;
        volatile long maxCommittedToken;
    }

    private static final int PUT_FAILED = 0;
    private static final int PUT_STORED = 1;
    private static final int PUT_STALE_SKIPPED = 2;

    private static final class SlabSlot {
        final VramSlabHandle handle;
        final AtomicLong generation = new AtomicLong(1L);
        final AtomicInteger inFlightReads = new AtomicInteger(0);
        volatile boolean wrapping;
        int writeCursor;
        final ArrayList<SlabEntryRef> residentEntries = new ArrayList<>();

        SlabSlot(final VramSlabHandle handle) {
            this.handle = handle;
        }
    }

    private record FenceKey(String worldId, long chunkKey) {
    }

    private static final class OpenClVramSlabBackend implements VramSlabBackend {
        private final int deviceIndex;

        OpenClVramSlabBackend(final int deviceIndex) {
            this.deviceIndex = deviceIndex;
        }

        private boolean shouldProbeOpenCl() {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            if (cfg == null || cfg.storage == null || !cfg.storage.vramChunkTierEnabled
                || cfg.storage.vramChunkTierMaxMb == 0) {
                return false;
            }
            if (GoldLeafOpenClBridge.isInitializedAndAvailable()) {
                return true;
            }
            // Only trigger eager OpenCL init if explicitly sized > 0 or GPU worldgen is enabled,
            // avoiding +260 MiB NVIDIA OpenCL driver RSS on CPU-only mode servers (S-002).
            final boolean gpuConfigured = (cfg.worldgen != null && cfg.worldgen.openclGpuEnabled)
                || cfg.storage.vramChunkTierMaxMb > 0;
            return gpuConfigured && GoldLeafOpenClBridge.isAvailable();
        }

        @Override
        public boolean isDiscreteGpuAvailable() {
            if (!shouldProbeOpenCl() || this.deviceIndex < 0 || this.deviceIndex >= GoldLeafOpenClBridge.deviceCount()) {
                return false;
            }
            return !GoldLeafOpenClBridge.deviceIsUnifiedMemory(this.deviceIndex);
        }

        @Override
        public long deviceGlobalMemBytes() {
            if (!isDiscreteGpuAvailable()) {
                return 0L;
            }
            return GoldLeafOpenClBridge.deviceGlobalMemBytes(this.deviceIndex);
        }

        @Override
        public @Nullable VramSlabHandle allocateSlab(final int sizeBytes) {
            if (!isDiscreteGpuAvailable()) {
                return null;
            }
            final GoldLeafOpenClBridge.VramTierSlab slab =
                GoldLeafOpenClBridge.allocVramTierSlab(this.deviceIndex, sizeBytes);
            if (slab == null) {
                return null;
            }
            return new VramSlabHandle() {
                @Override
                public int sizeBytes() {
                    return slab.sizeBytes();
                }

                @Override
                public boolean writeSlice(
                    final int vramOffset,
                    final ByteBuffer srcDirectBuf,
                    final int srcOffset,
                    final int length
                ) {
                    return slab.writeSlice(vramOffset, srcDirectBuf, srcOffset, length);
                }

                @Override
                public boolean readSlice(
                    final int vramOffset,
                    final ByteBuffer dstDirectBuf,
                    final int dstOffset,
                    final int length
                ) {
                    return slab.readSlice(vramOffset, dstDirectBuf, dstOffset, length);
                }

                @Override
                public void close() {
                    slab.close();
                }
            };
        }
    }

    private static final ThreadLocal<@Nullable ByteBuffer> STAGING_BUF = new ThreadLocal<>();

    /**
     * Releases the calling thread's cached direct staging buffer ({@code S-002}).
     */
    public static void clearThreadLocalScratch() {
        STAGING_BUF.remove();
    }

    private static final VramChunkTierCache GLOBAL = new VramChunkTierCache(
        new OpenClVramSlabBackend(0),
        DEFAULT_SLAB_BYTES,
        MAX_ENTRY_BYTES,
        -1
    );

    public static VramChunkTierCache global() {
        return GLOBAL;
    }

    private final VramSlabBackend backend;
    private final int slabBytes;
    private final int maxEntryBytes;
    private final int configuredMaxMbOverride;

    private final ReentrantLock initAndWriteLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile boolean initialized;
    private volatile SlabSlot @Nullable [] ring;
    private int activeRingIdx;

    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, VramChunkEntry>> indexByWorld =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<FenceKey, WriteFenceState> activeWriteFences = new ConcurrentHashMap<>();
    private final AtomicLong writeTokenSeq = new AtomicLong(1L);

    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong puts = new AtomicLong();
    private final AtomicLong slabRotations = new AtomicLong();
    private final AtomicLong fencedMisses = new AtomicLong();
    private final AtomicLong oversizeSkips = new AtomicLong();
    private final AtomicLong driverErrors = new AtomicLong();

    /**
     * Creates a configurable VRAM chunk tier cache (used by {@link #global()} and deterministic
     * Gate 1 tests).
     *
     * @param configuredMaxMbOverride {@code >= 0} to override {@code GoldLeafConfig}, {@code -1} to
     *                                read {@code storage.vram-chunk-tier-enabled} / {@code max-mb}
     *                                from {@link GoldLeafConfig} (falling back to auto-scale when
     *                                config is absent in unit tests)
     */
    public VramChunkTierCache(
        final VramSlabBackend backend,
        final int slabBytes,
        final int maxEntryBytes,
        final int configuredMaxMbOverride
    ) {
        this.backend = Objects.requireNonNull(backend, "backend");
        if (slabBytes < 4096) {
            throw new IllegalArgumentException("slabBytes must be >= 4096, got " + slabBytes);
        }
        if (maxEntryBytes <= 0 || maxEntryBytes > slabBytes) {
            throw new IllegalArgumentException("maxEntryBytes must be in (0, slabBytes]");
        }
        this.slabBytes = slabBytes;
        this.maxEntryBytes = maxEntryBytes;
        this.configuredMaxMbOverride = configuredMaxMbOverride;
    }

    /**
     * Resolves target VRAM cache budget in bytes for the configured MiB setting and device global
     * memory. Returns {@code 0L} when disabled.
     */
    public static long resolveTargetBudgetBytes(
        final int configuredMb,
        final long deviceGlobalMemBytes,
        final int slabBytes
    ) {
        if (configuredMb == 0 || slabBytes <= 0) {
            return 0L;
        }
        final long target;
        if (configuredMb > 0) {
            final long requested = (long) configuredMb * MIB;
            if (deviceGlobalMemBytes > 0L) {
                final long safeCap = (deviceGlobalMemBytes * 3L) / 4L;
                target = Math.min(requested, safeCap);
            } else {
                target = requested;
            }
        } else {
            // Auto-scale: min(2048 MiB, 25% device global VRAM)
            if (deviceGlobalMemBytes <= 0L) {
                return 0L;
            }
            target = Math.min((long) MAX_AUTO_VRAM_MB * MIB, deviceGlobalMemBytes / 4L);
        }
        final long slabCount = target / slabBytes;
        return slabCount * slabBytes;
    }

    private boolean isEnabledByConfig() {
        if (this.closed.get()) {
            return false;
        }
        if (this.configuredMaxMbOverride == 0) {
            return false;
        }
        if (this.configuredMaxMbOverride > 0) {
            return true;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.storage == null) {
            // Unit tests without a loaded GoldLeafConfig default to enabled if backend is discrete.
            return true;
        }
        return cfg.storage.vramChunkTierEnabled && cfg.storage.vramChunkTierMaxMb != 0;
    }

    private int resolveConfiguredMaxMb() {
        if (this.configuredMaxMbOverride >= 0) {
            return this.configuredMaxMbOverride;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg != null && cfg.storage != null) {
            return cfg.storage.vramChunkTierMaxMb;
        }
        return -1;
    }

    private SlabSlot @Nullable [] ensureRingInitialized() {
        if (this.closed.get() || !isEnabledByConfig()) {
            return null;
        }
        final SlabSlot[] existing = this.ring;
        if (this.initialized) {
            return existing;
        }
        if (!this.backend.isDiscreteGpuAvailable()) {
            return null;
        }
        this.initAndWriteLock.lock();
        try {
            if (this.closed.get()) {
                return null;
            }
            if (this.initialized) {
                return this.ring;
            }
            if (!this.backend.isDiscreteGpuAvailable()) {
                return null;
            }
            final long globalMem = this.backend.deviceGlobalMemBytes();
            final long budgetBytes = resolveTargetBudgetBytes(resolveConfiguredMaxMb(), globalMem, this.slabBytes);
            final int slabCount = (int) Math.min(64L, budgetBytes / this.slabBytes);
            if (slabCount <= 0) {
                this.initialized = true;
                this.ring = null;
                return null;
            }
            final List<SlabSlot> allocated = new ArrayList<>(slabCount);
            for (int i = 0; i < slabCount; i++) {
                final VramSlabHandle handle = this.backend.allocateSlab(this.slabBytes);
                if (handle == null) {
                    break;
                }
                allocated.add(new SlabSlot(handle));
            }
            if (allocated.isEmpty()) {
                this.initialized = true;
                this.ring = null;
                return null;
            }
            final SlabSlot[] built = allocated.toArray(new SlabSlot[0]);
            this.ring = built;
            this.activeRingIdx = 0;
            this.initialized = true;
            LOGGER.info(
                "[GoldLeaf-VRAM] Initialized discrete VRAM L2 chunk cache: {} x {} MiB slabs ({} MiB total, zero host calloc)",
                built.length,
                this.slabBytes / MIB,
                ((long) built.length * this.slabBytes) / MIB
            );
            return built;
        } finally {
            this.initAndWriteLock.unlock();
        }
    }

    public boolean isActive() {
        final SlabSlot[] r = ensureRingInitialized();
        return r != null && r.length > 0 && !this.closed.get();
    }

    public int allocatedSlabCount() {
        final SlabSlot[] r = this.ring;
        return r == null ? 0 : r.length;
    }

    public long allocatedVramBytes() {
        final SlabSlot[] r = this.ring;
        if (r == null) {
            return 0L;
        }
        long total = 0L;
        for (final SlabSlot s : r) {
            total += s.handle.sizeBytes();
        }
        return total;
    }

    /**
     * Opens a per-chunk SSD write fence ({@code DSN-2}, {@code S-001}). While any write fence is
     * active for {@code (worldId, chunkX, chunkZ)}, {@link #tryRead} fails closed to SSD so
     * concurrent readers never observe stale VRAM bytes.
     */
    public long beginWrite(final String worldId, final int chunkX, final int chunkZ) {
        final String wid = normalizeWorldId(worldId);
        final FenceKey fk = new FenceKey(wid, CoordinateUtils.getChunkKey(chunkX, chunkZ));
        this.activeWriteFences.compute(fk, (ignored, state) -> {
            final WriteFenceState target = state != null ? state : new WriteFenceState();
            target.activeWrites++;
            return target;
        });
        return this.writeTokenSeq.getAndIncrement();
    }

    /**
     * Completes a write fence after durable SSD commit. When {@code frame != null && meta != null},
     * uploads the clean durable chunk to VRAM; when either is {@code null} (delete or non-full
     * chunk), evicts any cached VRAM entry ({@code DSN-2}, {@code S-001}, {@code S-004}).
     */
    public void commitWrite(
        final long writeToken,
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final @Nullable RawChunkFrameSnapshot frame,
        final @Nullable LcaDecodedChunkMeta meta
    ) {
        final String wid = normalizeWorldId(worldId);
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final FenceKey fk = new FenceKey(wid, chunkKey);
        try {
            final boolean[] stale = new boolean[1];
            this.activeWriteFences.compute(fk, (ignored, state) -> {
                if (state == null) {
                    return null;
                }
                if (writeToken < state.maxCommittedToken) {
                    stale[0] = true;
                } else {
                    state.maxCommittedToken = writeToken;
                }
                return state;
            });
            if (stale[0]) {
                return;
            }
            if (frame == null || meta == null) {
                removeEntryIfCommitCurrent(wid, chunkKey, fk, writeToken);
                return;
            }
            ensureOffTick("commitWrite");
            final SlabSlot[] slots = ensureRingInitialized();
            if (slots == null) {
                removeEntryIfCommitCurrent(wid, chunkKey, fk, writeToken);
                return;
            }
            final int result = putCleanFrameLocked(slots, wid, chunkKey, frame, meta, fk, writeToken);
            if (result == PUT_FAILED) {
                // Fail closed: never retain a stale prior version if the new durable frame could not be cached.
                removeEntryIfCommitCurrent(wid, chunkKey, fk, writeToken);
            }
        } finally {
            releaseWriteFence(fk);
        }
    }

    /**
     * Aborts a write fence on SSD write failure ({@code DSN-2}, {@code S-001}, {@code S-004}). If
     * {@code ssdUntouched == true}, the last durable VRAM entry is preserved; otherwise the entry
     * is invalidated so readers fail closed to SSD.
     */
    public void abortWrite(
        final long writeToken,
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final boolean ssdUntouched
    ) {
        final String wid = normalizeWorldId(worldId);
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final FenceKey fk = new FenceKey(wid, chunkKey);
        try {
            if (!ssdUntouched) {
                removeEntry(wid, chunkKey);
            }
        } finally {
            releaseWriteFence(fk);
        }
    }

    /**
     * Populates VRAM with a clean SSD-durable chunk frame (e.g., warming VRAM on an SSD read hit).
     * Skips cleanly if a write fence is currently active for the chunk ({@code S-001}, {@code S-005}).
     */
    public boolean putCleanFrame(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final RawChunkFrameSnapshot frame,
        final LcaDecodedChunkMeta meta
    ) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(meta, "meta");
        ensureOffTick("putCleanFrame");
        if (this.closed.get()) {
            return false;
        }
        final String wid = normalizeWorldId(worldId);
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final FenceKey fk = new FenceKey(wid, chunkKey);
        if (isWriteFenced(fk)) {
            return false;
        }
        final SlabSlot[] slots = ensureRingInitialized();
        if (slots == null) {
            return false;
        }
        // Re-check write fence after slab init to avoid publishing an older read over a newer write.
        if (isWriteFenced(fk)) {
            return false;
        }
        return putCleanFrameLocked(slots, wid, chunkKey, frame, meta, fk, -1L) == PUT_STORED;
    }

    /**
     * Attempts an off-tick VRAM L2 cache hit for {@code (worldId, chunkX, chunkZ)}. Returns
     * {@code null} (fail-closed to SSD) on miss, active write fence, concurrent slab wrap, or
     * OpenCL driver error ({@code S-001}, {@code S-004}, {@code S-005}).
     */
    public @Nullable VramCachedChunk tryRead(final String worldId, final int chunkX, final int chunkZ) {
        ensureOffTick("tryRead");
        if (this.closed.get()) {
            return null;
        }
        final SlabSlot[] slots = this.ring;
        if (slots == null || slots.length == 0) {
            return null;
        }
        final String wid = normalizeWorldId(worldId);
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final FenceKey fk = new FenceKey(wid, chunkKey);
        if (isWriteFenced(fk)) {
            this.fencedMisses.incrementAndGet();
            return null;
        }
        final ConcurrentHashMap<Long, VramChunkEntry> worldMap = this.indexByWorld.get(wid);
        if (worldMap == null) {
            this.misses.incrementAndGet();
            return null;
        }
        final VramChunkEntry entry = worldMap.get(chunkKey);
        if (entry == null || entry.slabIdx < 0 || entry.slabIdx >= slots.length) {
            this.misses.incrementAndGet();
            return null;
        }
        final SlabSlot slot = slots[entry.slabIdx];
        if (slot.generation.get() != entry.slabGen) {
            worldMap.remove(chunkKey, entry);
            this.misses.incrementAndGet();
            return null;
        }
        if (slot.wrapping) {
            this.misses.incrementAndGet();
            return null;
        }
        final int totalLen = entry.frameLen + entry.metaLen;
        if (totalLen <= 0 || totalLen > this.maxEntryBytes) {
            worldMap.remove(chunkKey, entry);
            this.misses.incrementAndGet();
            return null;
        }

        slot.inFlightReads.incrementAndGet();
        try {
            if (this.closed.get() || slot.wrapping || slot.generation.get() != entry.slabGen || isWriteFenced(fk)) {
                this.misses.incrementAndGet();
                return null;
            }
            final ByteBuffer staging = acquireStagingBuffer(totalLen);
            if (!slot.handle.readSlice(entry.vramOffset, staging, 0, totalLen)) {
                this.driverErrors.incrementAndGet();
                worldMap.remove(chunkKey, entry);
                LOGGER.warn(
                    "[GoldLeaf-VRAM S-004] OpenCL readSlice failed for {} ({}, {}); failing closed to SSD",
                    wid, chunkX, chunkZ
                );
                return null;
            }
            // Validate generation & write fence post-DMA to guarantee zero torn or stale reads.
            if (this.closed.get() || slot.generation.get() != entry.slabGen || isWriteFenced(fk)) {
                this.misses.incrementAndGet();
                return null;
            }
            final byte[] chunkFrame = new byte[entry.frameLen];
            staging.position(0);
            staging.get(chunkFrame, 0, entry.frameLen);
            final byte[] metaBytes = new byte[entry.metaLen];
            staging.get(metaBytes, 0, entry.metaLen);
            final LcaDecodedChunkMeta meta = decodeMeta(metaBytes);
            final RawChunkFrameSnapshot frame = new RawChunkFrameSnapshot(
                chunkFrame,
                entry.dataVersion,
                entry.minSectionY,
                entry.sectionCount,
                entry.residualNbtRelOffset,
                entry.sharedDictIdToRuntimeId,
                entry.formatVersion
            );
            this.hits.incrementAndGet();
            return new VramCachedChunk(frame, meta);
        } catch (final IOException | RuntimeException ex) {
            this.driverErrors.incrementAndGet();
            worldMap.remove(chunkKey, entry);
            LOGGER.warn(
                "[GoldLeaf-VRAM S-004] Failed to decode VRAM chunk entry for {} ({}, {}); failing closed to SSD",
                wid, chunkX, chunkZ, ex
            );
            return null;
        } finally {
            slot.inFlightReads.decrementAndGet();
        }
    }

    public void invalidate(final String worldId, final int chunkX, final int chunkZ) {
        removeEntry(normalizeWorldId(worldId), CoordinateUtils.getChunkKey(chunkX, chunkZ));
    }

    public void invalidateWorld(final String worldId) {
        final String wid = normalizeWorldId(worldId);
        this.indexByWorld.remove(wid);
    }

    public long hits() {
        return this.hits.get();
    }

    public long misses() {
        return this.misses.get();
    }

    public long puts() {
        return this.puts.get();
    }

    public long slabRotations() {
        return this.slabRotations.get();
    }

    public long fencedMisses() {
        return this.fencedMisses.get();
    }

    public long oversizeSkips() {
        return this.oversizeSkips.get();
    }

    public long driverErrors() {
        return this.driverErrors.get();
    }

    public int cachedEntryCount() {
        int total = 0;
        for (final ConcurrentHashMap<Long, VramChunkEntry> map : this.indexByWorld.values()) {
            total += map.size();
        }
        return total;
    }

    public int activeWriteFenceCount() {
        return this.activeWriteFences.size();
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        this.indexByWorld.clear();
        this.activeWriteFences.clear();
        this.initAndWriteLock.lock();
        try {
            final SlabSlot[] slots = this.ring;
            this.ring = null;
            if (slots != null) {
                for (final SlabSlot slot : slots) {
                    slot.wrapping = true;
                    slot.generation.incrementAndGet();
                    final long deadline = System.nanoTime() + SLAB_WRAP_DRAIN_NANOS;
                    while (slot.inFlightReads.get() > 0 && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                    slot.residentEntries.clear();
                    slot.handle.close();
                }
            }
        } finally {
            this.initAndWriteLock.unlock();
        }
    }

    private int putCleanFrameLocked(
        final SlabSlot[] slots,
        final String worldId,
        final long chunkKey,
        final RawChunkFrameSnapshot frame,
        final LcaDecodedChunkMeta meta,
        final FenceKey fk,
        final long commitToken
    ) {
        final byte[] chunkFrame = frame.chunkFrame();
        final byte[] metaBytes;
        try {
            metaBytes = encodeMeta(meta);
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-VRAM S-004] Failed to encode chunk meta for VRAM tier", ex);
            return PUT_FAILED;
        }
        final int frameLen = chunkFrame.length;
        final int metaLen = metaBytes.length;
        final int totalLen = frameLen + metaLen;
        if (totalLen <= 0 || totalLen > this.maxEntryBytes) {
            this.oversizeSkips.incrementAndGet();
            return PUT_FAILED;
        }
        final int alignedLen = (totalLen + 15) & ~15;

        final ByteBuffer staging = acquireStagingBuffer(totalLen);
        staging.position(0);
        staging.put(chunkFrame, 0, frameLen);
        staging.put(metaBytes, 0, metaLen);

        this.initAndWriteLock.lock();
        try {
            if (this.closed.get() || this.ring != slots) {
                return PUT_FAILED;
            }
            if (commitToken >= 0L) {
                if (isStaleCommitToken(fk, commitToken)) {
                    return PUT_STALE_SKIPPED;
                }
            } else if (isWriteFenced(fk)) {
                return PUT_FAILED;
            }
            SlabSlot slot = slots[this.activeRingIdx];
            if (alignedLen > slot.handle.sizeBytes()) {
                this.oversizeSkips.incrementAndGet();
                return PUT_FAILED;
            }
            if (slot.writeCursor > slot.handle.sizeBytes() - alignedLen) {
                final int nextIdx = (this.activeRingIdx + 1) % slots.length;
                final SlabSlot nextSlot = slots[nextIdx];
                // Block new readers before draining active ones; roll back without bumping generation on timeout.
                nextSlot.wrapping = true;
                final long deadline = System.nanoTime() + SLAB_WRAP_DRAIN_NANOS;
                while (nextSlot.inFlightReads.get() > 0 && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                if (nextSlot.inFlightReads.get() > 0) {
                    nextSlot.wrapping = false;
                    return PUT_FAILED;
                }
                nextSlot.generation.incrementAndGet();
                pruneSlabEntriesLocked(nextSlot);
                nextSlot.writeCursor = 0;
                nextSlot.wrapping = false;
                this.activeRingIdx = nextIdx;
                this.slabRotations.incrementAndGet();
                slot = nextSlot;
            }
            final int writeOffset = slot.writeCursor;
            final long slabGen = slot.generation.get();
            if (!slot.handle.writeSlice(writeOffset, staging, 0, totalLen)) {
                this.driverErrors.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-VRAM S-004] OpenCL writeSlice failed on slab {} offset {} len={}",
                    this.activeRingIdx, writeOffset, totalLen
                );
                return PUT_FAILED;
            }
            slot.writeCursor = writeOffset + alignedLen;
            final VramChunkEntry entry = new VramChunkEntry(
                this.activeRingIdx,
                slabGen,
                writeOffset,
                frameLen,
                metaLen,
                frame.dataVersion(),
                frame.minSectionY(),
                frame.sectionCount(),
                frame.residualNbtRelOffset(),
                frame.formatVersion(),
                frame.dictIdToRuntimeId()
            );
            this.indexByWorld
                .computeIfAbsent(worldId, ignored -> new ConcurrentHashMap<>())
                .put(chunkKey, entry);
            slot.residentEntries.add(new SlabEntryRef(worldId, chunkKey, entry));
            this.puts.incrementAndGet();
            return PUT_STORED;
        } finally {
            this.initAndWriteLock.unlock();
        }
    }

    private void pruneSlabEntriesLocked(final SlabSlot slot) {
        final ArrayList<SlabEntryRef> entries = slot.residentEntries;
        for (int i = 0, n = entries.size(); i < n; i++) {
            final SlabEntryRef ref = entries.get(i);
            final ConcurrentHashMap<Long, VramChunkEntry> worldMap = this.indexByWorld.get(ref.worldId());
            if (worldMap != null) {
                worldMap.remove(ref.chunkKey(), ref.entry());
            }
        }
        entries.clear();
    }

    private void removeEntryIfCommitCurrent(
        final String worldId,
        final long chunkKey,
        final FenceKey fk,
        final long writeToken
    ) {
        this.initAndWriteLock.lock();
        try {
            if (!isStaleCommitToken(fk, writeToken)) {
                removeEntry(worldId, chunkKey);
            }
        } finally {
            this.initAndWriteLock.unlock();
        }
    }

    private boolean isStaleCommitToken(final FenceKey fk, final long writeToken) {
        final WriteFenceState state = this.activeWriteFences.get(fk);
        return state != null && writeToken < state.maxCommittedToken;
    }

    private void removeEntry(final String worldId, final long chunkKey) {
        final ConcurrentHashMap<Long, VramChunkEntry> worldMap = this.indexByWorld.get(worldId);
        if (worldMap != null) {
            worldMap.remove(chunkKey);
        }
    }

    private boolean isWriteFenced(final FenceKey fk) {
        final WriteFenceState state = this.activeWriteFences.get(fk);
        return state != null && state.activeWrites > 0;
    }

    private void releaseWriteFence(final FenceKey fk) {
        this.activeWriteFences.computeIfPresent(fk, (ignored, state) ->
            --state.activeWrites <= 0 ? null : state
        );
    }

    private static String normalizeWorldId(final @Nullable String worldId) {
        return (worldId == null || worldId.isEmpty()) ? "minecraft:overworld" : worldId;
    }

    private static void ensureOffTick(final String op) {
        if (TickThread.isTickThread()) {
            throw new IllegalStateException(
                "VramChunkTierCache." + op + " must not run on a Folia TickThread (S-005)"
            );
        }
    }

    private ByteBuffer acquireStagingBuffer(final int requiredBytes) {
        ByteBuffer buf = STAGING_BUF.get();
        if (buf == null || buf.capacity() < requiredBytes) {
            final int cap = Math.min(this.maxEntryBytes, Math.max(INITIAL_STAGING_BYTES, Integer.highestOneBit(requiredBytes - 1) << 1));
            buf = ByteBuffer.allocateDirect(Math.max(requiredBytes, cap)).order(ByteOrder.LITTLE_ENDIAN);
            STAGING_BUF.set(buf);
        }
        buf.clear();
        return buf;
    }

    static byte[] encodeMeta(final LcaDecodedChunkMeta meta) throws IOException {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(2048);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(META_CODEC_MAGIC);
            out.writeInt(meta.dataVersion());
            out.writeInt(meta.chunkX());
            out.writeInt(meta.chunkZ());
            out.writeInt(meta.minSectionY());
            writeNullableString(out, meta.statusName());
            out.writeLong(meta.lastUpdateTick());
            out.writeLong(meta.inhabitedTimeTicks());
            out.writeInt(meta.bpFlags());
            out.writeInt(meta.postProcessingCount());
            out.writeInt(meta.starlightLightVersion());

            final List<String> biomeKeys = meta.biomeKeys();
            out.writeInt(biomeKeys.size());
            for (final String key : biomeKeys) {
                writeNullableString(out, key);
            }

            final int[] hmCodes = meta.heightmapCodes();
            out.writeInt(hmCodes.length);
            for (final int code : hmCodes) {
                out.writeInt(code);
            }

            final String[] customNames = meta.customHeightmapNames();
            out.writeInt(customNames.length);
            for (final String name : customNames) {
                writeNullableString(out, name);
            }

            final long[][] hmLongs = meta.heightmapLongs();
            out.writeInt(hmLongs.length);
            for (final long[] arr : hmLongs) {
                writeNullableLongArray(out, arr);
            }

            final LcaDecodedChunkMeta.DecodedSectionMeta[] sections = meta.sections();
            out.writeInt(sections.length);
            for (final LcaDecodedChunkMeta.DecodedSectionMeta sec : sections) {
                if (sec == null) {
                    out.writeBoolean(false);
                    continue;
                }
                out.writeBoolean(true);
                out.writeInt(sec.sectionY());
                writeNullableIntArray(out, sec.biomeGlobalDictIds());
                writeNullableLongArray(out, sec.biomePackedLongs());
                out.writeByte(sec.skyLightKind());
                writeNullableByteArray(out, sec.skyLightBytes());
                out.writeInt(sec.skyLightStarlightState());
                out.writeByte(sec.blockLightKind());
                writeNullableByteArray(out, sec.blockLightBytes());
                out.writeInt(sec.blockLightStarlightState());
            }

            writeNullableByteArray(out, meta.residualNbtBytes());
            writeNullableColumnarTicks(out, meta.blockTicks());
            writeNullableColumnarTicks(out, meta.fluidTicks());

            final short[][] sparsePp = meta.sparsePostProcessing();
            if (sparsePp == null) {
                out.writeInt(-1);
            } else {
                out.writeInt(sparsePp.length);
                for (final short[] arr : sparsePp) {
                    if (arr == null) {
                        out.writeInt(-1);
                    } else {
                        out.writeInt(arr.length);
                        for (final short v : arr) {
                            out.writeShort(v);
                        }
                    }
                }
            }

            writeNullableByteArray(out, meta.dictStructuresPayload());
            writeNullableByteArray(out, meta.columnarBlockEntitiesPayload());
        }
        return baos.toByteArray();
    }

    static LcaDecodedChunkMeta decodeMeta(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final int magic = in.readInt();
            if (magic != META_CODEC_MAGIC) {
                throw new IOException("Invalid VRAM chunk meta magic: 0x" + Integer.toHexString(magic));
            }
            final int dataVersion = in.readInt();
            final int chunkX = in.readInt();
            final int chunkZ = in.readInt();
            final int minSectionY = in.readInt();
            final String statusName = readNullableString(in);
            final long lastUpdateTick = in.readLong();
            final long inhabitedTimeTicks = in.readLong();
            final int bpFlags = in.readInt();
            final int postProcessingCount = in.readInt();
            final int starlightLightVersion = in.readInt();

            final int biomeCount = in.readInt();
            final List<String> biomeKeys = new ArrayList<>(biomeCount);
            for (int i = 0; i < biomeCount; i++) {
                biomeKeys.add(readNullableString(in));
            }

            final int hmCodeLen = in.readInt();
            final int[] hmCodes = new int[hmCodeLen];
            for (int i = 0; i < hmCodeLen; i++) {
                hmCodes[i] = in.readInt();
            }

            final int customNameLen = in.readInt();
            final String[] customNames = new String[customNameLen];
            for (int i = 0; i < customNameLen; i++) {
                customNames[i] = readNullableString(in);
            }

            final int hmLongCount = in.readInt();
            final long[][] hmLongs = new long[hmLongCount][];
            for (int i = 0; i < hmLongCount; i++) {
                hmLongs[i] = readNullableLongArray(in);
            }

            final int secCount = in.readInt();
            final LcaDecodedChunkMeta.DecodedSectionMeta[] sections =
                new LcaDecodedChunkMeta.DecodedSectionMeta[secCount];
            for (int i = 0; i < secCount; i++) {
                if (!in.readBoolean()) {
                    continue;
                }
                final int sectionY = in.readInt();
                final int[] biomeDictIds = readNullableIntArray(in);
                final long[] biomePacked = readNullableLongArray(in);
                final byte skyKind = in.readByte();
                final byte[] skyBytes = readNullableByteArray(in);
                final int skyState = in.readInt();
                final byte blkKind = in.readByte();
                final byte[] blkBytes = readNullableByteArray(in);
                final int blkState = in.readInt();
                sections[i] = new LcaDecodedChunkMeta.DecodedSectionMeta(
                    sectionY, biomeDictIds, biomePacked,
                    skyKind, skyBytes, skyState,
                    blkKind, blkBytes, blkState
                );
            }

            final byte[] residualNbtBytes = readNullableByteArray(in);
            final LcaDecodedChunkMeta.ColumnarTicks blockTicks = readNullableColumnarTicks(in);
            final LcaDecodedChunkMeta.ColumnarTicks fluidTicks = readNullableColumnarTicks(in);

            final int sparsePpLen = in.readInt();
            final short[][] sparsePp;
            if (sparsePpLen < 0) {
                sparsePp = null;
            } else {
                sparsePp = new short[sparsePpLen][];
                for (int i = 0; i < sparsePpLen; i++) {
                    final int arrLen = in.readInt();
                    if (arrLen >= 0) {
                        final short[] arr = new short[arrLen];
                        for (int j = 0; j < arrLen; j++) {
                            arr[j] = in.readShort();
                        }
                        sparsePp[i] = arr;
                    }
                }
            }

            final byte[] dictStructures = readNullableByteArray(in);
            final byte[] columnarBes = readNullableByteArray(in);
            return new LcaDecodedChunkMeta(
                dataVersion,
                chunkX,
                chunkZ,
                minSectionY,
                statusName,
                lastUpdateTick,
                inhabitedTimeTicks,
                bpFlags,
                postProcessingCount,
                starlightLightVersion,
                biomeKeys,
                hmCodes,
                customNames,
                hmLongs,
                sections,
                residualNbtBytes,
                blockTicks,
                fluidTicks,
                sparsePp,
                dictStructures,
                columnarBes
            );
        }
    }

    private static void writeNullableString(final DataOutputStream out, final @Nullable String s) throws IOException {
        if (s == null) {
            out.writeInt(-1);
            return;
        }
        final byte[] utf = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf.length);
        out.write(utf);
    }

    private static @Nullable String readNullableString(final DataInputStream in) throws IOException {
        final int len = in.readInt();
        if (len < 0) {
            return null;
        }
        final byte[] utf = new byte[len];
        in.readFully(utf);
        return new String(utf, StandardCharsets.UTF_8);
    }

    private static void writeNullableByteArray(final DataOutputStream out, final byte @Nullable [] arr)
        throws IOException {
        if (arr == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(arr.length);
        out.write(arr);
    }

    private static byte @Nullable [] readNullableByteArray(final DataInputStream in) throws IOException {
        final int len = in.readInt();
        if (len < 0) {
            return null;
        }
        final byte[] arr = new byte[len];
        in.readFully(arr);
        return arr;
    }

    private static void writeNullableIntArray(final DataOutputStream out, final int @Nullable [] arr)
        throws IOException {
        if (arr == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(arr.length);
        for (final int v : arr) {
            out.writeInt(v);
        }
    }

    private static int @Nullable [] readNullableIntArray(final DataInputStream in) throws IOException {
        final int len = in.readInt();
        if (len < 0) {
            return null;
        }
        final int[] arr = new int[len];
        for (int i = 0; i < len; i++) {
            arr[i] = in.readInt();
        }
        return arr;
    }

    private static void writeNullableLongArray(final DataOutputStream out, final long @Nullable [] arr)
        throws IOException {
        if (arr == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(arr.length);
        for (final long v : arr) {
            out.writeLong(v);
        }
    }

    private static long @Nullable [] readNullableLongArray(final DataInputStream in) throws IOException {
        final int len = in.readInt();
        if (len < 0) {
            return null;
        }
        final long[] arr = new long[len];
        for (int i = 0; i < len; i++) {
            arr[i] = in.readLong();
        }
        return arr;
    }

    private static void writeNullableColumnarTicks(
        final DataOutputStream out,
        final LcaDecodedChunkMeta.@Nullable ColumnarTicks ticks
    ) throws IOException {
        if (ticks == null) {
            out.writeBoolean(false);
            return;
        }
        out.writeBoolean(true);
        final String[] ids = ticks.uniqueIds();
        out.writeInt(ids.length);
        for (final String id : ids) {
            writeNullableString(out, id);
        }
        writeNullableIntArray(out, ticks.idOrds());
        writeNullableIntArray(out, ticks.xs());
        writeNullableIntArray(out, ticks.ys());
        writeNullableIntArray(out, ticks.zs());
        writeNullableIntArray(out, ticks.ts());
        writeNullableIntArray(out, ticks.ps());
    }

    private static LcaDecodedChunkMeta.@Nullable ColumnarTicks readNullableColumnarTicks(final DataInputStream in)
        throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        final int idLen = in.readInt();
        final String[] ids = new String[idLen];
        for (int i = 0; i < idLen; i++) {
            ids[i] = readNullableString(in);
        }
        final int[] idOrds = readNullableIntArray(in);
        final int[] xs = readNullableIntArray(in);
        final int[] ys = readNullableIntArray(in);
        final int[] zs = readNullableIntArray(in);
        final int[] ts = readNullableIntArray(in);
        final int[] ps = readNullableIntArray(in);
        return new LcaDecodedChunkMeta.ColumnarTicks(ids, idOrds, xs, ys, zs, ts, ps);
    }
}
