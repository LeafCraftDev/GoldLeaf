package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Epoch-keyed off-tick compressed wire-slice cache for multi-viewer chunk fan-out
 * ({@code goldleaf-ADR-031}, {@code quicksilver-ADR-001}, {@code S-001}, {@code S-002},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Keyed strictly by {@link SliceKey} {@code (worldId, chunkX, chunkZ, contentEpochHash)} so any
 * block, fluid, or biome mutation bumps the chunk's content hash and cleanly misses without stale
 * RYOW reads. Stores immutable section wire bytes alongside an optional pooled, ref-counted zlib
 * {@link ByteBuf} slice compressed via native {@code libdeflate} ({@link GoldLeafNativeBridge})
 * with automatic fail-closed fallback to JDK {@link Deflater}.</p>
 */
public final class CompressedWireSliceCache implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(CompressedWireSliceCache.class);
    private static final CompressedWireSliceCache GLOBAL = new CompressedWireSliceCache();

    public record SliceKey(String worldId, int chunkX, int chunkZ, long contentEpochHash) {
        public SliceKey {
            Objects.requireNonNull(worldId, "worldId");
        }

        public CoordKey coord() {
            return new CoordKey(this.worldId, this.chunkX, this.chunkZ);
        }
    }

    public record CoordKey(String worldId, int chunkX, int chunkZ) {
        public CoordKey {
            Objects.requireNonNull(worldId, "worldId");
        }
    }

    private static final class CacheEntry {
        final SliceKey key;
        volatile byte @Nullable [] encodedSections;
        final @Nullable ByteBuf uncompressedDirect;
        final @Nullable ByteBuf compressedZlib;
        final long accountedBytes;
        final AtomicBoolean released = new AtomicBoolean(false);
        @Nullable CacheEntry fifoPrev;
        @Nullable CacheEntry fifoNext;
        boolean inFifo;

        CacheEntry(
            final SliceKey key,
            final byte @Nullable [] encodedSections,
            final @Nullable ByteBuf uncompressedDirect,
            final @Nullable ByteBuf compressedZlib
        ) {
            this.key = key;
            this.encodedSections = encodedSections;
            this.uncompressedDirect = uncompressedDirect;
            this.compressedZlib = compressedZlib;
            final long rawBytes = encodedSections != null
                ? encodedSections.length
                : (uncompressedDirect != null ? uncompressedDirect.readableBytes() : 0L);
            final long compBytes = compressedZlib != null ? compressedZlib.readableBytes() : 0L;
            this.accountedBytes = rawBytes + compBytes;
        }

        synchronized byte @Nullable [] materializeEncodedSections() {
            byte[] cached = this.encodedSections;
            if (cached != null) {
                return cached;
            }
            if (this.released.get() || this.uncompressedDirect == null || this.uncompressedDirect.refCnt() <= 0) {
                return null;
            }
            final int len = this.uncompressedDirect.readableBytes();
            cached = new byte[len];
            this.uncompressedDirect.getBytes(this.uncompressedDirect.readerIndex(), cached);
            this.encodedSections = cached;
            return cached;
        }

        synchronized @Nullable ByteBuf retainUncompressedSlice() {
            if (this.released.get() || this.uncompressedDirect == null || this.uncompressedDirect.refCnt() <= 0) {
                return null;
            }
            return this.uncompressedDirect.retainedSlice();
        }

        synchronized @Nullable ByteBuf retainCompressedSlice() {
            if (this.released.get() || this.compressedZlib == null || this.compressedZlib.refCnt() <= 0) {
                return null;
            }
            return this.compressedZlib.retainedSlice();
        }

        synchronized boolean releaseOnce() {
            if (!this.released.compareAndSet(false, true)) {
                return false;
            }
            if (this.uncompressedDirect != null) {
                ReferenceCountUtil.safeRelease(this.uncompressedDirect);
            }
            if (this.compressedZlib != null) {
                ReferenceCountUtil.safeRelease(this.compressedZlib);
            }
            return true;
        }
    }

    private final ByteBufAllocator allocator;
    private final int maxEntriesOverride;
    private final long maxBytesOverride;
    private final int deflateLevelOverride;
    private final Boolean nativeDeflateOverride;

    private final ConcurrentHashMap<SliceKey, CacheEntry> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CoordKey, SliceKey> latestByCoord = new ConcurrentHashMap<>();
    private final ReentrantLock evictionLock = new ReentrantLock();
    private @Nullable CacheEntry fifoHead;
    private @Nullable CacheEntry fifoTail;
    private int fifoSize;

    private final AtomicLong liveBytes = new AtomicLong();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();
    private final AtomicLong invalidations = new AtomicLong();
    private final AtomicLong ownedBufAcquires = new AtomicLong();
    private final AtomicLong ownedBufReleases = new AtomicLong();
    private final AtomicLong nativeDeflateCalls = new AtomicLong();
    private final AtomicLong jdkDeflateFallbacks = new AtomicLong();
    private final AtomicBoolean warnedNativeFallback = new AtomicBoolean();

    public CompressedWireSliceCache() {
        this(PooledByteBufAllocator.DEFAULT, -1, -1L, -1, null);
    }

    public CompressedWireSliceCache(
        final ByteBufAllocator allocator,
        final int maxEntries,
        final long maxBytes,
        final int deflateLevel,
        final @Nullable Boolean nativeDeflateEnabled
    ) {
        this.allocator = Objects.requireNonNull(allocator, "allocator");
        this.maxEntriesOverride = maxEntries;
        this.maxBytesOverride = maxBytes;
        this.deflateLevelOverride = deflateLevel;
        this.nativeDeflateOverride = nativeDeflateEnabled;
    }

    public static CompressedWireSliceCache global() {
        return GLOBAL;
    }

    private int maxEntries() {
        if (this.maxEntriesOverride > 0) {
            return this.maxEntriesOverride;
        }
        return GoldLeafConfig.get().network.wireSliceCacheMaxEntries;
    }

    private long maxBytes() {
        if (this.maxBytesOverride > 0L) {
            return this.maxBytesOverride;
        }
        return GoldLeafConfig.get().network.wireSliceCacheMaxBytes;
    }

    private int deflateLevel() {
        if (this.deflateLevelOverride > 0) {
            return this.deflateLevelOverride;
        }
        return GoldLeafConfig.get().network.wireSliceDeflateLevel;
    }

    private boolean nativeDeflateEnabled() {
        if (this.nativeDeflateOverride != null) {
            return this.nativeDeflateOverride;
        }
        return GoldLeafConfig.get().network.wireSliceNativeDeflateEnabled;
    }

    /**
     * Looks up cached immutable encoded chunk section bytes for an exact epoch key.
     * Safe to invoke from the owning Folia region tick thread ({@code F-001}, {@code S-005}).
     */
    public byte @Nullable [] getEncodedSections(final SliceKey key) {
        Objects.requireNonNull(key, "key");
        final CacheEntry entry = this.entries.get(key);
        if (entry == null) {
            this.misses.incrementAndGet();
            return null;
        }
        final byte[] bytes = entry.materializeEncodedSections();
        if (bytes == null) {
            this.misses.incrementAndGet();
            return null;
        }
        this.hits.incrementAndGet();
        return bytes;
    }

    /**
     * Acquires a retained read-only slice of the pooled direct uncompressed section wire
     * {@link ByteBuf} for {@code key} ({@code goldleaf-ADR-045} ZCR-06). Callers MUST release
     * the returned {@link ByteBuf} in {@code finally} ({@code S-002}).
     */
    public @Nullable ByteBuf acquireUncompressedSlice(final SliceKey key) {
        Objects.requireNonNull(key, "key");
        final CacheEntry entry = this.entries.get(key);
        if (entry == null || entry.uncompressedDirect == null) {
            this.misses.incrementAndGet();
            return null;
        }
        final ByteBuf retained = entry.retainUncompressedSlice();
        if (retained == null) {
            this.misses.incrementAndGet();
            return null;
        }
        this.hits.incrementAndGet();
        return retained;
    }

    /**
     * Acquires a retained read-only slice of the pooled compressed zlib {@link ByteBuf} for
     * {@code key}. Callers MUST release the returned {@link ByteBuf} in {@code finally} ({@code S-002}).
     */
    public @Nullable ByteBuf acquireCompressedSlice(final SliceKey key) {
        Objects.requireNonNull(key, "key");
        final CacheEntry entry = this.entries.get(key);
        if (entry == null || entry.compressedZlib == null) {
            this.misses.incrementAndGet();
            return null;
        }
        final ByteBuf retained = entry.retainCompressedSlice();
        if (retained == null) {
            this.misses.incrementAndGet();
            return null;
        }
        this.hits.incrementAndGet();
        return retained;
    }

    /**
     * Stores an off-tick encoded chunk section buffer (and optionally pre-compresses its shared
     * zlib wire slice via {@code libdeflate} FFM with JDK {@link Deflater} fallback).
     */
    public void putEncodedSections(
        final SliceKey key,
        final byte[] encodedSections,
        final boolean compressSlice
    ) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(encodedSections, "encodedSections");
        final long byteBudget = this.maxBytes();
        if (encodedSections.length > byteBudget) {
            return;
        }
        if (this.entries.containsKey(key)) {
            return;
        }

        ByteBuf compressedBuf = null;
        if (compressSlice) {
            final byte[] compressed = this.compressZlib(encodedSections, this.deflateLevel(), this.nativeDeflateEnabled());
            compressedBuf = this.allocator.buffer(compressed.length);
            try {
                compressedBuf.writeBytes(compressed);
                this.ownedBufAcquires.incrementAndGet();
            } catch (final Throwable err) {
                ReferenceCountUtil.safeRelease(compressedBuf);
                throw err;
            }
        }

        final CacheEntry candidate = new CacheEntry(key, encodedSections, null, compressedBuf);
        this.installCandidate(key, candidate);
    }

    /**
     * Stores a direct off-heap encoded chunk section {@link ByteBuf} (retaining a slice for cache
     * ownership) and optionally pre-compresses its shared zlib slice direct-to-direct via
     * {@link GoldLeafNativeBridge#deflateCompressDirect} with zero intermediate heap copies
     * ({@code goldleaf-ADR-045} ZCR-06, {@code S-002}, {@code S-004}).
     */
    public void putEncodedSectionsDirect(
        final SliceKey key,
        final ByteBuf encodedDirect,
        final boolean compressSlice
    ) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(encodedDirect, "encodedDirect");
        final int rawLen = encodedDirect.readableBytes();
        final long byteBudget = this.maxBytes();
        if (rawLen > byteBudget) {
            return;
        }
        if (this.entries.containsKey(key)) {
            return;
        }

        final ByteBuf ownedRaw = encodedDirect.retainedSlice();
        this.ownedBufAcquires.incrementAndGet();
        ByteBuf compressedBuf = null;
        try {
            if (compressSlice) {
                compressedBuf = this.compressZlibDirect(ownedRaw, this.deflateLevel(), this.nativeDeflateEnabled());
                this.ownedBufAcquires.incrementAndGet();
            }
        } catch (final Throwable err) {
            ReferenceCountUtil.safeRelease(ownedRaw);
            this.ownedBufReleases.incrementAndGet();
            if (compressedBuf != null) {
                ReferenceCountUtil.safeRelease(compressedBuf);
                this.ownedBufReleases.incrementAndGet();
            }
            throw err;
        }

        final CacheEntry candidate = new CacheEntry(key, null, ownedRaw, compressedBuf);
        this.installCandidate(key, candidate);
    }

    /**
     * Invalidates a specific epoch entry and deterministically releases its pooled {@link ByteBuf}
     * ({@code S-002}).
     */
    public boolean invalidate(final SliceKey key) {
        Objects.requireNonNull(key, "key");
        final CacheEntry removed;
        this.evictionLock.lock();
        try {
            removed = this.entries.remove(key);
            this.latestByCoord.remove(key.coord(), key);
            if (removed != null) {
                this.unlinkFifoLocked(removed);
                this.liveBytes.addAndGet(-removed.accountedBytes);
                this.invalidations.incrementAndGet();
            }
        } finally {
            this.evictionLock.unlock();
        }
        if (removed != null) {
            this.releaseEntry(removed, false);
            return true;
        }
        return false;
    }

    /**
     * Invalidates the latest cached entry for chunk coordinates {@code (worldId, chunkX, chunkZ)}.
     */
    public boolean invalidateCoord(final String worldId, final int chunkX, final int chunkZ) {
        Objects.requireNonNull(worldId, "worldId");
        final CoordKey coord = new CoordKey(worldId, chunkX, chunkZ);
        final CacheEntry removed;
        this.evictionLock.lock();
        try {
            final SliceKey latest = this.latestByCoord.remove(coord);
            if (latest == null) {
                return false;
            }
            removed = this.entries.remove(latest);
            if (removed != null) {
                this.unlinkFifoLocked(removed);
                this.liveBytes.addAndGet(-removed.accountedBytes);
                this.invalidations.incrementAndGet();
            }
        } finally {
            this.evictionLock.unlock();
        }
        if (removed != null) {
            this.releaseEntry(removed, false);
            return true;
        }
        return false;
    }

    /**
     * Compresses raw bytes into RFC 1950 zlib bytes using native {@code libdeflate} FFM when
     * enabled and available, automatically falling back to JDK {@link Deflater} ({@code S-004}).
     */
    public byte[] compressZlib(final byte[] raw, final int level, final boolean allowNative) {
        Objects.requireNonNull(raw, "raw");
        final int clampedLevel = Math.max(1, Math.min(12, level));
        if (allowNative && GoldLeafNativeBridge.isDeflateAvailable()) {
            final int bound = GoldLeafNativeBridge.deflateCompressBound(raw.length, clampedLevel);
            if (bound > 0) {
                final byte[] out = new byte[bound];
                final int rc = GoldLeafNativeBridge.deflateCompress(
                    raw, 0, raw.length, out, 0, out.length, clampedLevel
                );
                if (rc >= 0) {
                    this.nativeDeflateCalls.incrementAndGet();
                    return rc == out.length ? out : Arrays.copyOf(out, rc);
                }
                if (this.warnedNativeFallback.compareAndSet(false, true)) {
                    LOGGER.warn(
                        "[GoldLeaf-WireSlice S-004] Native libdeflate compression returned {}; falling back to JDK Deflater",
                        rc
                    );
                }
            }
        }
        this.jdkDeflateFallbacks.incrementAndGet();
        return compressZlibJdk(raw, Math.min(9, clampedLevel));
    }

    /**
     * Decompresses RFC 1950 zlib bytes into {@code expectedUncompressedLen} bytes via native
     * {@code libdeflate} FFM when available, falling back to JDK {@link Inflater} ({@code S-004}).
     */
    public byte[] decompressZlib(
        final byte[] compressed,
        final int expectedUncompressedLen,
        final boolean allowNative
    ) throws DataFormatException {
        Objects.requireNonNull(compressed, "compressed");
        if (expectedUncompressedLen < 0) {
            throw new IllegalArgumentException("expectedUncompressedLen must be >= 0");
        }
        if (allowNative && GoldLeafNativeBridge.isDeflateAvailable()) {
            final byte[] out = new byte[expectedUncompressedLen];
            final int rc = GoldLeafNativeBridge.deflateDecompress(
                compressed, 0, compressed.length, out, 0, out.length
            );
            if (rc >= 0) {
                return rc == out.length ? out : Arrays.copyOf(out, rc);
            }
            if (rc == GoldLeafNativeBridge.GL_ERR_CORRUPT) {
                throw new DataFormatException("Native libdeflate rejected corrupt zlib stream");
            }
            if (rc == GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL) {
                throw new DataFormatException("Decompressed payload exceeded expected length " + expectedUncompressedLen);
            }
        }
        return decompressZlibJdk(compressed, expectedUncompressedLen);
    }

    /**
     * Zero-copy direct-to-direct RFC 1950 zlib compression from a direct Netty {@link ByteBuf}
     * into an exact-sized pooled direct {@link ByteBuf} via {@code libdeflate} FFM, falling back
     * cleanly to JDK {@link Deflater} if unavailable or if {@code srcDirect} has no native memory
     * address ({@code goldleaf-ADR-045} ZCR-06, {@code S-002}, {@code S-004}).
     * Callers own the returned {@link ByteBuf} and MUST release it ({@code S-002}).
     */
    public ByteBuf compressZlibDirect(final ByteBuf srcDirect, final int level, final boolean allowNative) {
        Objects.requireNonNull(srcDirect, "srcDirect");
        final int clampedLevel = Math.max(1, Math.min(12, level));
        final int srcLen = srcDirect.readableBytes();
        if (allowNative && srcDirect.hasMemoryAddress() && GoldLeafNativeBridge.isDeflateAvailable()) {
            final int bound = GoldLeafNativeBridge.deflateCompressBound(srcLen, clampedLevel);
            if (bound > 0) {
                final ByteBuf dst = this.allocator.directBuffer(bound);
                boolean transferred = false;
                try {
                    if (dst.hasMemoryAddress()) {
                        final MemorySegment srcSeg = srcLen > 0
                            ? MemorySegment.ofAddress(srcDirect.memoryAddress() + srcDirect.readerIndex()).reinterpret(srcLen)
                            : MemorySegment.NULL;
                        final MemorySegment dstSeg = MemorySegment.ofAddress(dst.memoryAddress()).reinterpret(bound);
                        final int written = GoldLeafNativeBridge.deflateCompressDirect(
                            srcSeg, srcLen, dstSeg, bound, clampedLevel
                        );
                        if (written >= 0) {
                            this.nativeDeflateCalls.incrementAndGet();
                            dst.writerIndex(written);
                            transferred = true;
                            return dst;
                        }
                        if (this.warnedNativeFallback.compareAndSet(false, true)) {
                            LOGGER.warn(
                                "[GoldLeaf-WireSlice S-004] Native direct libdeflate compression returned {}; falling back to JDK Deflater",
                                written
                            );
                        }
                    }
                } finally {
                    if (!transferred) {
                        ReferenceCountUtil.safeRelease(dst);
                    }
                }
            }
        }
        final byte[] raw = new byte[srcLen];
        srcDirect.getBytes(srcDirect.readerIndex(), raw);
        final byte[] compressed = this.compressZlib(raw, clampedLevel, allowNative);
        final ByteBuf dst = this.allocator.directBuffer(compressed.length);
        try {
            dst.writeBytes(compressed);
            return dst;
        } catch (final Throwable t) {
            ReferenceCountUtil.safeRelease(dst);
            throw t;
        }
    }

    /**
     * Zero-copy direct-to-direct RFC 1950 zlib decompression from a direct Netty {@link ByteBuf}
     * into an exact-sized pooled direct {@link ByteBuf} via {@code libdeflate} FFM, falling back
     * cleanly to JDK {@link Inflater} ({@code goldleaf-ADR-045} ZCR-06, {@code S-002},
     * {@code S-004}). Callers own the returned {@link ByteBuf} and MUST release it ({@code S-002}).
     */
    public ByteBuf decompressZlibDirect(
        final ByteBuf compressedDirect,
        final int expectedUncompressedLen,
        final boolean allowNative
    ) throws DataFormatException {
        Objects.requireNonNull(compressedDirect, "compressedDirect");
        if (expectedUncompressedLen < 0) {
            throw new IllegalArgumentException("expectedUncompressedLen must be >= 0");
        }
        final int srcLen = compressedDirect.readableBytes();
        if (allowNative && compressedDirect.hasMemoryAddress() && GoldLeafNativeBridge.isDeflateAvailable()) {
            final ByteBuf dst = this.allocator.directBuffer(Math.max(1, expectedUncompressedLen));
            boolean transferred = false;
            try {
                if (dst.hasMemoryAddress()) {
                    final MemorySegment srcSeg = srcLen > 0
                        ? MemorySegment.ofAddress(compressedDirect.memoryAddress() + compressedDirect.readerIndex()).reinterpret(srcLen)
                        : MemorySegment.NULL;
                    final MemorySegment dstSeg = expectedUncompressedLen > 0
                        ? MemorySegment.ofAddress(dst.memoryAddress()).reinterpret(expectedUncompressedLen)
                        : MemorySegment.NULL;
                    final int rc = GoldLeafNativeBridge.deflateDecompressDirect(
                        srcSeg, srcLen, dstSeg, expectedUncompressedLen
                    );
                    if (rc >= 0) {
                        dst.writerIndex(rc);
                        transferred = true;
                        return dst;
                    }
                    if (rc == GoldLeafNativeBridge.GL_ERR_CORRUPT) {
                        throw new DataFormatException("Native direct libdeflate rejected corrupt zlib stream");
                    }
                    if (rc == GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL) {
                        throw new DataFormatException("Decompressed payload exceeded expected length " + expectedUncompressedLen);
                    }
                }
            } finally {
                if (!transferred) {
                    ReferenceCountUtil.safeRelease(dst);
                }
            }
        }
        final byte[] comp = new byte[srcLen];
        compressedDirect.getBytes(compressedDirect.readerIndex(), comp);
        final byte[] raw = this.decompressZlib(comp, expectedUncompressedLen, allowNative);
        final ByteBuf dst = this.allocator.directBuffer(raw.length);
        try {
            dst.writeBytes(raw);
            return dst;
        } catch (final Throwable t) {
            ReferenceCountUtil.safeRelease(dst);
            throw t;
        }
    }

    public static byte[] compressZlibJdk(final byte[] raw, final int level) {
        try (Deflater deflater = new Deflater(Math.max(1, Math.min(9, level)))) {
            deflater.setInput(raw);
            deflater.finish();
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
            final byte[] tmp = new byte[8192];
            while (!deflater.finished()) {
                final int n = deflater.deflate(tmp);
                if (n <= 0) {
                    break;
                }
                baos.write(tmp, 0, n);
            }
            return baos.toByteArray();
        }
    }

    public static byte[] decompressZlibJdk(final byte[] compressed, final int expectedLen) throws DataFormatException {
        try (Inflater inflater = new Inflater()) {
            inflater.setInput(compressed);
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, expectedLen));
            final byte[] tmp = new byte[8192];
            while (!inflater.finished()) {
                final int n = inflater.inflate(tmp);
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new DataFormatException("Truncated or invalid zlib stream");
                    }
                    break;
                }
                baos.write(tmp, 0, n);
            }
            return baos.toByteArray();
        }
    }

    private void installCandidate(final SliceKey key, final CacheEntry candidate) {
        CacheEntry superseded = null;
        List<CacheEntry> evicted = null;
        boolean installed = false;
        this.evictionLock.lock();
        try {
            final CacheEntry existing = this.entries.putIfAbsent(key, candidate);
            if (existing == null) {
                installed = true;
                this.liveBytes.addAndGet(candidate.accountedBytes);
                this.appendFifoLocked(candidate);

                // Supersede any stale epoch entry for the same (worldId, chunkX, chunkZ) coordinate.
                final CoordKey coord = key.coord();
                final SliceKey prevKey = this.latestByCoord.put(coord, key);
                if (prevKey != null && !prevKey.equals(key)) {
                    final CacheEntry stale = this.entries.remove(prevKey);
                    if (stale != null) {
                        this.unlinkFifoLocked(stale);
                        this.liveBytes.addAndGet(-stale.accountedBytes);
                        this.invalidations.incrementAndGet();
                        superseded = stale;
                    }
                }

                evicted = this.collectEvictionsLocked();
            }
        } finally {
            this.evictionLock.unlock();
        }

        if (!installed) {
            this.releaseEntry(candidate, false);
            return;
        }
        if (superseded != null) {
            this.releaseEntry(superseded, false);
        }
        if (evicted != null) {
            for (int i = 0, n = evicted.size(); i < n; i++) {
                this.releaseEntry(evicted.get(i), false);
            }
        }
    }

    private void appendFifoLocked(final CacheEntry entry) {
        if (entry.inFifo) {
            return;
        }
        entry.fifoPrev = this.fifoTail;
        entry.fifoNext = null;
        if (this.fifoTail != null) {
            this.fifoTail.fifoNext = entry;
        } else {
            this.fifoHead = entry;
        }
        this.fifoTail = entry;
        entry.inFifo = true;
        this.fifoSize++;
    }

    private void unlinkFifoLocked(final CacheEntry entry) {
        if (!entry.inFifo) {
            return;
        }
        final CacheEntry prev = entry.fifoPrev;
        final CacheEntry next = entry.fifoNext;
        if (prev != null) {
            prev.fifoNext = next;
        } else {
            this.fifoHead = next;
        }
        if (next != null) {
            next.fifoPrev = prev;
        } else {
            this.fifoTail = prev;
        }
        entry.fifoPrev = null;
        entry.fifoNext = null;
        entry.inFifo = false;
        this.fifoSize--;
    }

    private @Nullable List<CacheEntry> collectEvictionsLocked() {
        final int entryLimit = this.maxEntries();
        final long byteLimit = this.maxBytes();
        List<CacheEntry> evicted = null;
        while (this.entries.size() > entryLimit || this.liveBytes.get() > byteLimit) {
            final CacheEntry victim = this.fifoHead;
            if (victim == null) {
                break;
            }
            this.unlinkFifoLocked(victim);
            final CacheEntry removed = this.entries.remove(victim.key);
            if (removed != null) {
                this.latestByCoord.remove(victim.key.coord(), victim.key);
                this.liveBytes.addAndGet(-removed.accountedBytes);
                this.evictions.incrementAndGet();
                if (evicted == null) {
                    evicted = new ArrayList<>(4);
                }
                evicted.add(removed);
            }
        }
        return evicted;
    }

    private void releaseEntry(final CacheEntry entry, final boolean decrementLiveBytes) {
        if (!entry.releaseOnce()) {
            return;
        }
        if (decrementLiveBytes) {
            this.liveBytes.addAndGet(-entry.accountedBytes);
        }
        if (entry.uncompressedDirect != null) {
            this.ownedBufReleases.incrementAndGet();
        }
        if (entry.compressedZlib != null) {
            this.ownedBufReleases.incrementAndGet();
        }
    }

    public void clear() {
        final List<CacheEntry> toRelease;
        this.evictionLock.lock();
        try {
            toRelease = new ArrayList<>(this.entries.size());
            CacheEntry cur = this.fifoHead;
            while (cur != null) {
                final CacheEntry next = cur.fifoNext;
                cur.fifoPrev = null;
                cur.fifoNext = null;
                cur.inFifo = false;
                toRelease.add(cur);
                cur = next;
            }
            this.fifoHead = null;
            this.fifoTail = null;
            this.fifoSize = 0;
            this.entries.clear();
            this.latestByCoord.clear();
            this.liveBytes.set(0L);
        } finally {
            this.evictionLock.unlock();
        }
        for (int i = 0, n = toRelease.size(); i < n; i++) {
            this.releaseEntry(toRelease.get(i), false);
        }
    }

    @Override
    public void close() {
        this.clear();
    }

    public void resetForTest() {
        this.clear();
        this.hits.set(0L);
        this.misses.set(0L);
        this.evictions.set(0L);
        this.invalidations.set(0L);
        this.ownedBufAcquires.set(0L);
        this.ownedBufReleases.set(0L);
        this.nativeDeflateCalls.set(0L);
        this.jdkDeflateFallbacks.set(0L);
        this.warnedNativeFallback.set(false);
    }

    public int activeEntries() {
        return this.entries.size();
    }

    public int evictionQueueSize() {
        this.evictionLock.lock();
        try {
            return this.fifoSize;
        } finally {
            this.evictionLock.unlock();
        }
    }

    public long liveBytes() {
        return this.liveBytes.get();
    }

    public long hits() {
        return this.hits.get();
    }

    public long misses() {
        return this.misses.get();
    }

    public long evictions() {
        return this.evictions.get();
    }

    public long invalidations() {
        return this.invalidations.get();
    }

    public long ownedBufAcquires() {
        return this.ownedBufAcquires.get();
    }

    public long ownedBufReleases() {
        return this.ownedBufReleases.get();
    }

    public long nativeDeflateCalls() {
        return this.nativeDeflateCalls.get();
    }

    public long jdkDeflateFallbacks() {
        return this.jdkDeflateFallbacks.get();
    }
}
