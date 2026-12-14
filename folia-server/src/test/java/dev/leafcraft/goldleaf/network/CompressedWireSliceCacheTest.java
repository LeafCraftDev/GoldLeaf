package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.DataFormatException;
import org.junit.jupiter.api.Test;

final class CompressedWireSliceCacheTest {

    private static byte[] syntheticChunkWirePayload(final int size, final long seed) {
        final Random rng = new Random(seed);
        final byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            // Mix repeating stone/air section palettes with higher-entropy biome/block-entity bytes.
            if ((i & 63) < 44) {
                data[i] = (byte) ((i >> 2) & 0x07);
            } else {
                data[i] = (byte) rng.nextInt(256);
            }
        }
        return data;
    }

    @Test
    void nativeLibdeflateAndJdkZlibAreCrossCompatibleAndRejectCorruptInput() throws Exception {
        final byte[] payload = syntheticChunkWirePayload(32_768, 0xCAFEBABEL);
        try (CompressedWireSliceCache cache = new CompressedWireSliceCache(
            PooledByteBufAllocator.DEFAULT, 64, 4L * 1024L * 1024L, 4, true
        )) {
            final byte[] nativeOrFallback = cache.compressZlib(payload, 4, true);
            final byte[] jdkCompressed = cache.compressZlib(payload, 4, false);

            // Cross-decompress: libdeflate output -> JDK Inflater, JDK output -> libdeflate.
            assertArrayEquals(payload, CompressedWireSliceCache.decompressZlibJdk(nativeOrFallback, payload.length));
            assertArrayEquals(payload, cache.decompressZlib(jdkCompressed, payload.length, true));
            assertArrayEquals(payload, cache.decompressZlib(nativeOrFallback, payload.length, true));

            if (GoldLeafNativeBridge.isDeflateAvailable()) {
                assertTrue(cache.nativeDeflateCalls() >= 1L, "expected native libdeflate call when available");
            }
            assertEquals(1L, cache.jdkDeflateFallbacks());

            // Corrupt stream must fail closed with DataFormatException (S-004).
            final byte[] corrupted = nativeOrFallback.clone();
            corrupted[corrupted.length / 2] ^= (byte) 0xFF;
            assertThrows(DataFormatException.class, () -> cache.decompressZlib(corrupted, payload.length, true));
        }
    }

    @Test
    void epochSupersedingEvictionAndCloseReleaseAllPooledByteBufs() throws Exception {
        final byte[] payloadV1 = syntheticChunkWirePayload(4096, 1L);
        final byte[] payloadV2 = syntheticChunkWirePayload(4096, 2L);

        final CompressedWireSliceCache cache = new CompressedWireSliceCache(
            PooledByteBufAllocator.DEFAULT, 4, 1024L * 1024L, 4, true
        );
        try {
            final CompressedWireSliceCache.SliceKey k1 =
                new CompressedWireSliceCache.SliceKey("minecraft:overworld", 10, -4, 111L);
            final CompressedWireSliceCache.SliceKey k1Updated =
                new CompressedWireSliceCache.SliceKey("minecraft:overworld", 10, -4, 222L);

            assertNull(cache.getEncodedSections(k1));
            assertEquals(1L, cache.misses());

            cache.putEncodedSections(k1, payloadV1, true);
            assertArrayEquals(payloadV1, cache.getEncodedSections(k1));
            assertEquals(1L, cache.hits());

            final ByteBuf slice = cache.acquireCompressedSlice(k1);
            assertNotNull(slice);
            try {
                final byte[] compBytes = new byte[slice.readableBytes()];
                slice.getBytes(slice.readerIndex(), compBytes);
                assertArrayEquals(payloadV1, cache.decompressZlib(compBytes, payloadV1.length, true));
            } finally {
                slice.release();
            }

            // Updating the same coordinate with a new contentEpochHash supersedes the stale entry.
            cache.putEncodedSections(k1Updated, payloadV2, true);
            assertNull(cache.getEncodedSections(k1));
            assertArrayEquals(payloadV2, cache.getEncodedSections(k1Updated));
            assertEquals(1L, cache.invalidations());
            assertEquals(1, cache.activeEntries());

            // Exceed entry cap (4) to force FIFO eviction.
            for (int cx = 0; cx < 10; cx++) {
                final CompressedWireSliceCache.SliceKey key =
                    new CompressedWireSliceCache.SliceKey("minecraft:overworld", cx, 0, 1000L + cx);
                cache.putEncodedSections(key, syntheticChunkWirePayload(2048, cx + 10L), true);
            }
            assertTrue(cache.activeEntries() <= 4);
            assertTrue(cache.evictions() >= 6L);
        } finally {
            cache.close();
        }

        assertEquals(0, cache.activeEntries());
        assertEquals(0L, cache.liveBytes());
        assertEquals(
            cache.ownedBufAcquires(),
            cache.ownedBufReleases(),
            "S-002: every owned pooled ByteBuf must be released on eviction/invalidation/close"
        );
    }

    @Test
    void concurrentHubFanOutAndInvalidationHasZeroByteBufLeaks() throws Exception {
        final CompressedWireSliceCache cache = new CompressedWireSliceCache(
            PooledByteBufAllocator.DEFAULT, 32, 4L * 1024L * 1024L, 4, true
        );
        final ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            final List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int tid = t;
                tasks.add(() -> {
                    for (int iter = 0; iter < 60; iter++) {
                        final int cx = (tid + iter) % 16;
                        final long epoch = (iter / 10) + 1L;
                        final CompressedWireSliceCache.SliceKey key =
                            new CompressedWireSliceCache.SliceKey("minecraft:overworld", cx, 0, epoch);
                        final byte[] payload = syntheticChunkWirePayload(4096, cx * 31L + epoch);
                        cache.putEncodedSections(key, payload, true);
                        final ByteBuf slice = cache.acquireCompressedSlice(key);
                        if (slice != null) {
                            try {
                                assertTrue(slice.readableBytes() > 0);
                            } finally {
                                slice.release();
                            }
                        }
                        if ((iter % 13) == 0) {
                            cache.invalidateCoord("minecraft:overworld", cx, 0);
                        }
                    }
                    return null;
                });
            }
            final List<Future<Void>> futures = pool.invokeAll(tasks);
            for (final Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
            cache.close();
        }

        assertEquals(0, cache.activeEntries());
        assertEquals(0L, cache.liveBytes());
        assertEquals(cache.ownedBufAcquires(), cache.ownedBufReleases());
    }

    @Test
    void gate10BenchmarkLibdeflateVsJdkDeflater() {
        if (!GoldLeafNativeBridge.isDeflateAvailable()) {
            return;
        }
        final byte[] payload = syntheticChunkWirePayload(32_768, 20260601L);
        final int bound = GoldLeafNativeBridge.deflateCompressBound(payload.length, 4);
        final byte[] nativeOut = new byte[bound];

        // Warmup both paths.
        for (int i = 0; i < 64; i++) {
            final int n = GoldLeafNativeBridge.deflateCompress(
                payload, 0, payload.length, nativeOut, 0, nativeOut.length, 4
            );
            assertTrue(n > 0);
            final byte[] j = CompressedWireSliceCache.compressZlibJdk(payload, 4);
            assertTrue(j.length > 0);
        }

        final int iters = 400;
        long nativeTotalBytes = 0L;
        final long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            nativeTotalBytes += GoldLeafNativeBridge.deflateCompress(
                payload, 0, payload.length, nativeOut, 0, nativeOut.length, 4
            );
        }
        final long nativeNs = System.nanoTime() - t0;

        long jdkTotalBytes = 0L;
        final long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            jdkTotalBytes += CompressedWireSliceCache.compressZlibJdk(payload, 4).length;
        }
        final long jdkNs = System.nanoTime() - t1;

        final double speedup = (double) jdkNs / Math.max(1.0, (double) nativeNs);
        System.out.printf(
            "[Gate10-libdeflate] 32KiB x %d level=4: native=%.2fms (%dB/chunk) vs jdk=%.2fms (%dB/chunk) => speedup=%.2fx%n",
            iters,
            nativeNs / 1_000_000.0,
            nativeTotalBytes / iters,
            jdkNs / 1_000_000.0,
            jdkTotalBytes / iters,
            speedup
        );
        assertTrue(nativeTotalBytes > 0L && jdkTotalBytes > 0L);
        assertTrue(
            speedup >= 1.15,
            String.format("Expected Gate 10 >= 1.15x speedup for libdeflate vs JDK Deflater, got %.2fx", speedup)
        );
    }

    @Test
    void viewerGatedReuseSkipsSoloExplorersAndAdmitsMultiViewerChunks() {
        assertFalse(DefaultOffTickChunkPacketController.shouldReuseWireSlice(true, 0));
        assertFalse(DefaultOffTickChunkPacketController.shouldReuseWireSlice(true, 1));
        assertTrue(DefaultOffTickChunkPacketController.shouldReuseWireSlice(true, 2));
        assertTrue(DefaultOffTickChunkPacketController.shouldReuseWireSlice(true, 200));
        assertFalse(DefaultOffTickChunkPacketController.shouldReuseWireSlice(false, 200));
    }

    @Test
    void viewerGatedReuseEliminatesSoloExplorationThrashAndPreservesHubHits() {
        try (CompressedWireSliceCache cache = new CompressedWireSliceCache(
            PooledByteBufAllocator.DEFAULT, 64, 4L * 1024L * 1024L, 4, true
        )) {
            // 1. Solo exploration: 500 unique chunks with 1 active viewer must admit 0 entries and 0 ByteBufs.
            for (int cx = 0; cx < 500; cx++) {
                if (DefaultOffTickChunkPacketController.shouldReuseWireSlice(true, 1)) {
                    final CompressedWireSliceCache.SliceKey key =
                        new CompressedWireSliceCache.SliceKey("minecraft:overworld", cx, 1000, 1L);
                    cache.putEncodedSections(key, syntheticChunkWirePayload(4096, cx), false);
                }
            }
            assertEquals(0, cache.activeEntries(), "Solo explorers must not consume wire-slice cache RAM");
            assertEquals(0L, cache.evictions(), "Solo explorers must cause zero cache evictions");
            assertEquals(0L, cache.ownedBufAcquires(), "Uncompressed viewer-gated path must allocate 0 pooled ByteBufs");

            // 2. Multi-viewer hub join: 25 spawn chunks shared across 50 viewers yields >= 95% reuse with 0 ByteBufs.
            final int hubChunks = 25;
            final int hubViewers = 50;
            int hubHits = 0;
            int hubSends = 0;
            for (int v = 0; v < hubViewers; v++) {
                for (int cx = 0; cx < hubChunks; cx++) {
                    hubSends++;
                    final CompressedWireSliceCache.SliceKey key =
                        new CompressedWireSliceCache.SliceKey("minecraft:overworld", cx, 0, 7L);
                    if (DefaultOffTickChunkPacketController.shouldReuseWireSlice(true, hubViewers)) {
                        byte[] encoded = cache.getEncodedSections(key);
                        if (encoded != null) {
                            hubHits++;
                        } else {
                            cache.putEncodedSections(key, syntheticChunkWirePayload(4096, 900L + cx), false);
                        }
                    }
                }
            }
            assertEquals(hubChunks, cache.activeEntries());
            assertTrue((double) hubHits / hubSends >= 0.95, "Hub join storm must achieve >= 95% reuse");
            assertEquals(0L, cache.evictions(), "Hub entries fit cleanly without eviction");
            assertEquals(0L, cache.ownedBufAcquires(), "Unused native deflate ByteBuf path must stay unallocated");

            // 3. Mixed SMP: 500 more solo explorer chunks must not evict a single hot hub chunk.
            for (int cx = 500; cx < 1000; cx++) {
                if (DefaultOffTickChunkPacketController.shouldReuseWireSlice(true, 1)) {
                    final CompressedWireSliceCache.SliceKey key =
                        new CompressedWireSliceCache.SliceKey("minecraft:overworld", cx, 2000, 1L);
                    cache.putEncodedSections(key, syntheticChunkWirePayload(4096, cx), false);
                }
            }
            assertEquals(0L, cache.evictions(), "Solo explorer traffic must never evict hot multi-viewer hub chunks");
            for (int cx = 0; cx < hubChunks; cx++) {
                final CompressedWireSliceCache.SliceKey key =
                    new CompressedWireSliceCache.SliceKey("minecraft:overworld", cx, 0, 7L);
                assertNotNull(cache.getEncodedSections(key), "Hot hub chunk must remain resident after explorer wave");
            }
        }
    }
}
