package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic Gate 1 tests for {@link VramChunkTierCache} covering ring wrap-around, bit-exact
 * round-trip fidelity, two-phase write fencing ({@code DSN-2}), unified-memory auto-disable,
 * oversize skips, driver error fail-closed recovery, idempotent teardown ({@code S-002}), and
 * {@link TickThread} rejection ({@code S-005}).
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-045
 * @trace S-001, S-002, S-004, S-005
 */
class VramChunkTierCacheTest {

    private static final class MockSlabHandle implements VramChunkTierCache.VramSlabHandle {
        private final byte[] mem;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean failReads;
        private final AtomicBoolean failWrites;
        private final AtomicInteger closeCount;
        private final AtomicReference<Runnable> onReadHook = new AtomicReference<>();

        MockSlabHandle(
            final int sizeBytes,
            final AtomicBoolean failReads,
            final AtomicBoolean failWrites,
            final AtomicInteger closeCount
        ) {
            this.mem = new byte[sizeBytes];
            this.failReads = failReads;
            this.failWrites = failWrites;
            this.closeCount = closeCount;
        }

        @Override
        public int sizeBytes() {
            return this.mem.length;
        }

        @Override
        public boolean writeSlice(
            final int vramOffset,
            final ByteBuffer srcDirectBuf,
            final int srcOffset,
            final int length
        ) {
            if (this.closed.get() || this.failWrites.get() || !srcDirectBuf.isDirect()) {
                return false;
            }
            if (vramOffset < 0 || length <= 0 || vramOffset > this.mem.length - length) {
                return false;
            }
            final ByteBuffer dup = srcDirectBuf.duplicate();
            dup.position(srcOffset);
            dup.get(this.mem, vramOffset, length);
            return true;
        }

        @Override
        public boolean readSlice(
            final int vramOffset,
            final ByteBuffer dstDirectBuf,
            final int dstOffset,
            final int length
        ) {
            final Runnable hook = this.onReadHook.get();
            if (hook != null) {
                hook.run();
            }
            if (this.closed.get() || this.failReads.get() || !dstDirectBuf.isDirect()) {
                return false;
            }
            if (vramOffset < 0 || length <= 0 || vramOffset > this.mem.length - length) {
                return false;
            }
            final ByteBuffer dup = dstDirectBuf.duplicate();
            dup.position(dstOffset);
            dup.put(this.mem, vramOffset, length);
            return true;
        }

        @Override
        public void close() {
            if (this.closed.compareAndSet(false, true)) {
                this.closeCount.incrementAndGet();
            }
        }
    }

    private static final class MockVramBackend implements VramChunkTierCache.VramSlabBackend {
        private final boolean discreteAvailable;
        private final long globalMemBytes;
        private final int maxSlabs;
        private final AtomicBoolean failReads = new AtomicBoolean(false);
        private final AtomicBoolean failWrites = new AtomicBoolean(false);
        private final AtomicInteger allocatedCount = new AtomicInteger(0);
        private final AtomicInteger closedCount = new AtomicInteger(0);
        private final List<MockSlabHandle> handles = new ArrayList<>();

        MockVramBackend(final boolean discreteAvailable, final long globalMemBytes, final int maxSlabs) {
            this.discreteAvailable = discreteAvailable;
            this.globalMemBytes = globalMemBytes;
            this.maxSlabs = maxSlabs;
        }

        @Override
        public boolean isDiscreteGpuAvailable() {
            return this.discreteAvailable;
        }

        @Override
        public long deviceGlobalMemBytes() {
            return this.globalMemBytes;
        }

        @Override
        public VramChunkTierCache.VramSlabHandle allocateSlab(final int sizeBytes) {
            if (!this.discreteAvailable || this.allocatedCount.get() >= this.maxSlabs) {
                return null;
            }
            this.allocatedCount.incrementAndGet();
            final MockSlabHandle h = new MockSlabHandle(sizeBytes, this.failReads, this.failWrites, this.closedCount);
            this.handles.add(h);
            return h;
        }
    }

    private static RawChunkFrameSnapshot sampleFrame(final int seed, final int payloadLen, final int[] dictMap) {
        final byte[] bytes = new byte[payloadLen];
        for (int i = 0; i < payloadLen; i++) {
            bytes[i] = (byte) ((seed * 31 + i * 17) & 0xFF);
        }
        return new RawChunkFrameSnapshot(bytes, 4325, -4, 24, payloadLen - 8, dictMap, 3);
    }

    private static LcaDecodedChunkMeta sampleMeta(final int cx, final int cz, final long lastUpdate) {
        final LcaDecodedChunkMeta.DecodedSectionMeta sec0 = new LcaDecodedChunkMeta.DecodedSectionMeta(
            -4,
            new int[] {0, 1},
            new long[] {0x0102030405060708L},
            LcaDecodedChunkMeta.LIGHT_ARRAY,
            new byte[] {1, 2, 3, 4},
            2,
            LcaDecodedChunkMeta.LIGHT_ABSENT,
            null,
            0
        );
        final LcaDecodedChunkMeta.ColumnarTicks blockTicks = new LcaDecodedChunkMeta.ColumnarTicks(
            new String[] {"minecraft:water"},
            new int[] {0},
            new int[] {1},
            new int[] {64},
            new int[] {2},
            new int[] {5},
            new int[] {0}
        );
        return new LcaDecodedChunkMeta(
            4325,
            cx,
            cz,
            -4,
            "minecraft:full",
            lastUpdate,
            12345L,
            0x03,
            1,
            2,
            List.of("minecraft:plains", "minecraft:forest"),
            new int[] {0},
            new String[0],
            new long[][] {new long[] {7L, 8L, 9L}},
            new LcaDecodedChunkMeta.DecodedSectionMeta[] {sec0},
            new byte[] {10, 20, 30, 40, 50},
            blockTicks,
            null,
            new short[][] {new short[] {12, 34}},
            new byte[] {9, 8, 7},
            new byte[] {6, 5, 4}
        );
    }

    @Test
    void ringWrapAroundRoundTripInvalidationAndIdempotentClose() {
        // 2 x 8 KiB slabs = 16 KiB ring; each entry ~3.2 KiB so > 2x ring capacity forces wrap-around
        final MockVramBackend backend = new MockVramBackend(true, 64L * 1024L * 1024L, 2);
        final int[] sharedDict = new int[] {0, 1, 2, 3};
        try (VramChunkTierCache cache = new VramChunkTierCache(backend, 8 * 1024, 4 * 1024, 1)) {
            assertTrue(cache.isActive());
            assertEquals(2, cache.allocatedSlabCount());
            assertEquals(16 * 1024L, cache.allocatedVramBytes());

            // Put 12 chunks (~36 KiB > 2x 16 KiB ring)
            for (int i = 0; i < 12; i++) {
                assertTrue(cache.putCleanFrame("minecraft:overworld", i, 0, sampleFrame(i, 3000, sharedDict), sampleMeta(i, 0, 100L + i)));
            }
            assertTrue(cache.slabRotations() >= 3L, "Writing >2x ring must rotate slabs");

            // Oldest chunk (0, 0) was overwritten by slab wrap -> fail-closed miss (null, no torn read)
            assertNull(cache.tryRead("minecraft:overworld", 0, 0));

            // Most recent chunk (11, 0) must hit with bit-exact frame + meta and shared dict reference
            final VramChunkTierCache.VramCachedChunk hit = cache.tryRead("minecraft:overworld", 11, 0);
            assertNotNull(hit);
            assertArrayEquals(sampleFrame(11, 3000, sharedDict).chunkFrame(), hit.frame().chunkFrame());
            assertEquals(4325, hit.frame().dataVersion());
            assertEquals(-4, hit.frame().minSectionY());
            assertEquals(24, hit.frame().sectionCount());
            assertEquals("minecraft:full", hit.meta().statusName());
            assertEquals(111L, hit.meta().lastUpdateTick());
            assertEquals(List.of("minecraft:plains", "minecraft:forest"), hit.meta().biomeKeys());
            assertArrayEquals(new byte[] {10, 20, 30, 40, 50}, hit.meta().residualNbtBytes());
            assertArrayEquals(new byte[] {6, 5, 4}, hit.meta().columnarBlockEntitiesPayload());
            assertEquals(1L, cache.hits());

            // Explicit invalidate hides chunk immediately
            cache.invalidate("minecraft:overworld", 11, 0);
            assertNull(cache.tryRead("minecraft:overworld", 11, 0));

            // Oversize chunk (> maxEntryBytes) skips cleanly without error
            assertFalse(cache.putCleanFrame("minecraft:overworld", 99, 0, sampleFrame(99, 5000, sharedDict), sampleMeta(99, 0, 1L)));
            assertEquals(1L, cache.oversizeSkips());

            // Idempotent close releases every slab exactly once (S-002)
            cache.close();
            cache.close();
            assertEquals(2, backend.closedCount.get());
            assertNull(cache.tryRead("minecraft:overworld", 10, 0));
        }
    }

    @Test
    void twoPhaseWriteFencePreventsStaleReadsAndPreservesDurableCacheOnPreSsdAbort() {
        final MockVramBackend backend = new MockVramBackend(true, 64L * 1024L * 1024L, 2);
        final int[] dict = new int[] {0, 1};
        try (VramChunkTierCache cache = new VramChunkTierCache(backend, 16 * 1024, 8 * 1024, 1)) {
            final RawChunkFrameSnapshot v1 = sampleFrame(1, 512, dict);
            final LcaDecodedChunkMeta m1 = sampleMeta(4, 5, 100L);
            assertTrue(cache.putCleanFrame("minecraft:overworld", 4, 5, v1, m1));

            // 1. Open write fence -> concurrent read MUST fail closed (null) while write is in flight
            final long tok1 = cache.beginWrite("minecraft:overworld", 4, 5);
            assertNull(cache.tryRead("minecraft:overworld", 4, 5));
            assertEquals(1L, cache.fencedMisses());

            // 2. Pre-SSD failure (ssdUntouched = true) -> abortWrite lifts fence AND preserves durable v1
            cache.abortWrite(tok1, "minecraft:overworld", 4, 5, true);
            final VramChunkTierCache.VramCachedChunk afterUntouchedAbort = cache.tryRead("minecraft:overworld", 4, 5);
            assertNotNull(afterUntouchedAbort);
            assertArrayEquals(v1.chunkFrame(), afterUntouchedAbort.frame().chunkFrame());
            assertEquals(100L, afterUntouchedAbort.meta().lastUpdateTick());

            // 3. Post-SSD partial failure (ssdUntouched = false) -> abortWrite evicts VRAM entry
            final long tok2 = cache.beginWrite("minecraft:overworld", 4, 5);
            cache.abortWrite(tok2, "minecraft:overworld", 4, 5, false);
            assertNull(cache.tryRead("minecraft:overworld", 4, 5));

            // 4. Commit v2 after durable SSD write -> new bytes immediately visible
            final long tok3 = cache.beginWrite("minecraft:overworld", 4, 5);
            final RawChunkFrameSnapshot v2 = sampleFrame(2, 512, dict);
            final LcaDecodedChunkMeta m2 = sampleMeta(4, 5, 200L);
            cache.commitWrite(tok3, "minecraft:overworld", 4, 5, v2, m2);
            final VramChunkTierCache.VramCachedChunk afterCommit = cache.tryRead("minecraft:overworld", 4, 5);
            assertNotNull(afterCommit);
            assertArrayEquals(v2.chunkFrame(), afterCommit.frame().chunkFrame());
            assertEquals(200L, afterCommit.meta().lastUpdateTick());

            // 5. Commit delete (null frame/meta) -> evicts VRAM entry
            final long tok4 = cache.beginWrite("minecraft:overworld", 4, 5);
            cache.commitWrite(tok4, "minecraft:overworld", 4, 5, null, null);
            assertNull(cache.tryRead("minecraft:overworld", 4, 5));
        }
    }

    @Test
    void autoDisablesOnUnifiedMemoryOrCpuHostsAndFailsClosedOnDriverErrorsAndTickThread() throws Exception {
        // Unified-memory GPU / CPU-only host -> backend.isDiscreteGpuAvailable() == false -> inactive, 0 slabs
        final MockVramBackend unifiedBackend = new MockVramBackend(false, 24L * 1024L * 1024L * 1024L, 4);
        try (VramChunkTierCache cache = new VramChunkTierCache(unifiedBackend, 16 * 1024, 8 * 1024, -1)) {
            assertFalse(cache.isActive());
            assertEquals(0, unifiedBackend.allocatedCount.get());
            assertFalse(cache.putCleanFrame("minecraft:overworld", 0, 0, sampleFrame(1, 256, null), sampleMeta(0, 0, 1L)));
            assertNull(cache.tryRead("minecraft:overworld", 0, 0));
        }

        // Budget calculation: auto-scales to min(2048 MiB, 25% VRAM) and honors 0 = disabled
        assertEquals(0L, VramChunkTierCache.resolveTargetBudgetBytes(0, 24L * 1024L * 1024L * 1024L, 64 * 1024 * 1024));
        assertEquals(
            2048L * 1024L * 1024L,
            VramChunkTierCache.resolveTargetBudgetBytes(-1, 24L * 1024L * 1024L * 1024L, 64 * 1024 * 1024)
        );
        assertEquals(
            1024L * 1024L * 1024L,
            VramChunkTierCache.resolveTargetBudgetBytes(-1, 4L * 1024L * 1024L * 1024L, 64 * 1024 * 1024)
        );

        // Live driver readSlice/writeSlice error fails closed (returns null/false, increments driverErrors, S-004)
        final MockVramBackend flakyBackend = new MockVramBackend(true, 64L * 1024L * 1024L, 2);
        try (VramChunkTierCache cache = new VramChunkTierCache(flakyBackend, 16 * 1024, 8 * 1024, 1)) {
            assertTrue(cache.putCleanFrame("minecraft:overworld", 1, 2, sampleFrame(7, 256, null), sampleMeta(1, 2, 1L)));
            flakyBackend.failReads.set(true);
            assertNull(cache.tryRead("minecraft:overworld", 1, 2));
            assertEquals(1L, cache.driverErrors());

            flakyBackend.failWrites.set(true);
            assertFalse(cache.putCleanFrame("minecraft:overworld", 3, 4, sampleFrame(8, 256, null), sampleMeta(3, 4, 2L)));
            assertEquals(2L, cache.driverErrors());

            // S-005: calling tryRead or putCleanFrame on a TickThread must throw IllegalStateException
            final AtomicBoolean rejectedRead = new AtomicBoolean(false);
            final AtomicBoolean rejectedWrite = new AtomicBoolean(false);
            final TickThread tickThread = new TickThread(() -> {
                assertThrows(IllegalStateException.class, () -> cache.tryRead("minecraft:overworld", 1, 2));
                rejectedRead.set(true);
                assertThrows(
                    IllegalStateException.class,
                    () -> cache.putCleanFrame("minecraft:overworld", 1, 2, sampleFrame(9, 256, null), sampleMeta(1, 2, 3L))
                );
                rejectedWrite.set(true);
            }, "test-vram-tick-thread");
            tickThread.start();
            tickThread.join(5_000L);
            assertTrue(rejectedRead.get());
            assertTrue(rejectedWrite.get());
        }
    }

    @Test
    void slabRotationsPruneHostIndexAndKeepNewerSlabEntriesIntact() {
        // 2 x 8 KiB slabs = 16 KiB ring; ~1.6 KiB entries fit <= 5 per slab (<= 10 across 2 slabs)
        final MockVramBackend backend = new MockVramBackend(true, 64L * 1024L * 1024L, 2);
        final int[] dict = new int[] {0, 1};
        try (VramChunkTierCache cache = new VramChunkTierCache(backend, 8 * 1024, 4 * 1024, 1)) {
            for (int i = 0; i < 10_000; i++) {
                final long tok = cache.beginWrite("minecraft:overworld", i, 0);
                cache.commitWrite(
                    tok,
                    "minecraft:overworld",
                    i,
                    0,
                    sampleFrame(i, 1280, dict),
                    sampleMeta(i, 0, i)
                );
            }
            assertTrue(cache.slabRotations() > 100L, "Expected hundreds of slab rotations");
            assertTrue(
                cache.cachedEntryCount() <= 16,
                "indexByWorld must stay bounded to active slabs, got " + cache.cachedEntryCount()
            );
            assertEquals(0, cache.activeWriteFenceCount(), "Write fence map must be empty after commits");

            // Overwrite chunk (50000, 0) in slab A, advance into slab B, overwrite (50000, 0) in slab B,
            // then rotate slab A: slab B's newer copy of (50000, 0) must remain readable.
            final RawChunkFrameSnapshot v1 = sampleFrame(111, 2800, dict);
            final RawChunkFrameSnapshot v2 = sampleFrame(222, 2800, dict);
            assertTrue(cache.putCleanFrame("minecraft:overworld", 50_000, 0, v1, sampleMeta(50_000, 0, 1L)));
            // Fill rest of current slab and cross into next slab.
            for (int j = 1; j <= 4; j++) {
                assertTrue(cache.putCleanFrame("minecraft:overworld", 50_000 + j, 0, sampleFrame(j, 2800, dict), sampleMeta(50_000 + j, 0, j)));
            }
            // Now write v2 for (50000, 0) into the newer slab, then force the older slab to wrap once.
            assertTrue(cache.putCleanFrame("minecraft:overworld", 50_000, 0, v2, sampleMeta(50_000, 0, 2L)));
            assertTrue(cache.putCleanFrame("minecraft:overworld", 60_001, 0, sampleFrame(61, 2800, dict), sampleMeta(60_001, 0, 61L)));
            assertTrue(cache.putCleanFrame("minecraft:overworld", 60_002, 0, sampleFrame(62, 2800, dict), sampleMeta(60_002, 0, 62L)));

            final VramChunkTierCache.VramCachedChunk hit = cache.tryRead("minecraft:overworld", 50_000, 0);
            assertNotNull(hit, "Wrapping older slab must not prune newer copy of same chunk in other slab");
            assertArrayEquals(v2.chunkFrame(), hit.frame().chunkFrame());
            assertEquals(2L, hit.meta().lastUpdateTick());

            // Out-of-order concurrent write tokens: newer token commits first, older token must not overwrite it.
            final long olderTok = cache.beginWrite("minecraft:overworld", 70_000, 0);
            final long newerTok = cache.beginWrite("minecraft:overworld", 70_000, 0);
            final RawChunkFrameSnapshot newerFrame = sampleFrame(900, 512, dict);
            cache.commitWrite(newerTok, "minecraft:overworld", 70_000, 0, newerFrame, sampleMeta(70_000, 0, 900L));
            cache.commitWrite(olderTok, "minecraft:overworld", 70_000, 0, sampleFrame(800, 512, dict), sampleMeta(70_000, 0, 800L));
            final VramChunkTierCache.VramCachedChunk afterOop = cache.tryRead("minecraft:overworld", 70_000, 0);
            assertNotNull(afterOop);
            assertArrayEquals(newerFrame.chunkFrame(), afterOop.frame().chunkFrame());
            assertEquals(900L, afterOop.meta().lastUpdateTick());
        }
    }

    @Test
    void stalledSlabWrapDrainTimeoutPreservesExistingEntriesInTargetSlab() throws Exception {
        // 2 x 8 KiB slabs; ~1.8 KiB entries fit 4 per slab so the 9th write triggers wrap onto slab 0.
        final MockVramBackend backend = new MockVramBackend(true, 64L * 1024L * 1024L, 2);
        final int[] dict = new int[] {0, 1};
        try (VramChunkTierCache cache = new VramChunkTierCache(backend, 8 * 1024, 4 * 1024, 1)) {
            for (int i = 0; i < 4; i++) {
                assertTrue(cache.putCleanFrame("minecraft:overworld", i, 0, sampleFrame(i, 1500, dict), sampleMeta(i, 0, i)));
            }
            assertEquals(0L, cache.slabRotations(), "First 4 chunks must fit in slab 0");
            for (int i = 4; i < 8; i++) {
                assertTrue(cache.putCleanFrame("minecraft:overworld", i, 0, sampleFrame(i, 1500, dict), sampleMeta(i, 0, i)));
            }
            assertEquals(1L, cache.slabRotations(), "Next 4 chunks must fill slab 1");

            final CountDownLatch readEntered = new CountDownLatch(1);
            final CountDownLatch releaseRead = new CountDownLatch(1);
            backend.handles.get(0).onReadHook.set(() -> {
                readEntered.countDown();
                try {
                    releaseRead.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });

            final AtomicReference<VramChunkTierCache.VramCachedChunk> stalledReadResult = new AtomicReference<>();
            final Thread reader = new Thread(() -> stalledReadResult.set(cache.tryRead("minecraft:overworld", 0, 0)));
            reader.start();
            assertTrue(readEntered.await(5, TimeUnit.SECONDS), "Stalled reader did not enter readSlice");

            // Attempt to wrap onto slab 0 while reader is stalled (> 2ms drain timeout) -> must fail closed
            assertFalse(
                cache.putCleanFrame("minecraft:overworld", 8, 0, sampleFrame(8, 1500, dict), sampleMeta(8, 0, 8L)),
                "Wrap onto slab with stalled reader must abort"
            );
            assertEquals(1L, cache.slabRotations(), "Aborted wrap must not increment slabRotations");

            backend.handles.get(0).onReadHook.set(null);
            releaseRead.countDown();
            reader.join(5_000L);
            assertNotNull(stalledReadResult.get(), "In-flight reader must still complete cleanly");

            // All 4 entries in slab 0 must still be readable (generation must NOT have been bumped on aborted wrap)
            for (int i = 0; i < 4; i++) {
                final VramChunkTierCache.VramCachedChunk hit = cache.tryRead("minecraft:overworld", i, 0);
                assertNotNull(hit, "Chunk (" + i + ", 0) in slab 0 must remain valid after aborted wrap");
                assertEquals(i, hit.meta().lastUpdateTick());
            }
        }
    }
}
