package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ca.spottedleaf.moonrise.spi.OffHeapMemoryPressureSpi;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Deterministic unit and concurrency tests for {@link GhostViewRingTracker} and
 * {@link GhostChunkInvalidationRegistry} ({@code goldleaf-ADR-038}): opt-in defaults, config
 * validation, outer-ring eviction gating, hysteresis and velocity-cone recall, SplitMix64 section
 * epoch digesting and sentinel normalization, cross-region invalidation, single forget-packet
 * broadcast exit, and leak-free cleanup ({@code S-002}, {@code F-001}..{@code F-003}).
 */
public final class GhostViewRingTrackerTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static GhostViewRingTracker.Config enabledDefaults() {
        return new GhostViewRingTracker.Config(
            true,
            GhostViewRingTracker.DEFAULT_EVICT_MARGIN_BEYOND_SIM,
            GhostViewRingTracker.DEFAULT_RECALL_HYSTERESIS,
            GhostViewRingTracker.DEFAULT_MAX_EVICTIONS_PER_TICK,
            GhostViewRingTracker.DEFAULT_TRIGGER_HEAP_RATIO
        );
    }

    private static long chunkKey(final int x, final int z) {
        return (((long) z) << 32) | (x & 0xFFFF_FFFFL);
    }

    @Test
    void defaultsEnableGhostViewRingAndConfigRejectsInvalidBounds() {
        final GhostViewRingTracker.Config defaults = GhostViewRingTracker.Config.defaults();
        assertTrue(defaults.enabled(), "Ghost view ring defaults to enabled alongside DirectLcaVisualStreamer");
        assertEquals(2, defaults.evictMarginBeyondSim());
        assertEquals(1, defaults.recallHysteresis());
        assertEquals(32, defaults.maxEvictionsPerTick());
        assertEquals(0.60D, defaults.triggerHeapRatio(), 1e-9D);

        assertEquals(8, defaults.evictRadius(6));
        assertEquals(7, defaults.recallRadius(6));
        assertTrue(defaults.recallRadius(6) < defaults.evictRadius(6));

        // Even when recallHysteresis exceeds evictMarginBeyondSim, R_recall clamps at effectiveSim < R_evict
        final GhostViewRingTracker.Config wideHysteresis = new GhostViewRingTracker.Config(true, 1, 5, 8, 0.50D);
        assertEquals(7, wideHysteresis.evictRadius(6));
        assertEquals(6, wideHysteresis.recallRadius(6));
        assertTrue(wideHysteresis.recallRadius(6) < wideHysteresis.evictRadius(6));

        assertThrows(IllegalArgumentException.class, () ->
            new GhostViewRingTracker.Config(true, 0, 1, 8, 0.60D));
        assertThrows(IllegalArgumentException.class, () ->
            new GhostViewRingTracker.Config(true, 2, 0, 8, 0.60D));
        assertThrows(IllegalArgumentException.class, () ->
            new GhostViewRingTracker.Config(true, 2, 1, 0, 0.60D));
        assertThrows(IllegalArgumentException.class, () ->
            new GhostViewRingTracker.Config(true, 2, 1, 8, Double.NaN));
        assertThrows(IllegalArgumentException.class, () ->
            new GhostViewRingTracker.Config(true, 2, 1, 8, Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () ->
            new GhostViewRingTracker.Config(true, 2, 1, 8, -0.01D));
        assertThrows(IllegalArgumentException.class, () ->
            new GhostViewRingTracker.Config(true, 2, 1, 8, 1.01D));
    }

    @Test
    void evictionGatingEnforcesAllPreconditions() {
        final AtomicReference<GhostViewRingTracker.Config> cfgRef = new AtomicReference<>(
            new GhostViewRingTracker.Config(false, 2, 1, 32, 0.60D)
        );
        final GhostViewRingTracker tracker = new GhostViewRingTracker(cfgRef::get);

        // Disabled -> never evicts (neither clean nor fresh untouched)
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.90D, false, false, 0));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.15D, false, true, true, 0));

        cfgRef.set(enabledDefaults());
        // effectiveSim=6, evictMargin=2 -> R_evict=8; requires Chebyshev d > 8 (i.e. >= 9)
        assertTrue(tracker.shouldEvictToGhost(9, 0, 6, 0.60D, false, false, 0));
        assertTrue(tracker.shouldEvictToGhost(-9, 3, 6, 0.85D, false, false, 31));
        assertTrue(tracker.shouldEvictToGhost(0, -12, 6, 1.00D, false, false, 0));

        // Distance <= R_evict must not evict
        assertFalse(tracker.shouldEvictToGhost(8, 8, 6, 0.90D, false, false, 0));
        assertFalse(tracker.shouldEvictToGhost(6, 0, 6, 0.90D, false, false, 0));

        // Heap ratio below threshold or non-finite fails closed for already-persisted chunks
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.59D, false, false, 0));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, Double.NaN, false, false, 0));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, Double.POSITIVE_INFINITY, false, false, 0));

        // Non-player tickets or player-modified unsaved chunk must block eviction
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.90D, true, false, 0));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.90D, false, true, 0));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.90D, false, true, false, 0));

        // Freshly generated untouched outer-ring chunk evicts post-send into off-tick .lca unload
        // even when isUnsaved=true and tenured heap is low (0.15 < 0.60), while still respecting
        // distance margin, non-player tickets, and per-tick budget.
        assertTrue(tracker.shouldEvictToGhost(9, 0, 6, 0.15D, false, true, true, 0));
        assertFalse(tracker.shouldEvictToGhost(8, 0, 6, 0.15D, false, true, true, 0));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.15D, true, true, true, 0));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.15D, false, true, true, 32));

        // Per-tick budget exhausted or negative fails closed (normal heap ratio < 0.80 uses base cap 32)
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.70D, false, false, 32));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.70D, false, false, 33));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.90D, false, false, -1));

        // High/critical heap pressure scales effective per-tick cap (4x at >= 0.80, 8x capped at 256 at >= 0.88)
        assertEquals(32, GhostViewRingTracker.effectiveMaxEvictionsPerTick(enabledDefaults(), 0.79D));
        assertEquals(128, GhostViewRingTracker.effectiveMaxEvictionsPerTick(enabledDefaults(), 0.80D));
        assertEquals(256, GhostViewRingTracker.effectiveMaxEvictionsPerTick(enabledDefaults(), 0.88D));
        assertTrue(tracker.shouldEvictToGhost(10, 0, 6, 0.82D, false, false, 127));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.82D, false, false, 128));
        assertTrue(tracker.shouldEvictToGhost(10, 0, 6, 0.90D, false, false, 255));
        assertFalse(tracker.shouldEvictToGhost(10, 0, 6, 0.90D, false, false, 256));

        // GoldLeafSectionLifecycleManager GPU batch direct-slab gate respects off-heap budget (S-002)
        final dev.leafcraft.goldleaf.config.GoldLeafConfig glCfg = dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults();
        glCfg.compute.arbiter.autosaveLcaPackDirectSlab = true;
        assertTrue(GoldLeafSectionLifecycleManager.shouldUseDirectSlabForGpuBatch(glCfg, false));
        assertFalse(GoldLeafSectionLifecycleManager.shouldUseDirectSlabForGpuBatch(glCfg, true));
        glCfg.compute.arbiter.autosaveLcaPackDirectSlab = false;
        assertFalse(GoldLeafSectionLifecycleManager.shouldUseDirectSlabForGpuBatch(glCfg, false));
        assertEquals(256, GoldLeafSectionLifecycleManager.MAX_PENDING_GPU_BATCH);
    }

    @Test
    void hysteresisAndVelocityConeRecallPreventThrashingAndFailClosed() {
        final GhostViewRingTracker tracker = new GhostViewRingTracker(enabledDefaults());
        // effectiveSim=6, R_evict=8, R_recall=7

        // Inside or on R_recall -> always recalls regardless of motion
        assertTrue(tracker.shouldRecallFromGhost(7, 0, 6, 0.0D, 0.0D, false));
        assertTrue(tracker.shouldRecallFromGhost(-7, 7, 6, 0.0D, 0.0D, false));
        assertTrue(tracker.shouldRecallFromGhost(0, 0, 6, Double.NaN, Double.NaN, false));

        // Between R_recall (7) and R_evict (8): stationary does NOT recall (hysteresis deadband)
        assertFalse(tracker.shouldRecallFromGhost(8, 0, 6, 1.0D, 0.0D, false));
        assertFalse(tracker.shouldRecallFromGhost(8, 0, 6, 0.0D, 0.0D, true));

        // Moving fast along +X: forward cone (cos >= 0.5) at d == R_evict recalls proactively
        assertTrue(tracker.shouldRecallFromGhost(8, 0, 6, 1.0D, 0.0D, true));
        assertTrue(tracker.shouldRecallFromGhost(8, 4, 6, 1.0D, 0.0D, true)); // cos ~ 0.894 >= 0.5
        assertTrue(tracker.shouldRecallFromGhost(8, -4, 6, 1.0D, 0.0D, true));

        // Trailing wake and perpendicular chunks at d == R_evict do NOT recall
        assertFalse(tracker.shouldRecallFromGhost(-8, 0, 6, 1.0D, 0.0D, true));
        assertFalse(tracker.shouldRecallFromGhost(0, 8, 6, 1.0D, 0.0D, true));
        assertFalse(tracker.shouldRecallFromGhost(4, 8, 6, 1.0D, 0.0D, true)); // cos ~ 0.447 < 0.5

        // Outside R_evict (d >= 9) does NOT recall even in forward cone while moving fast
        assertFalse(tracker.shouldRecallFromGhost(9, 0, 6, 1.0D, 0.0D, true));

        // Non-finite or zero direction vectors fail closed to symmetric R_recall
        assertFalse(tracker.shouldRecallFromGhost(8, 0, 6, Double.NaN, 0.0D, true));
        assertFalse(tracker.shouldRecallFromGhost(8, 0, 6, Double.POSITIVE_INFINITY, 0.0D, true));
        assertFalse(tracker.shouldRecallFromGhost(8, 0, 6, 0.0D, Double.NEGATIVE_INFINITY, true));
        assertFalse(tracker.shouldRecallFromGhost(8, 0, 6, 1e-9D, 0.0D, true));
    }

    @Test
    void sectionEpochDigestAndSentinelNormalizationPreservePacketSkipCorrectness() {
        final LevelChunkSection s0 = mock(LevelChunkSection.class);
        final LevelChunkSection s1 = mock(LevelChunkSection.class);
        final LevelChunkSection s2 = mock(LevelChunkSection.class);
        when(s0.paper$getSectionEpoch()).thenReturn(11);
        when(s1.paper$getSectionEpoch()).thenReturn(22);
        when(s2.paper$getSectionEpoch()).thenReturn(33);

        final LevelChunk chunk = mock(LevelChunk.class);
        when(chunk.getSections()).thenReturn(new LevelChunkSection[] { s0, s1, s2 });

        final long d1 = GhostViewRingTracker.computeSectionEpochDigest(chunk);
        final long d2 = GhostViewRingTracker.computeSectionEpochDigest(chunk);
        assertEquals(d1, d2);
        assertNotEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT, d1);
        assertNotEquals(GhostViewRingTracker.INVALIDATED_SENTINEL, d1);
        assertEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT,
            GhostViewRingTracker.computeSectionEpochDigest((LevelChunk) null));

        // Mutating a single section epoch changes the digest
        when(s1.paper$getSectionEpoch()).thenReturn(23);
        final long dMutated = GhostViewRingTracker.computeSectionEpochDigest(chunk);
        assertNotEquals(d1, dMutated);

        final GhostViewRingTracker tracker = new GhostViewRingTracker(enabledDefaults());
        final long key = chunkKey(10, -4);
        assertTrue(tracker.markGhosted(key, d1));
        assertFalse(tracker.markGhosted(key, d1)); // already ghosted -> updates digest, no double eviction count
        assertTrue(tracker.isGhosted(key));
        assertEquals(1, tracker.ghostedCount());
        assertEquals(1L, tracker.evictionCount());

        // Recall with unchanged digest -> skip resend
        final long recalled = tracker.pollRecallDigest(key);
        assertEquals(d1, recalled);
        assertFalse(tracker.isGhosted(key));
        assertEquals(1L, tracker.recallCount());
        assertTrue(tracker.canSkipChunkPacketResend(recalled, d1));
        assertEquals(1L, tracker.resendSkippedCount());
        assertFalse(tracker.canSkipChunkPacketResend(recalled, dMutated));
        assertEquals(1L, tracker.resendSkippedCount());

        // Sentinel collision normalization: raw digests equal to Long.MIN_VALUE or Long.MIN_VALUE + 1L
        final long keySentinelA = chunkKey(20, 1);
        final long keySentinelB = chunkKey(20, 2);
        assertTrue(tracker.markGhosted(keySentinelA, Long.MIN_VALUE));
        assertTrue(tracker.markGhosted(keySentinelB, Long.MIN_VALUE + 1L));

        final long recalledA = tracker.pollRecallDigest(keySentinelA);
        final long recalledB = tracker.pollRecallDigest(keySentinelB);
        assertNotEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT, recalledA);
        assertNotEquals(GhostViewRingTracker.INVALIDATED_SENTINEL, recalledA);
        assertNotEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT, recalledB);
        assertNotEquals(GhostViewRingTracker.INVALIDATED_SENTINEL, recalledB);
        assertNotEquals(recalledA, recalledB);

        assertTrue(tracker.canSkipChunkPacketResend(recalledA, Long.MIN_VALUE));
        assertTrue(tracker.canSkipChunkPacketResend(recalledB, Long.MIN_VALUE + 1L));
        assertFalse(tracker.canSkipChunkPacketResend(GhostViewRingTracker.INVALIDATED_OR_ABSENT, Long.MIN_VALUE));
        assertFalse(tracker.canSkipChunkPacketResend(GhostViewRingTracker.INVALIDATED_SENTINEL, Long.MIN_VALUE + 1L));
    }

    @Test
    void localInvalidationKeepsChunkGhostedForForgetPacketButForcesResendOnRecall() {
        final GhostViewRingTracker tracker = new GhostViewRingTracker(enabledDefaults());
        final long keyRecall = chunkKey(12, 12);
        final long keyForget = chunkKey(13, 13);
        final long digest = GhostViewRingTracker.computeSectionEpochDigest(new int[] { 1, 2, 3, 4 });

        assertTrue(tracker.markGhosted(keyRecall, digest));
        assertTrue(tracker.markGhosted(keyForget, digest));

        assertTrue(tracker.invalidateDigest(keyRecall));
        assertFalse(tracker.invalidateDigest(keyRecall)); // idempotent, no double count
        assertFalse(tracker.invalidateDigest(chunkKey(99, 99)));
        assertTrue(tracker.isGhosted(keyRecall));
        assertEquals(1L, tracker.invalidationCount());

        // Recalling locally invalidated chunk returns INVALIDATED_OR_ABSENT -> forces full resend
        final long recalled = tracker.pollRecallDigest(keyRecall);
        assertEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT, recalled);
        assertFalse(tracker.canSkipChunkPacketResend(recalled, digest));
        assertEquals(0L, tracker.resendSkippedCount());

        // Locally invalidated chunk exiting broadcast view still emits one forget packet (true once)
        assertTrue(tracker.invalidateDigest(keyForget));
        assertTrue(tracker.isGhosted(keyForget));
        assertTrue(tracker.onLeaveBroadcastView(keyForget));
        assertFalse(tracker.onLeaveBroadcastView(keyForget));
        assertFalse(tracker.isGhosted(keyForget));
    }

    @Test
    void crossViewerMutationViaRegistryInvalidatesAndCleansUpWithoutLeaks() throws Exception {
        final GhostChunkInvalidationRegistry registry = new GhostChunkInvalidationRegistry();
        final GhostViewRingTracker viewerA = new GhostViewRingTracker(enabledDefaults(), registry, 101L);
        final GhostViewRingTracker viewerB = new GhostViewRingTracker(enabledDefaults(), registry, 202L);

        final long sharedChunk = chunkKey(15, -7);
        final long privateChunkA = chunkKey(16, -7);
        final long digest = GhostViewRingTracker.computeSectionEpochDigest(new int[] { 5, 6, 7 });

        assertTrue(viewerA.markGhosted(sharedChunk, digest));
        assertTrue(viewerA.markGhosted(privateChunkA, digest));
        assertTrue(viewerB.markGhosted(sharedChunk, digest));

        assertEquals(2, registry.trackedChunkCount());
        assertEquals(2, registry.trackedViewerCount());
        assertEquals(2, registry.viewerCountForChunk(sharedChunk));
        assertEquals(0, registry.onChunkMutated(chunkKey(999, 999))); // fast path on unghosted chunk

        // Simulate Region B mutating sharedChunk from another thread
        final AtomicInteger mutatedCount = new AtomicInteger(-1);
        final Thread regionB = new Thread(() -> mutatedCount.set(registry.onChunkMutated(sharedChunk)), "region-b-sim");
        regionB.start();
        regionB.join(5_000L);
        assertEquals(2, mutatedCount.get());
        assertTrue(registry.isInvalidated(101L, sharedChunk));
        assertTrue(registry.isInvalidated(202L, sharedChunk));
        assertFalse(registry.isInvalidated(101L, privateChunkA));
        assertTrue(viewerA.isInvalidated(sharedChunk), "Viewer A must observe cross-region invalidation immediately for live recall");
        assertTrue(viewerB.isInvalidated(sharedChunk), "Viewer B must observe cross-region invalidation immediately for live recall");
        assertTrue(viewerA.hasAnyInvalidated(), "Stationary viewer O(1) invalidation wake-up must trigger");
        assertTrue(viewerB.hasAnyInvalidated());
        assertFalse(viewerA.isInvalidated(privateChunkA));

        // Viewer A recalls sharedChunk -> sees invalidation -> must resend
        final long recalledA = viewerA.pollRecallDigest(sharedChunk);
        assertEquals(GhostViewRingTracker.INVALIDATED_OR_ABSENT, recalledA);
        assertFalse(viewerA.isInvalidated(sharedChunk), "Recalled chunk is no longer ghosted/invalidated");
        assertFalse(viewerA.hasAnyInvalidated(), "O(1) invalidation wake-up must clear once mutated chunk is recalled");
        assertFalse(viewerA.canSkipChunkPacketResend(recalledA, digest));
        assertEquals(1L, viewerA.invalidationCount());
        assertEquals(1, registry.viewerCountForChunk(sharedChunk)); // Viewer B still tracked

        // Viewer A recalls unmutated privateChunkA -> digest valid -> resend skipped
        final long recalledPrivate = viewerA.pollRecallDigest(privateChunkA);
        assertEquals(digest, recalledPrivate);
        assertTrue(viewerA.canSkipChunkPacketResend(recalledPrivate, digest));
        assertEquals(1L, viewerA.resendSkippedCount());
        assertFalse(registry.isChunkTracked(privateChunkA));

        // Viewer B leaves broadcast view for sharedChunk -> single forget packet + full registry cleanup
        assertTrue(viewerB.onLeaveBroadcastView(sharedChunk));
        assertFalse(viewerB.onLeaveBroadcastView(sharedChunk));
        assertEquals(0, registry.trackedChunkCount());
        assertEquals(0, registry.trackedViewerCount());

        // Verify clearAll() on disconnect / halo transfer releases all entries with zero leaks (S-002)
        for (int i = 0; i < 16; i++) {
            assertTrue(viewerA.markGhosted(chunkKey(30 + i, 0), digest));
        }
        assertEquals(16, viewerA.ghostedCount());
        assertEquals(16, registry.trackedChunkCount());
        assertEquals(1, registry.trackedViewerCount());

        final List<Long> visited = new ArrayList<>();
        viewerA.forEachGhostedChunk(visited::add);
        assertEquals(16, visited.size());

        assertEquals(16, viewerA.clearAll());
        assertEquals(0, viewerA.ghostedCount());
        assertEquals(0, viewerA.clearAll()); // idempotent, no double release
        assertEquals(0, registry.trackedChunkCount());
        assertEquals(0, registry.trackedViewerCount());
    }

    @Test
    void concurrentFoliaRegionStressOnInvalidationRegistryHasZeroLeaksAndZeroExceptions() throws Exception {
        final GhostChunkInvalidationRegistry registry = new GhostChunkInvalidationRegistry();
        final int viewerThreads = 6;
        final int mutatorThreads = 3;
        final int chunkSpace = 64;
        final int iterations = 800;

        final ExecutorService pool = Executors.newFixedThreadPool(viewerThreads + mutatorThreads);
        final CountDownLatch startGate = new CountDownLatch(1);
        final List<Future<?>> futures = new ArrayList<>();

        try {
            for (int v = 0; v < viewerThreads; v++) {
                final long viewerId = 1_000L + v;
                final GhostViewRingTracker tracker = new GhostViewRingTracker(enabledDefaults(), registry, viewerId);
                futures.add(pool.submit(() -> {
                    startGate.await();
                    for (int step = 0; step < iterations; step++) {
                        final long key = chunkKey((step + (int) viewerId) % chunkSpace, step & 3);
                        tracker.markGhosted(key, 42L + step);
                        if ((step & 3) == 0) {
                            tracker.pollRecallDigest(key);
                        } else if ((step & 3) == 1) {
                            tracker.onLeaveBroadcastView(key);
                        } else if ((step & 63) == 63) {
                            tracker.clearAll();
                        }
                    }
                    tracker.clearAll();
                    return null;
                }));
            }

            for (int m = 0; m < mutatorThreads; m++) {
                final int seed = m;
                futures.add(pool.submit(() -> {
                    startGate.await();
                    for (int step = 0; step < iterations * 2; step++) {
                        final long key = chunkKey((step * 7 + seed) % chunkSpace, step & 3);
                        registry.onChunkMutated(key);
                    }
                    return null;
                }));
            }

            startGate.countDown();
            for (final Future<?> f : futures) {
                f.get(30L, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5L, TimeUnit.SECONDS);
        }

        assertEquals(0, registry.trackedChunkCount(), "All chunk buckets must be reclaimed after viewer cleanup");
        assertEquals(0, registry.trackedViewerCount(), "All viewer buckets must be reclaimed after viewer cleanup");
    }

    @Test
    void unifiedOffHeapPressureSpiTriggersGhostEvictionAndScalesBurstCapWhenHeapIsLow() {
        OffHeapMemoryPressureSpi.resetDefault();
        assertEquals(0.0D, OffHeapMemoryPressureSpi.globalOccupancyRatio(), 1e-9D);
        try {
            OffHeapMemoryPressureSpi.registerOccupancySupplier(() -> 0.90D);
            final double tenuredHeapRatio = 0.35D;
            final double unifiedPressure = Math.max(tenuredHeapRatio, OffHeapMemoryPressureSpi.globalOccupancyRatio());
            assertEquals(0.90D, unifiedPressure, 1e-9D);

            final GhostViewRingTracker tracker = new GhostViewRingTracker(enabledDefaults());
            // Low tenured heap alone (0.35) does NOT trigger eviction, while unified off-heap pressure (0.90) does
            assertFalse(tracker.shouldEvictToGhost(10, 0, 6, tenuredHeapRatio, false, false, 0));
            assertTrue(tracker.shouldEvictToGhost(10, 0, 6, unifiedPressure, false, false, 0));
            assertEquals(256, GhostViewRingTracker.effectiveMaxEvictionsPerTick(enabledDefaults(), unifiedPressure));
            assertTrue(tracker.shouldEvictToGhost(10, 0, 6, unifiedPressure, false, false, 200));

            // Non-finite or throwing supplier fails closed to 0.0D (S-004, S-006)
            OffHeapMemoryPressureSpi.registerOccupancySupplier(() -> Double.NaN);
            assertEquals(0.0D, OffHeapMemoryPressureSpi.globalOccupancyRatio(), 1e-9D);
            OffHeapMemoryPressureSpi.registerOccupancySupplier(() -> {
                throw new IllegalStateException("boom");
            });
            assertEquals(0.0D, OffHeapMemoryPressureSpi.globalOccupancyRatio(), 1e-9D);
        } finally {
            OffHeapMemoryPressureSpi.resetDefault();
        }
    }
}
