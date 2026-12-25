package dev.leafcraft.goldleaf.nativeaccel;

import dev.leafcraft.goldleaf.compute.DisjointMassExplosionCoordinator;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaSectionPackKernel;
import dev.leafcraft.goldleaf.compute.MassExplosionRaycastKernel;
import dev.leafcraft.goldleaf.compute.RegionEntitySlabState;
import dev.leafcraft.goldleaf.compute.RegionEntityTrackerSlab;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import dev.leafcraft.goldleaf.worldgen.GpuLightEngine;
import io.papermc.paper.spi.PaperWorldgenSpi;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 regression tests verifying deterministic native allocation, direct-memory bypass,
 * pooled explosion/autosave buffers, isolated GPU light wave slices, and leak-free entity slabs
 * ({@code goldleaf-ADR-027}, {@code goldleaf-ADR-028}, {@code goldleaf-ADR-030},
 * {@code goldleaf-ADR-035}, {@code S-002}, {@code S-004}).
 */
class NativeOffHeapAllocatorAndGcFixesTest {

    @AfterEach
    void cleanupPools() {
        MassExplosionRaycastKernel.shutdownPool();
        LcaSectionPackKernel.shutdownPool();
        RegionEntitySlabState.shutdownAll();
        RegionEntityTrackerSlab.shutdownAll();
    }

    private static long directPoolUsedBytes() {
        for (final BufferPoolMXBean bean : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if ("direct".equals(bean.getName())) {
                return bean.getMemoryUsed();
            }
        }
        return -1L;
    }

    @Test
    void nativeOffHeapAllocatorAlignsZeroInitializesAndFreesIdempotently() {
        final long beforeLive = NativeOffHeapAllocator.liveAllocatedBytes();

        final NativeOffHeapAllocator.NativeBlock block4K =
            NativeOffHeapAllocator.allocateZeroed(256L * 1024L, 4096L, true);
        assertEquals(0L, block4K.segment().address() & 4095L, "4 KiB alignment must hold");
        assertEquals(256L * 1024L, block4K.capacityBytes());
        assertEquals((byte) 0, block4K.segment().get(ValueLayout.JAVA_BYTE, 0L));
        assertEquals((byte) 0, block4K.segment().get(ValueLayout.JAVA_BYTE, 256L * 1024L - 1L));
        final ByteBuffer bb = block4K.asByteBuffer();
        assertTrue(bb.isDirect(), "asByteBuffer() must return a direct ByteBuffer");
        assertEquals(ByteOrder.LITTLE_ENDIAN, bb.order());
        assertEquals(256 * 1024, bb.capacity());

        block4K.freeNow();
        assertTrue(block4K.isFreed());
        block4K.freeNow(); // idempotent second free must be a no-op
        assertEquals(beforeLive, NativeOffHeapAllocator.liveAllocatedBytes(), "Live bytes must return to baseline");

        // SegmentPool recycling, cap enforcement, and drainAll
        final NativeOffHeapAllocator.SegmentPool pool = new NativeOffHeapAllocator.SegmentPool(
            4096L, 65536L, 2, 131072L, 4096L
        );
        final NativeOffHeapAllocator.NativeBlock a = pool.acquire(5000L);
        assertEquals(8192L, a.capacityBytes());
        pool.release(a);
        assertEquals(8192L, pool.pooledBytes());
        final NativeOffHeapAllocator.NativeBlock recycled = pool.acquire(6000L);
        assertSame(a, recycled, "Pool must recycle matching power-of-two bucket");
        assertEquals(0L, pool.pooledBytes());

        // Excess beyond maxRetainedPerBucket must free immediately
        final NativeOffHeapAllocator.NativeBlock b = pool.acquire(8192L);
        final NativeOffHeapAllocator.NativeBlock c = pool.acquire(8192L);
        pool.release(recycled);
        pool.release(b);
        pool.release(c);
        assertTrue(c.isFreed(), "Block exceeding maxRetainedPerBucket must be freed immediately");
        assertEquals(16384L, pool.pooledBytes());

        pool.drainAll();
        assertEquals(0L, pool.pooledBytes());
        assertTrue(recycled.isFreed());
        assertTrue(b.isFreed());
        assertEquals(beforeLive, NativeOffHeapAllocator.liveAllocatedBytes());
    }

    @Test
    void nativeOffHeapAllocatorTracksFreedBytesAndRateLimitsMallocTrim() {
        // Fail-closed validation (S-004)
        boolean threwMinBytes = false;
        try {
            NativeOffHeapAllocator.maybeTrimNativeHeap(-1L, 0L, System.nanoTime());
        } catch (final IllegalArgumentException expected) {
            threwMinBytes = true;
        }
        assertTrue(threwMinBytes, "Negative minFreedBytes must fail closed");

        boolean threwMinInterval = false;
        try {
            NativeOffHeapAllocator.maybeTrimNativeHeap(0L, -1L, System.nanoTime());
        } catch (final IllegalArgumentException expected) {
            threwMinInterval = true;
        }
        assertTrue(threwMinInterval, "Negative minIntervalNanos must fail closed");

        // Allocate and free a 64 KiB block to bump freedBytesSinceLastTrim
        final long baseTime = System.nanoTime() + TimeUnit.SECONDS.toNanos(60L);
        NativeOffHeapAllocator.trimNativeHeapNow();
        assertEquals(0L, NativeOffHeapAllocator.freedBytesSinceLastTrim());

        final NativeOffHeapAllocator.NativeBlock blk =
            NativeOffHeapAllocator.allocateZeroed(65_536L, 64L, false);
        blk.freeNow();
        assertTrue(
            NativeOffHeapAllocator.freedBytesSinceLastTrim() >= 65_536L,
            "freeNow() must accumulate freedBytesSinceLastTrim"
        );

        final long trimsBefore = NativeOffHeapAllocator.totalNativeTrims();
        // Below freed-byte threshold -> must not trim
        assertFalse(
            NativeOffHeapAllocator.maybeTrimNativeHeap(16L * 1024L * 1024L, 0L, baseTime),
            "Trim must not fire below minFreedBytes threshold"
        );
        assertEquals(trimsBefore, NativeOffHeapAllocator.totalNativeTrims());

        if (NativeOffHeapAllocator.isNativeTrimSupported()) {
            assertTrue(
                NativeOffHeapAllocator.maybeTrimNativeHeap(32_768L, TimeUnit.SECONDS.toNanos(5L), baseTime),
                "Trim must fire once freed bytes and interval thresholds are met"
            );
            assertEquals(trimsBefore + 1L, NativeOffHeapAllocator.totalNativeTrims());
            assertEquals(0L, NativeOffHeapAllocator.freedBytesSinceLastTrim());

            // Free again and verify interval rate-limiting suppresses immediate repeat trim
            final NativeOffHeapAllocator.NativeBlock blk2 =
                NativeOffHeapAllocator.allocateZeroed(65_536L, 64L, false);
            blk2.freeNow();
            assertFalse(
                NativeOffHeapAllocator.maybeTrimNativeHeap(
                    32_768L, TimeUnit.SECONDS.toNanos(5L), baseTime + TimeUnit.SECONDS.toNanos(1L)
                ),
                "Trim must respect minIntervalNanos rate limit"
            );
            assertTrue(
                NativeOffHeapAllocator.maybeTrimNativeHeap(
                    32_768L, TimeUnit.SECONDS.toNanos(5L), baseTime + TimeUnit.SECONDS.toNanos(6L)
                ),
                "Trim must fire once minIntervalNanos elapses"
            );
            assertEquals(trimsBefore + 2L, NativeOffHeapAllocator.totalNativeTrims());
        }
    }

    @Test
    void activePinnedArenaCpuFallbackBypassesJvmDirectPoolAndFreesDeterministically() {
        final long directBefore = directPoolUsedBytes();
        final long nativeBefore = NativeOffHeapAllocator.liveAllocatedBytes();

        final int slabBytes = 4 * 1024 * 1024;
        final int expectedCpuSlabBytes = 2 * 1024 * 1024; // ADR-062: CPU residency slabs cap at 2 MiB
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(slabBytes, 16L * 1024L * 1024L, 2);
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(-1, 4096);
        try {
            assertFalse(slab.isPinned());
            assertTrue(slab.buffer().isDirect());
            assertEquals(expectedCpuSlabBytes, slab.capacity());
            assertEquals(
                directBefore,
                directPoolUsedBytes(),
                "CPU-fallback ActiveSlab must not reserve JVM DirectByteBuffer Bits memory"
            );
            assertTrue(
                NativeOffHeapAllocator.liveAllocatedBytes() >= nativeBefore + expectedCpuSlabBytes,
                "CPU-fallback ActiveSlab must allocate via NativeOffHeapAllocator"
            );
        } finally {
            slab.retire();
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }

        assertEquals(0L, arena.liveOffHeapBytes());
        assertEquals(
            nativeBefore,
            NativeOffHeapAllocator.liveAllocatedBytes(),
            "Evicting pooled CPU-fallback slab must deterministically free native memory immediately"
        );
    }

    @Test
    void massExplosionPooledBatchMatchesLegacyBitExactlyAndSupportsOversizedScratch() {
        final int sx = 16;
        final int sy = 16;
        final int sz = 16;
        final int vol = sx * sy * sz;
        final float[] exactRes = new float[vol];
        Arrays.fill(exactRes, MassExplosionRaycastKernel.AIR_RESISTANCE);
        exactRes[(8 * sz + 8) * sx + 10] = 6.0f;

        // Oversized reusable scratch array (as used by GoldLeafExplosionTickBatcher)
        final float[] oversizedRes = new float[vol * 2];
        Arrays.fill(oversizedRes, 99.0f);
        System.arraycopy(exactRes, 0, oversizedRes, 0, vol);

        final List<MassExplosionRaycastKernel.ExplosionSpec> wave = List.of(
            new MassExplosionRaycastKernel.ExplosionSpec(8.0f, 8.0f, 8.0f, 4.0f, 123456)
        );

        final MassExplosionRaycastKernel.PackedBatch legacy =
            MassExplosionRaycastKernel.packBatch(sx, sy, sz, exactRes, wave);
        final ByteBuffer legacyOut = ByteBuffer.allocate(legacy.outputBytes()).order(ByteOrder.LITTLE_ENDIAN);
        MassExplosionRaycastKernel.executeCpu(legacy.inputBuffer(), null, legacyOut, legacy.params(), legacy.globalWorkItems());

        final long directBefore = directPoolUsedBytes();
        for (int i = 0; i < 50; i++) {
            try (MassExplosionRaycastKernel.PooledPackedBatch pooled =
                     MassExplosionRaycastKernel.packBatchPooled(sx, sy, sz, oversizedRes, wave)) {
                final MassExplosionRaycastKernel.PackedBatch b = pooled.batch();
                assertTrue(b.inputBuffer().isDirect());
                assertTrue(b.outputBuffer().isDirect());
                MassExplosionRaycastKernel.executeCpu(b.inputBuffer(), null, b.outputBuffer(), b.params(), b.globalWorkItems());
                assertEquals(
                    MassExplosionRaycastKernel.unpackDestroyedVoxels(legacyOut, sx, sy, sz),
                    b.decodeDestroyedVoxels(),
                    "Pooled explosion batch must match legacy output bit-exactly"
                );
            }
        }
        assertEquals(directBefore, directPoolUsedBytes(), "Pooled explosion batches must not touch JVM direct pool");

        // Verify two concurrently open pooled leases never alias each other
        try (MassExplosionRaycastKernel.PooledPackedBatch p1 =
                 MassExplosionRaycastKernel.packBatchPooled(sx, sy, sz, exactRes, wave);
             MassExplosionRaycastKernel.PooledPackedBatch p2 =
                 MassExplosionRaycastKernel.packBatchPooled(sx, sy, sz, exactRes, wave)) {
            assertNotSame(p1.batch().inputBuffer(), p2.batch().inputBuffer());
            assertNotSame(p1.batch().outputBuffer(), p2.batch().outputBuffer());
            assertNotEqualsAddress(p1.batch().inputBuffer(), p2.batch().inputBuffer());
        }

        // Verify DisjointMassExplosionCoordinator accepts oversized scratch arrays via packBatchPooled
        final DisjointMassExplosionCoordinator.WaveResult res = DisjointMassExplosionCoordinator.executeDisjointWave(
            sx, sy, sz, oversizedRes, wave, GoldLeafWorkloadArbiter.global(), null, null, System.nanoTime()
        );
        assertNotNull(res);
        assertEquals(1, res.explosions().size());
    }

    private static void assertNotEqualsAddress(final ByteBuffer a, final ByteBuffer b) {
        final long addrA = MemorySegment.ofBuffer(a).address();
        final long addrB = MemorySegment.ofBuffer(b).address();
        assertFalse(addrA == addrB, "Concurrent pooled direct buffers must never alias");
    }

    @Test
    void lcaSectionPackPooledBatchMatchesLegacyBitExactlyWithZeroDirectPoolChurn() {
        final byte[] ords = new byte[LcaSectionPackKernel.SECTION_VOXELS];
        for (int i = 0; i < ords.length; i++) {
            ords[i] = (byte) ((i < 256) ? 1 : 0);
        }
        final int[] palIds = new int[] { 0, 1 };
        final List<LcaSectionPackKernel.SectionInput> batch = List.of(
            new LcaSectionPackKernel.SectionInput(ords, palIds),
            new LcaSectionPackKernel.SectionInput(ords, palIds)
        );

        final LcaSectionPackKernel.PackedBatch legacy = LcaSectionPackKernel.packBatch(batch);
        LcaSectionPackKernel.executeCpu(
            legacy.inputBuffer(), null, legacy.outputBuffer(), legacy.params(), legacy.globalWorkItems()
        );
        final LcaSectionPackKernel.DecodedSection legacyDec =
            LcaSectionPackKernel.decodeSection(legacy.outputBuffer(), 0, palIds);

        final long directBefore = directPoolUsedBytes();
        for (int i = 0; i < 50; i++) {
            try (LcaSectionPackKernel.PooledPackedBatch pooled = LcaSectionPackKernel.packBatchPooled(batch)) {
                final LcaSectionPackKernel.PackedBatch pb = pooled.batch();
                LcaSectionPackKernel.executeCpu(
                    pb.inputBuffer(), null, pb.outputBuffer(), pb.params(), pb.globalWorkItems()
                );
                final LcaSectionPackKernel.DecodedSection pooledDec =
                    LcaSectionPackKernel.decodeSection(pb.outputBuffer(), 0, palIds);
                assertEquals(legacyDec.outMode(), pooledDec.outMode());
                assertEquals(legacyDec.uniformStateId(), pooledDec.uniformStateId());
                if (legacyDec.lcaSection() != null) {
                    assertNotNull(pooledDec.lcaSection());
                    final int[] legOrds = new int[LcaSectionPackKernel.SECTION_VOXELS];
                    final int[] poolOrds = new int[LcaSectionPackKernel.SECTION_VOXELS];
                    legacyDec.lcaSection().materializeOrdinals(legOrds);
                    pooledDec.lcaSection().materializeOrdinals(poolOrds);
                    assertArrayEquals(legOrds, poolOrds);
                }
            }
        }
        assertEquals(directBefore, directPoolUsedBytes(), "Pooled autosave pack must not touch JVM direct pool");
    }

    @Test
    void regionEntitySlabsGrowCloseAndCollectOnIsolatedRegionUnloadWithoutLeak() throws Exception {
        // Growth and normal close on tracker slab
        final RegionEntityTrackerSlab tracker = new RegionEntityTrackerSlab();
        assertEquals(512, tracker.ensureCapacity(100));
        assertEquals(2048, tracker.ensureCapacity(1500));
        tracker.writeRecord(0, 10.0, 64.0, 10.0, 10.0, 64.0, 10.0, 0f, 0f, 0f, (byte) 0, (byte) 0, (byte) 0);
        tracker.writeRecord(1, 20.0, 64.0, 10.0, 10.0, 64.0, 10.0, 0f, 0f, 0f, (byte) 0, (byte) 0, (byte) 0);
        assertTrue(tracker.evaluateBatch(2));
        assertEquals((byte) 0, tracker.readFlags(0));
        assertTrue((tracker.readFlags(1) & RegionEntityTrackerSlab.FLAG_POS_CHANGED) != 0);
        tracker.close();
        assertTrue(tracker.isClosed());
        tracker.close(); // idempotent

        // Verify isolated unloaded instances (never closed) are NOT pinned by static strong sets
        final List<WeakReference<RegionEntitySlabState>> stateRefs = new ArrayList<>();
        final List<WeakReference<RegionEntityTrackerSlab>> trackerRefs = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            final RegionEntitySlabState s = new RegionEntitySlabState(512);
            final RegionEntityTrackerSlab t = new RegionEntityTrackerSlab();
            t.ensureCapacity(512);
            stateRefs.add(new WeakReference<>(s));
            trackerRefs.add(new WeakReference<>(t));
        }

        for (int attempt = 0; attempt < 8; attempt++) {
            System.gc();
            Thread.sleep(25L);
            boolean allCleared = true;
            for (final WeakReference<RegionEntitySlabState> r : stateRefs) {
                if (r.get() != null) {
                    allCleared = false;
                    break;
                }
            }
            if (allCleared) {
                for (final WeakReference<RegionEntityTrackerSlab> r : trackerRefs) {
                    if (r.get() != null) {
                        allCleared = false;
                        break;
                    }
                }
            }
            if (allCleared) {
                break;
            }
        }

        for (final WeakReference<RegionEntitySlabState> r : stateRefs) {
            assertNull(r.get(), "Unclosed RegionEntitySlabState must not be strongly retained after region unload");
        }
        for (final WeakReference<RegionEntityTrackerSlab> r : trackerRefs) {
            assertNull(r.get(), "Unclosed RegionEntityTrackerSlab must not be strongly retained after region unload");
        }
    }

    @Test
    void gpuLightEngineWaveReturnsPerChunkIsolatedBuffers() throws Exception {
        if (!GoldLeafOpenClBridge.isAvailable()) {
            return;
        }
        try (GpuLightEngine engine = new GpuLightEngine(0, null)) {
            if (engine.ensureCompiledBlocking() == null) {
                return;
            }
            final int activeSections = 8;
            final byte[] voxels = new byte[activeSections * 4096];
            // Solid bedrock floor in bottom layer so bottom-leak fallback does not trigger
            Arrays.fill(voxels, 0, 256, (byte) 15);
            final List<CompletableFuture<PaperWorldgenSpi.PrecomputedChunkLight>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(engine.submitPackedForTest(voxels, activeSections, true));
            }
            final List<PaperWorldgenSpi.PrecomputedChunkLight> results = new ArrayList<>();
            for (final CompletableFuture<PaperWorldgenSpi.PrecomputedChunkLight> f : futures) {
                final PaperWorldgenSpi.PrecomputedChunkLight res = f.get(10L, TimeUnit.SECONDS);
                assertNotNull(res);
                assertEquals(activeSections, res.activeSections());
                assertEquals(0, res.secFlagsOffset(), "Per-chunk slice must have offset 0");
                assertEquals(0, res.skyNibblesOffset(), "Per-chunk slice must have offset 0");
                assertEquals(0, res.blkNibblesOffset(), "Per-chunk slice must have offset 0");
                assertEquals(activeSections, res.secFlags().length, "secFlags must not share wave-wide array");
                assertEquals(activeSections * 2048, res.skyNibbles().length, "skyNibbles must not share wave-wide array");
                assertNotNull(res.blkNibbles());
                assertEquals(activeSections * 2048, res.blkNibbles().length, "blkNibbles must not share wave-wide array");
                results.add(res);
            }
            assertNotSame(results.get(0).skyNibbles(), results.get(1).skyNibbles());
            assertNotSame(results.get(0).blkNibbles(), results.get(1).blkNibbles());
        }
    }

    @Test
    void globalCasLedgerEnforcesHardCapUnder16ThreadContentionWithoutOvershoot() throws Exception {
        final long baseline = NativeOffHeapAllocator.totalReservedOffHeapBytes();
        final long capDelta = 16L * 1024L * 1024L;
        final long hardCap = baseline + capDelta;
        final NativeOffHeapAllocator.SegmentPool pool = new NativeOffHeapAllocator.SegmentPool(
            64L * 1024L, 256L * 1024L, 4, 2L * 1024L * 1024L, 64L
        );
        final LongConsumer poolReclaimHook = pool::trimIdleBytes;
        NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(hardCap);
        NativeOffHeapAllocator.resetBudgetTelemetryForTest();
        NativeOffHeapAllocator.registerReclaimHook(poolReclaimHook);
        final ExecutorService exec = Executors.newFixedThreadPool(16);
        try {
            final CountDownLatch readyGate = new CountDownLatch(16);
            final CountDownLatch startGate = new CountDownLatch(1);
            final Phaser holdPhaser = new Phaser(16);
            final List<Callable<Integer>> workers = new ArrayList<>(16);
            for (int t = 0; t < 16; t++) {
                final int tid = t;
                workers.add(() -> {
                    readyGate.countDown();
                    startGate.await();
                    int spills = 0;
                    final List<NativeOffHeapAllocator.NativeBlock> blocks = new ArrayList<>();
                    final List<NativeOffHeapAllocator.ExternalReservation> tokens = new ArrayList<>();
                    boolean arrivedAtHold = false;
                    try {
                        for (int iter = 0; iter < 40; iter++) {
                            if ((iter + tid) % 3 == 0) {
                                final NativeOffHeapAllocator.ExternalReservation tok =
                                    NativeOffHeapAllocator.tryReserveExternalBytes(512L * 1024L);
                                if (tok != null) {
                                    tokens.add(tok);
                                } else {
                                    spills++;
                                }
                            } else if ((iter + tid) % 3 == 1) {
                                final NativeOffHeapAllocator.NativeBlock blk =
                                    NativeOffHeapAllocator.tryAllocateZeroed(256L * 1024L, 4096L, false);
                                if (blk != null) {
                                    blocks.add(blk);
                                } else {
                                    spills++;
                                }
                            } else {
                                final NativeOffHeapAllocator.NativeBlock blk =
                                    pool.tryAcquireBudgeted(64L * 1024L, 64L);
                                if (blk != null) {
                                    pool.release(blk);
                                } else {
                                    spills++;
                                }
                            }
                            if (blocks.size() > 6) {
                                blocks.remove(0).freeNow();
                            }
                            if (tokens.size() > 4) {
                                final NativeOffHeapAllocator.ExternalReservation tok = tokens.remove(0);
                                tok.close();
                                tok.close(); // idempotent double-close must not drift ledger
                            }
                        }
                        // Hold steady-state reservations across all 16 workers simultaneously so low-core CI runners
                        // cannot serialize worker lifecycles below the 16 MiB hard cap (16 * 3.5 MiB = 56 MiB > 16 MiB).
                        arrivedAtHold = true;
                        holdPhaser.arriveAndAwaitAdvance();
                    } finally {
                        if (!arrivedAtHold) {
                            holdPhaser.arriveAndDeregister();
                        }
                        for (final NativeOffHeapAllocator.NativeBlock b : blocks) {
                            b.freeNow();
                        }
                        for (final NativeOffHeapAllocator.ExternalReservation tok : tokens) {
                            tok.close();
                            tok.close();
                        }
                    }
                    return spills;
                });
            }
            final List<Future<Integer>> futures = new ArrayList<>(16);
            for (final Callable<Integer> w : workers) {
                futures.add(exec.submit(w));
            }
            assertTrue(readyGate.await(10L, TimeUnit.SECONDS), "All 16 workers must start before releasing startGate");
            startGate.countDown();
            int totalWorkerSpills = 0;
            for (final Future<Integer> f : futures) {
                totalWorkerSpills += f.get(30L, TimeUnit.SECONDS);
            }
            pool.drainAll();
            assertTrue(
                NativeOffHeapAllocator.peakReservedOffHeapBytes() <= hardCap,
                "Peak reserved bytes (" + NativeOffHeapAllocator.peakReservedOffHeapBytes()
                    + ") must never exceed hardCap (" + hardCap + ")"
            );
            assertTrue(totalWorkerSpills > 0, "16-thread contention must trigger fail-closed budget spills");
            assertTrue(NativeOffHeapAllocator.budgetSpills() > 0L, "Global spill telemetry must increment");
            assertEquals(
                baseline,
                NativeOffHeapAllocator.totalReservedOffHeapBytes(),
                "Reserved bytes must return strictly to baseline after releasing all blocks and tokens"
            );
        } finally {
            exec.shutdownNow();
            pool.drainAll();
            NativeOffHeapAllocator.unregisterReclaimHook(poolReclaimHook);
            NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(-1L);
            NativeOffHeapAllocator.resetBudgetTelemetryForTest();
        }
    }

    @Test
    void globalCasLedgerInvokesReclaimHooksBeforeSpillAndGuardsReentrancy() {
        final long baseline = NativeOffHeapAllocator.totalReservedOffHeapBytes();
        final long cap = baseline + (512L * 1024L);
        final NativeOffHeapAllocator.SegmentPool pool = new NativeOffHeapAllocator.SegmentPool(
            128L * 1024L, 256L * 1024L, 4, 512L * 1024L, 16L
        );
        final AtomicInteger hookCalls = new AtomicInteger();
        final LongConsumer hook = target -> {
            hookCalls.incrementAndGet();
            // Nested budgeted allocation inside reclaim hook must bypass recursive reclaim safely
            assertNull(NativeOffHeapAllocator.tryReserveExternalBytes(512L * 1024L));
            pool.trimIdleBytes(target);
        };
        NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(cap);
        NativeOffHeapAllocator.resetBudgetTelemetryForTest();
        NativeOffHeapAllocator.registerReclaimHook(hook);
        try {
            // Fill the 512 KiB budget with idle pooled blocks (zero live owners)
            final NativeOffHeapAllocator.NativeBlock b1 = pool.tryAcquireBudgeted(256L * 1024L);
            final NativeOffHeapAllocator.NativeBlock b2 = pool.tryAcquireBudgeted(256L * 1024L);
            assertNotNull(b1);
            assertNotNull(b2);
            pool.release(b1);
            pool.release(b2);
            assertEquals(512L * 1024L, pool.pooledBytes());
            assertTrue(NativeOffHeapAllocator.isOverGlobalBudget());

            // Fresh allocation should invoke reclaim hook, trim idle pool, and succeed
            final NativeOffHeapAllocator.ExternalReservation ext =
                NativeOffHeapAllocator.tryReserveExternalBytes(256L * 1024L);
            assertNotNull(ext, "Reclaim hook must free idle pooled blocks before failing closed");
            assertEquals(1, hookCalls.get(), "Reclaim hook must not recurse on nested allocation");
            assertEquals(256L * 1024L, pool.pooledBytes(), "trimIdleBytes must stop after freeing requested 256 KiB");
            assertEquals(baseline + (512L * 1024L), NativeOffHeapAllocator.totalReservedOffHeapBytes());
            ext.close();
            ext.close();
            assertTrue(ext.isReleased());
            assertEquals(baseline + (256L * 1024L), NativeOffHeapAllocator.totalReservedOffHeapBytes());
            pool.drainAll();
            assertEquals(baseline, NativeOffHeapAllocator.totalReservedOffHeapBytes());
        } finally {
            pool.drainAll();
            NativeOffHeapAllocator.unregisterReclaimHook(hook);
            NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(-1L);
            NativeOffHeapAllocator.resetBudgetTelemetryForTest();
        }
    }

    @Test
    void dedicatedGpuWriterHeadroomProtectsGpuReservationsAndSeparatesReclaimPriority() {
        final long baseline = NativeOffHeapAllocator.totalReservedOffHeapBytes();
        final long standardBand = 512L * 1024L;
        final long gpuHeadroom = 512L * 1024L;
        final long hardCap = baseline + standardBand + gpuHeadroom;

        final AtomicInteger standardReclaimCalls = new AtomicInteger();
        final AtomicInteger gpuReclaimCalls = new AtomicInteger();
        final LongConsumer hook = ignored -> {
            if (NativeOffHeapAllocator.isCurrentReclaimForGpuWriter()) {
                gpuReclaimCalls.incrementAndGet();
            } else {
                standardReclaimCalls.incrementAndGet();
            }
        };

        NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(hardCap);
        NativeOffHeapAllocator.setGpuWriterHeadroomOverrideBytes(gpuHeadroom);
        NativeOffHeapAllocator.resetBudgetTelemetryForTest();
        NativeOffHeapAllocator.registerReclaimHook(hook);
        NativeOffHeapAllocator.ExternalReservation std1 = null;
        NativeOffHeapAllocator.ExternalReservation gpu1 = null;
        NativeOffHeapAllocator.NativeBlock gpuBlock = null;
        try {
            assertEquals(gpuHeadroom, NativeOffHeapAllocator.effectiveGpuWriterHeadroomBytes());
            assertEquals(baseline + standardBand, NativeOffHeapAllocator.effectiveStandardOffHeapBudgetBytes());

            // Standard caller fills up to B - H, then fails closed without touching GPU headroom
            std1 = NativeOffHeapAllocator.tryReserveExternalBytes(standardBand);
            assertNotNull(std1);
            assertTrue(NativeOffHeapAllocator.isOverStandardBudget());
            assertFalse(NativeOffHeapAllocator.isOverGlobalBudget());
            assertNull(
                NativeOffHeapAllocator.tryReserveExternalBytes(64L * 1024L),
                "Standard reservation must not invade dedicated GPU writer headroom"
            );
            assertNull(
                NativeOffHeapAllocator.tryAllocateZeroed(64L * 1024L, 16L, false),
                "Standard NativeBlock allocation must not invade dedicated GPU writer headroom"
            );
            assertEquals(1, standardReclaimCalls.get(), "Standard saturation must trigger standard reclaim");
            assertEquals(0, gpuReclaimCalls.get(), "Standard saturation must not set GPU reclaim flag");

            // GPU writer succeeds cleanly inside [B - H, B] and never breaches hard cap B
            gpu1 = NativeOffHeapAllocator.tryReserveExternalBytesForGpuWriter(256L * 1024L);
            assertNotNull(gpu1, "GPU writer reservation must draw from dedicated headroom band");
            gpuBlock = NativeOffHeapAllocator.tryAllocateZeroedForGpuWriter(256L * 1024L, 16L, false);
            assertNotNull(gpuBlock, "GPU writer NativeBlock must draw from dedicated headroom band");
            assertTrue(NativeOffHeapAllocator.isOverGlobalBudget());
            assertEquals(hardCap, NativeOffHeapAllocator.totalReservedOffHeapBytes());

            // GPU writer fails closed above hard cap B and invokes GPU reclaim independently of standard cooldown
            assertNull(
                NativeOffHeapAllocator.tryReserveExternalBytesForGpuWriter(64L * 1024L),
                "GPU writer must still obey hard global ceiling B"
            );
            assertEquals(1, gpuReclaimCalls.get(), "GPU writer saturation must trigger GPU reclaim independently");
            assertTrue(
                NativeOffHeapAllocator.peakReservedOffHeapBytes() <= hardCap,
                "Peak reserved bytes must never exceed hardCap"
            );
        } finally {
            if (gpuBlock != null) {
                gpuBlock.freeNow();
            }
            if (gpu1 != null) {
                gpu1.close();
            }
            if (std1 != null) {
                std1.close();
            }
            NativeOffHeapAllocator.unregisterReclaimHook(hook);
            NativeOffHeapAllocator.setGpuWriterHeadroomOverrideBytes(-1L);
            NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(-1L);
            NativeOffHeapAllocator.resetBudgetTelemetryForTest();
        }
        assertEquals(baseline, NativeOffHeapAllocator.totalReservedOffHeapBytes());
    }
}
