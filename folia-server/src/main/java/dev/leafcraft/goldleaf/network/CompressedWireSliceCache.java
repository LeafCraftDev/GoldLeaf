package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
        final byte[] encodedSections;
        final @Nullable ByteBuf compressedZlib;
        final long accountedBytes;
        final AtomicBoolean released = new AtomicBoolean(false);

        CacheEntry(
            final SliceKey key,
            final byte[] encodedSections,
            final @Nullable ByteBuf compressedZlib
        ) {
            this.key = key;
            this.encodedSections = encodedSections;
            this.compressedZlib = compressedZlib;
            final long compBytes = compressedZlib != null ? compressedZlib.readableBytes() : 0L;
            this.accountedBytes = (long) encodedSections.length + compBytes;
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
    private final ConcurrentLinkedDeque<SliceKey> evictionOrder = new ConcurrentLinkedDeque<>();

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
        this.hits.incrementAndGet();
        return entry.encodedSections;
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

        final CacheEntry candidate = new CacheEntry(key, encodedSections, compressedBuf);
        final CacheEntry existing = this.entries.putIfAbsent(key, candidate);
        if (existing != null) {
            this.releaseEntry(candidate, false);
            return;
        }

        this.liveBytes.addAndGet(candidate.accountedBytes);
        this.evictionOrder.addLast(key);

        // Supersede any stale epoch entry for the same (worldId, chunkX, chunkZ) coordinate.
        final CoordKey coord = key.coord();
        final SliceKey prevKey = this.latestByCoord.put(coord, key);
        if (prevKey != null && !prevKey.equals(key)) {
            final CacheEntry stale = this.entries.remove(prevKey);
            if (stale != null) {
                this.releaseEntry(stale, true);
                this.invalidations.incrementAndGet();
            }
        }

        this.enforceBounds();
    }

    /**
     * Invalidates a specific epoch entry and deterministically releases its pooled {@link ByteBuf}
     * ({@code S-002}).
     */
    public boolean invalidate(final SliceKey key) {
        Objects.requireNonNull(key, "key");
        final CacheEntry removed = this.entries.remove(key);
        this.latestByCoord.remove(key.coord(), key);
        if (removed != null) {
            this.releaseEntry(removed, true);
            this.invalidations.incrementAndGet();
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
        final SliceKey latest = this.latestByCoord.remove(coord);
        if (latest == null) {
            return false;
        }
        final CacheEntry removed = this.entries.remove(latest);
        if (removed != null) {
            this.releaseEntry(removed, true);
            this.invalidations.incrementAndGet();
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

    private void enforceBounds() {
        final int entryLimit = this.maxEntries();
        final long byteLimit = this.maxBytes();
        while (this.entries.size() > entryLimit || this.liveBytes.get() > byteLimit) {
            final SliceKey victimKey = this.evictionOrder.pollFirst();
            if (victimKey == null) {
                break;
            }
            final CacheEntry victim = this.entries.remove(victimKey);
            if (victim != null) {
                this.latestByCoord.remove(victimKey.coord(), victimKey);
                this.releaseEntry(victim, true);
                this.evictions.incrementAndGet();
            }
        }
    }

    private void releaseEntry(final CacheEntry entry, final boolean decrementLiveBytes) {
        if (!entry.releaseOnce()) {
            return;
        }
        if (decrementLiveBytes) {
            this.liveBytes.addAndGet(-entry.accountedBytes);
        }
        if (entry.compressedZlib != null) {
            this.ownedBufReleases.incrementAndGet();
        }
    }

    public void clear() {
        for (final SliceKey key : this.entries.keySet()) {
            final CacheEntry removed = this.entries.remove(key);
            if (removed != null) {
                this.releaseEntry(removed, true);
            }
        }
        this.latestByCoord.clear();
        this.evictionOrder.clear();
        this.liveBytes.set(0L);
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
