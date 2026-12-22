package dev.leafcraft.goldleaf.threading;

import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.spi.ContextualRegionSplitSpi;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@code goldleaf-ADR-061} Milestone 1: two-regime load-gated causal region
 * merging, emergency overload split cooldown bypass, and bounded {@link RegionSeamFluxTracker}
 * edge tracking and decay ({@code REQ-GL-SCHED-008}).
 *
 * @governedBy goldleaf-ADR-061, goldleaf-ADR-041, goldleaf-ADR-046
 * @trace REQ-GL-SCHED-008, F-001, S-002
 */
class LoadGatedCausalMergeTest {

    @AfterEach
    void tearDown() {
        ContextualRegionSplitSpi.resetDefault();
    }

    @Test
    void lightRegionsMergeFreelyWhileHeavyPairRefusesWeakBridgeMerge() {
        final AtomicInteger idleThreads = new AtomicInteger(2);
        final GoldLeafContextualRegionSplitPolicy policy = new GoldLeafContextualRegionSplitPolicy(
            true,
            35.0D,
            20,
            ignored -> idleThreads.get()
        );
        final long t0 = TimeUnit.SECONDS.toNanos(100L);

        // Light + light (7 ms + 7 ms = 14 ms < 16 ms): keep simple stock Folia merge
        assertFalse(policy.shouldSkipEmptyHaloMerge(null, 1L, 7.0D, 2L, 7.0D, 0, t0));
        assertEquals(0L, policy.bridgeWeldMergesSkipped());

        // Medium/heavy pair (9 ms + 10 ms = 19 ms >= 16 ms) with zero seam flux & idle threads: refuse bridge weld
        assertTrue(policy.shouldSkipEmptyHaloMerge(null, 1L, 9.0D, 2L, 10.0D, 0, t0));
        assertEquals(1L, policy.bridgeWeldMergesSkipped());
        assertEquals(1L, policy.emptyHaloMergesSkipped());

        // No idle tick threads available: allow merge even when combined MSPT >= 16 ms
        idleThreads.set(0);
        assertFalse(policy.shouldSkipEmptyHaloMerge(null, 1L, 9.0D, 2L, 10.0D, 0, t0));
    }

    @Test
    void strongCausalFluxOverridesBridgeWeldGuard() {
        final GoldLeafContextualRegionSplitPolicy policy = new GoldLeafContextualRegionSplitPolicy(
            true,
            35.0D,
            20,
            ignored -> 2
        );
        final long t0 = TimeUnit.SECONDS.toNanos(200L);

        // Sub-threshold flux (3 < 4) still blocks weak bridge merge
        assertTrue(policy.shouldSkipEmptyHaloMerge(null, 1L, 18.0D, 2L, 18.0D, 3, t0));
        assertEquals(0L, policy.strongCausalMergesAllowed());

        // Strong causal flux (>= 4, e.g., active cross-seam redstone/combat) allows merge
        assertFalse(
            policy.shouldSkipEmptyHaloMerge(
                null,
                1L,
                18.0D,
                2L,
                18.0D,
                GoldLeafContextualRegionSplitPolicy.STRONG_MERGE_FLUX_THRESHOLD,
                t0
            )
        );
        assertEquals(1L, policy.strongCausalMergesAllowed());
    }

    @Test
    void emergencyOverloadBypassesPostMergeCooldownButHonorsAttemptBackoff() {
        final GoldLeafContextualRegionSplitPolicy policy = new GoldLeafContextualRegionSplitPolicy(
            true,
            35.0D,
            20,
            ignored -> 2
        );
        final long t0 = TimeUnit.SECONDS.toNanos(300L);
        policy.recordRegionMerged(42L, t0);

        // Regular overload (60 ms < 75 ms) honors the 20s post-merge cooldown
        assertFalse(policy.shouldAttemptContextualSplit(null, 42L, 60.0D, t0 + TimeUnit.SECONDS.toNanos(5L)));

        // Emergency overload (>= 75 ms, < 13.3 TPS) bypasses 20s merge cooldown immediately
        assertTrue(policy.shouldAttemptContextualSplit(null, 42L, 80.0D, t0 + TimeUnit.SECONDS.toNanos(5L)));

        // Still respects 2s attempt backoff so BFS cannot thrash under regionLock
        assertFalse(policy.shouldAttemptContextualSplit(null, 42L, 80.0D, t0 + TimeUnit.SECONDS.toNanos(6L)));
        assertTrue(policy.shouldAttemptContextualSplit(null, 42L, 80.0D, t0 + TimeUnit.SECONDS.toNanos(8L)));
    }

    @Test
    void regionSeamFluxTrackerIsUndirectedBoundedDecaysAndResetsCleanly() {
        final RegionSeamFluxTracker tracker = new RegionSeamFluxTracker();
        assertEquals(0, tracker.getEdgeFlux(0, 0, 1, 0));

        tracker.recordCrossing(0, 0, 1, 0, 3);
        tracker.recordCrossing(1, 0, 0, 0, 2); // reverse direction maps to same canonical edge
        assertEquals(5, tracker.getEdgeFlux(0, 0, 1, 0));
        assertEquals(5, tracker.getEdgeFlux(1, 0, 0, 0));
        assertEquals(1, tracker.trackedEdgeCount());

        // Decay halves flux every DECAY_INTERVAL_TICKS until cleared
        for (int i = 0; i < RegionSeamFluxTracker.DECAY_INTERVAL_TICKS; i++) {
            tracker.onTickEnd();
        }
        assertEquals(2, tracker.getEdgeFlux(0, 0, 1, 0));
        for (int i = 0; i < RegionSeamFluxTracker.DECAY_INTERVAL_TICKS * 2; i++) {
            tracker.onTickEnd();
        }
        assertEquals(0, tracker.getEdgeFlux(0, 0, 1, 0));
        assertEquals(0, tracker.trackedEdgeCount());

        // Bounded capacity <= MAX_TRACKED_EDGES even under flood (S-002)
        for (int i = 0; i < 600; i++) {
            tracker.recordCrossing(i, 0, i + 1, 0, 1);
        }
        assertTrue(tracker.trackedEdgeCount() <= RegionSeamFluxTracker.MAX_TRACKED_EDGES);

        tracker.reset();
        assertEquals(0, tracker.trackedEdgeCount());
    }

    private static final class DummySectionData implements ThreadedRegionizer.ThreadedRegionSectionData {}

    private static final class DummyRegionData implements ThreadedRegionizer.ThreadedRegionData<DummyRegionData, DummySectionData> {
        @Override
        public void split(
            final ThreadedRegionizer<DummyRegionData, DummySectionData> regioniser,
            final Long2ReferenceOpenHashMap<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> regionToData,
            final ReferenceOpenHashSet<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> dataSet
        ) {}

        @Override
        public void mergeInto(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> into) {}
    }

    @Test
    void twoPassAddChunkEvaluatesCreateRangeBeforeOuterEmptyHalo() {
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> active = new ReferenceOpenHashSet<>();
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer =
            new ThreadedRegionizer<DummyRegionData, DummySectionData>(
                8,
                1.0D / 6.0D,
                1,
                1,
                4,
                null,
                new ThreadedRegionizer.RegionCallbacks<DummyRegionData, DummySectionData>() {
                @Override
                public DummySectionData createNewSectionData(final int sx, final int sz, final int shift) {
                    return new DummySectionData();
                }

                @Override
                public DummyRegionData createNewData(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> r) {
                    return new DummyRegionData();
                }

                @Override
                public void onRegionCreate(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> r) {}

                @Override
                public void onRegionDestroy(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> r) {
                    active.remove(r);
                }

                @Override
                public void onRegionActive(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> r) {
                    active.add(r);
                }

                @Override
                public void onRegionInactive(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> r) {
                    active.remove(r);
                }

                @Override
                public void preMerge(
                    final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> from,
                    final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> into
                ) {}

                @Override
                public void preSplit(
                    final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> from,
                    final List<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> into
                ) {}
            }
        );

        // Two disjoint regions at x=0 and x=4 (halos at x=1 and x=3; gap at x=2)
        regionizer.addChunk(0, 0);
        regionizer.addChunk(4 << 4, 0);
        assertEquals(2, active.size());
        final var regLeft = regionizer.getRegionAtUnsynchronised(0, 0);
        final var regRight = regionizer.getRegionAtUnsynchronised(4 << 4, 0);
        assertNotSame(regLeft, regRight);

        // Policy blocks outer-ring empty-halo bridge merges when sourceRegionId is known
        final AtomicInteger observedSourceKnown = new AtomicInteger();
        ContextualRegionSplitSpi.register(new ContextualRegionSplitSpi.Provider() {
            @Override
            public boolean shouldSkipEmptyHaloMerge(
                final @Nullable ServerLevel world,
                final long neighbourRegionId,
                final double neighbourRollingMspt5s,
                final long nowNanos
            ) {
                return false;
            }

            @Override
            public boolean shouldSkipEmptyHaloMerge(
                final @Nullable ServerLevel world,
                final long sourceRegionId,
                final double sourceRollingMspt5s,
                final long neighbourRegionId,
                final double neighbourRollingMspt5s,
                final int seamFluxScore,
                final long nowNanos
            ) {
                if (sourceRegionId >= 0L && sourceRegionId != neighbourRegionId) {
                    observedSourceKnown.incrementAndGet();
                    return true;
                }
                return false;
            }

            @Override
            public boolean shouldAttemptContextualSplit(
                final @Nullable ServerLevel world,
                final long regionId,
                final double regionRollingMspt5s,
                final long nowNanos
            ) {
                return false;
            }

            @Override
            public void recordRegionSplit(final long regionId, final long nowNanos) {}

            @Override
            public void recordRegionMerged(final long regionId, final long nowNanos) {}

            @Override
            public void recordRegionRemoved(final long regionId) {}
        });

        // Adding a bridge chunk at section x=1 (inside regLeft's create range, outer-ring adjacent to regRight's halo at x=3)
        // must see regLeft as primarySourceRegionId before checking regRight's outer empty halo, keeping regLeft != regRight!
        regionizer.addChunk(1 << 4, 0);
        assertTrue(observedSourceKnown.get() >= 1, "Pass 1 must populate sourceRegionId before Pass 2 outer-ring check");
        assertSame(regLeft, regionizer.getRegionAtUnsynchronised(1 << 4, 0));
        assertNotSame(
            regionizer.getRegionAtUnsynchronised(0, 0),
            regionizer.getRegionAtUnsynchronised(4 << 4, 0),
            "Bridge chunk must not weld left and right regions across fenced outer empty halo"
        );
    }
}
