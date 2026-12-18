package dev.leafcraft.goldleaf.threading;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.spi.PaperThreadingSpi;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.spi.ContextualRegionSplitSpi;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for Track 1 contextual {@code Empty-Halo Seam Split} heuristics in
 * {@link ThreadedRegionizer} and {@link GoldLeafContextualRegionSplitPolicy}
 * ({@code goldleaf-ADR-041}).
 */
class ContextualRegionSplitTest {

    @BeforeEach
    void setUp() {
        PaperThreadingSpi.resetDefault();
    }

    @AfterEach
    void tearDown() {
        ContextualRegionSplitSpi.resetDefault();
        PaperThreadingSpi.resetDefault();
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

    private static ThreadedRegionizer<DummyRegionData, DummySectionData> newRegionizer(
        final int gridExponent,
        final int createRadius,
        final int mergeRadius,
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> activeRegions
    ) {
        return new ThreadedRegionizer<DummyRegionData, DummySectionData>(
            8,
            1.0 / 6.0,
            createRadius,
            mergeRadius,
            gridExponent,
            null,
            new ThreadedRegionizer.RegionCallbacks<DummyRegionData, DummySectionData>() {
                @Override
                public DummySectionData createNewSectionData(final int sectionX, final int sectionZ, final int sectionShift) {
                    return new DummySectionData();
                }

                @Override
                public DummyRegionData createNewData(
                    final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> forRegion
                ) {
                    return new DummyRegionData();
                }

                @Override
                public void onRegionCreate(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {}

                @Override
                public void onRegionDestroy(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
                    activeRegions.remove(region);
                }

                @Override
                public void onRegionActive(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
                    activeRegions.add(region);
                }

                @Override
                public void onRegionInactive(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
                    activeRegions.remove(region);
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
    }

    private static void installToggleProvider(
        final AtomicBoolean overloaded,
        final AtomicInteger splitRecords,
        final AtomicInteger mergeRecords,
        final AtomicInteger removedRecords
    ) {
        ContextualRegionSplitSpi.register(new ContextualRegionSplitSpi.Provider() {
            @Override
            public boolean shouldSkipEmptyHaloMerge(
                final @Nullable ServerLevel world,
                final long neighbourRegionId,
                final double neighbourRollingMspt5s,
                final long nowNanos
            ) {
                return overloaded.get();
            }

            @Override
            public boolean shouldAttemptContextualSplit(
                final @Nullable ServerLevel world,
                final long regionId,
                final double regionRollingMspt5s,
                final long nowNanos
            ) {
                return overloaded.get();
            }

            @Override
            public void recordRegionSplit(final long regionId, final long nowNanos) {
                splitRecords.incrementAndGet();
            }

            @Override
            public void recordRegionMerged(final long regionId, final long nowNanos) {
                mergeRecords.incrementAndGet();
            }

            @Override
            public void recordRegionRemoved(final long regionId) {
                removedRecords.incrementAndGet();
            }
        });
    }

    @Test
    void gridExponent4SplitsAcrossTwoEmptyHaloSectionsAndMergesOnApproach() {
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> active = new ReferenceOpenHashSet<>();
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = newRegionizer(4, 1, 1, active);

        final AtomicBoolean overloaded = new AtomicBoolean(false);
        final AtomicInteger splitRecords = new AtomicInteger();
        final AtomicInteger mergeRecords = new AtomicInteger();
        final AtomicInteger removedRecords = new AtomicInteger();
        installToggleProvider(overloaded, splitRecords, mergeRecords, removedRecords);

        // Healthy: sections (0, 0) and (3, 0) separated by 2 empty halo sections (1, 0) and (2, 0) merge into 1 region
        regionizer.addChunk(0, 0);        // section (0, 0)
        regionizer.addChunk(3 << 4, 0);   // section (3, 0)
        assertEquals(1, active.size(), "Healthy region must preserve Stock Folia 48-chunk merge behavior");
        final var merged = regionizer.getRegionAtUnsynchronised(0, 0);
        assertSame(merged, regionizer.getRegionAtUnsynchronised(3 << 4, 0));

        // Release while healthy -> stays 1 region
        assertTrue(merged.tryMarkTicking(() -> false));
        assertTrue(merged.markNotTicking());
        assertEquals(1, active.size());

        // Overload engaged -> onRegionRelease splits into 2 regions preserving full 16-chunk (1-section) halos
        overloaded.set(true);
        assertTrue(merged.tryMarkTicking(() -> false));
        assertFalse(merged.markNotTicking(), "Old merged region becomes STATE_DEAD upon splitting");
        assertEquals(2, active.size(), "Overloaded region must split across empty <-> empty halo seam");

        final var regA = regionizer.getRegionAtUnsynchronised(0, 0);
        final var regB = regionizer.getRegionAtUnsynchronised(3 << 4, 0);
        assertNotNull(regA);
        assertNotNull(regB);
        assertNotSame(regA, regB);
        // Active section (0,0) keeps its full 9-section halo including (1,0); (3,0) keeps its full 9-section halo including (2,0)
        assertEquals(9, regA.getOwnedSections().size());
        assertEquals(9, regB.getOwnedSections().size());
        assertSame(regA, regionizer.getRegionAtUnsynchronised(1 << 4, 0));
        assertSame(regB, regionizer.getRegionAtUnsynchronised(2 << 4, 0));
        assertTrue(splitRecords.get() >= 2);
        assertTrue(removedRecords.get() >= 1);

        // Approach: activating a chunk in halo section (1, 0) touches (2, 0) within createRadius -> auto-merges safely!
        regionizer.addChunk(1 << 4, 0);
        assertEquals(1, active.size(), "Activating a chunk in a halo section must automatically merge both regions");
        assertSame(
            regionizer.getRegionAtUnsynchronised(0, 0),
            regionizer.getRegionAtUnsynchronised(3 << 4, 0)
        );
        assertTrue(mergeRecords.get() >= 1);

        // Retreating (removing chunk from (1, 0)) restores clean split without nonEmptyNeighbourBits underflow
        regionizer.removeChunk(1 << 4, 0);
        final var reMerged = regionizer.getRegionAtUnsynchronised(0, 0);
        assertTrue(reMerged.tryMarkTicking(() -> false));
        assertFalse(reMerged.markNotTicking());
        assertEquals(2, active.size());
    }

    @Test
    void gridExponent4AddChunkSkipsEmptyHaloMergeBeyondCreateRadiusWhenOverloaded() {
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> active = new ReferenceOpenHashSet<>();
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = newRegionizer(4, 1, 1, active);

        final AtomicBoolean overloaded = new AtomicBoolean(true);
        installToggleProvider(overloaded, new AtomicInteger(), new AtomicInteger(), new AtomicInteger());

        regionizer.addChunk(0, 0);       // section (0, 0), halo [-1..1]
        regionizer.addChunk(3 << 4, 0);  // section (3, 0), halo [2..4]; touches (1, 0) at squareDistance=2 > createRadius=1
        assertEquals(2, active.size(), "Overloaded addChunk must not merge across empty halo beyond createRadius");
        assertNotSame(
            regionizer.getRegionAtUnsynchronised(0, 0),
            regionizer.getRegionAtUnsynchronised(3 << 4, 0)
        );
    }

    @Test
    void sharedHaloNeverSplitsAtGridExponent4AndGridExponent2() {
        // grid-exponent: 4 (createRadius = 1): active (0, 0) and (2, 0) share empty halo (1, 0) -> MUST NOT split
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> active4 = new ReferenceOpenHashSet<>();
        final ThreadedRegionizer<DummyRegionData, DummySectionData> reg4 = newRegionizer(4, 1, 1, active4);
        final AtomicBoolean overloaded = new AtomicBoolean(true);
        installToggleProvider(overloaded, new AtomicInteger(), new AtomicInteger(), new AtomicInteger());

        reg4.addChunk(0, 0);
        reg4.addChunk(2 << 4, 0);
        assertEquals(1, active4.size(), "Clusters sharing halo (1, 0) must stay merged on addChunk");
        final var r4 = reg4.getRegionAtUnsynchronised(0, 0);
        assertTrue(r4.tryMarkTicking(() -> false));
        assertTrue(r4.markNotTicking(), "Clusters sharing halo (1, 0) must never split on release");
        assertEquals(1, active4.size());

        // grid-exponent: 2 (createRadius = 2, mergeRadius = 1):
        // Active (0, 0) and (4, 0) share empty halo (2, 0) -> MUST NOT split
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> active2 = new ReferenceOpenHashSet<>();
        final ThreadedRegionizer<DummyRegionData, DummySectionData> reg2 = newRegionizer(2, 2, 1, active2);
        overloaded.set(false);
        reg2.addChunk(0, 0);
        reg2.addChunk(4 << 2, 0);
        assertEquals(1, active2.size());
        overloaded.set(true);
        final var r2Shared = reg2.getRegionAtUnsynchronised(0, 0);
        assertTrue(r2Shared.tryMarkTicking(() -> false));
        assertTrue(r2Shared.markNotTicking(), "ge=2 clusters sharing halo (2, 0) must never split");
        assertEquals(1, active2.size());

        // Active (0, 0) and (5, 0) have disjoint createRadius=2 halos [-2..2] and [3..7] -> MUST split into 2 regions of 25 sections each
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> active2Split = new ReferenceOpenHashSet<>();
        final ThreadedRegionizer<DummyRegionData, DummySectionData> reg2Split = newRegionizer(2, 2, 1, active2Split);
        overloaded.set(false);
        reg2Split.addChunk(0, 0);
        reg2Split.addChunk(5 << 2, 0);
        assertEquals(1, active2Split.size());
        overloaded.set(true);
        final var r2Merged = reg2Split.getRegionAtUnsynchronised(0, 0);
        assertTrue(r2Merged.tryMarkTicking(() -> false));
        assertFalse(r2Merged.markNotTicking(), "ge=2 clusters with disjoint halos must split when overloaded");
        assertEquals(2, active2Split.size());
        assertEquals(25, reg2Split.getRegionAtUnsynchronised(0, 0).getOwnedSections().size());
        assertEquals(25, reg2Split.getRegionAtUnsynchronised(5 << 2, 0).getOwnedSections().size());
    }

    @Test
    void overloadBypassesMaxDeadRegionPercentThreshold() {
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> active = new ReferenceOpenHashSet<>();
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = newRegionizer(4, 1, 1, active);
        final AtomicBoolean overloaded = new AtomicBoolean(false);
        installToggleProvider(overloaded, new AtomicInteger(), new AtomicInteger(), new AtomicInteger());

        // Build a continuous bar of 5 active sections (0,0)..(4,0) -> 7x3 = 21 sections
        for (int sx = 0; sx <= 4; sx++) {
            regionizer.addChunk(sx << 4, 0);
        }
        // Remove section (4,0): only 3 sections ((5,-1),(5,0),(5,1)) become dead -> 3/21 = 14.3% < 1/6 (16.7%)
        regionizer.removeChunk(4 << 4, 0);
        final var region = regionizer.getRegionAtUnsynchronised(0, 0);
        assertEquals(21, region.getOwnedSections().size());

        // Healthy release: deadPercent < 1/6, so dead sections are NOT cleaned up
        assertTrue(region.tryMarkTicking(() -> false));
        assertTrue(region.markNotTicking());
        assertEquals(21, region.getOwnedSections().size(), "Healthy region must respect 1/6 maxDeadRegionPercent");

        // Overloaded release: bypasses 1/6 gate and immediately removes the 3 dead sections -> 18 sections remain
        overloaded.set(true);
        assertTrue(region.tryMarkTicking(() -> false));
        assertTrue(region.markNotTicking());
        assertEquals(18, region.getOwnedSections().size(), "Overloaded region must bypass 1/6 dead-section gate");
    }

    @Test
    void policyEnforcesMsptIdleThreadsCooldownHysteresisAndEvictsDeadRegions() {
        final AtomicInteger idleThreads = new AtomicInteger(2);
        final GoldLeafContextualRegionSplitPolicy policy = new GoldLeafContextualRegionSplitPolicy(
            true,
            35.0D,
            20,
            max -> Math.min(max, idleThreads.get())
        );

        final long t0 = TimeUnit.SECONDS.toNanos(100);
        // Healthy MSPT (< 35.0) -> false
        assertFalse(policy.shouldAttemptContextualSplit(null, 42L, 20.0D, t0));
        assertFalse(policy.shouldSkipEmptyHaloMerge(null, 42L, 34.9D, t0));

        // Overloaded MSPT (>= 35.0) with 0 idle tick threads -> false
        idleThreads.set(0);
        assertFalse(policy.shouldAttemptContextualSplit(null, 42L, 50.0D, t0));
        assertFalse(policy.shouldSkipEmptyHaloMerge(null, 42L, 50.0D, t0));

        // Overloaded MSPT with idle tick threads -> true
        idleThreads.set(2);
        assertTrue(policy.shouldAttemptContextualSplit(null, 42L, 45.0D, t0));
        assertTrue(policy.shouldSkipEmptyHaloMerge(null, 42L, 45.0D, t0));

        // Record split -> cooldown blocks for 20s
        policy.recordRegionSplit(42L, t0);
        assertEquals(1, policy.trackedCooldownCount());
        assertFalse(policy.shouldAttemptContextualSplit(null, 42L, 60.0D, t0 + TimeUnit.SECONDS.toNanos(10)));
        assertFalse(policy.shouldSkipEmptyHaloMerge(null, 42L, 60.0D, t0 + TimeUnit.SECONDS.toNanos(19)));

        // After cooldown expires -> allowed again
        assertTrue(policy.shouldAttemptContextualSplit(null, 42L, 60.0D, t0 + TimeUnit.SECONDS.toNanos(21)));

        // Record merge -> enters cooldown, then recordRegionRemoved evicts immediately (S-002)
        policy.recordRegionMerged(99L, t0);
        assertFalse(policy.shouldAttemptContextualSplit(null, 99L, 60.0D, t0 + TimeUnit.SECONDS.toNanos(5)));
        policy.recordRegionRemoved(99L);
        assertEquals(0, policy.trackedCooldownCount());
        assertTrue(policy.shouldAttemptContextualSplit(null, 99L, 60.0D, t0 + TimeUnit.SECONDS.toNanos(5)));

        // Disabled -> always false
        policy.reconfigure(false, 35.0D, 20);
        assertFalse(policy.shouldAttemptContextualSplit(null, 99L, 80.0D, t0 + TimeUnit.SECONDS.toNanos(30)));
    }

    @Test
    void configValidationFailsClosedOnInvalidContextualSplitBounds() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertTrue(cfg.threading.contextualRegionSplittingEnabled, "Contextual region splitting defaults to true");
        assertEquals(35.0D, cfg.threading.contextualRegionSplitEnterMspt);
        assertEquals(20, cfg.threading.contextualRegionSplitCooldownSeconds);

        cfg.threading.contextualRegionSplitEnterMspt = 2.0D;
        assertThrows(ConfigurateException.class, cfg::validate);

        cfg.threading.contextualRegionSplitEnterMspt = 35.0D;
        cfg.threading.contextualRegionSplitCooldownSeconds = 2;
        assertThrows(ConfigurateException.class, cfg::validate);
    }

    @Test
    void unsplittableRegionBacksOffAndCapEvictionPreservesActiveCooldowns() {
        final GoldLeafContextualRegionSplitPolicy policy = new GoldLeafContextualRegionSplitPolicy(
            true,
            35.0D,
            20,
            max -> 2
        );
        final long t0 = TimeUnit.SECONDS.toNanos(500L);

        // 1. Unsplittable 45 ms region queried 100 consecutive ticks (50ms spacing over 1s) attempts split once, not 100x
        int allowedWithinBackoff = 0;
        for (int i = 0; i < 100; i++) {
            if (policy.shouldAttemptContextualSplit(null, 777L, 45.0D, t0 + TimeUnit.MILLISECONDS.toNanos(i * 10L))) {
                allowedWithinBackoff++;
            }
        }
        assertEquals(1, allowedWithinBackoff, "Attempt backoff must stop per-tick retry storms on unsplittable regions");

        // After 2-second attempt backoff expires, another attempt is permitted
        assertTrue(policy.shouldAttemptContextualSplit(null, 777L, 45.0D, t0 + TimeUnit.SECONDS.toNanos(3L)));

        // 2. Inserting region 4,097 evicts only expired/oldest entries rather than wiping all 4,096 cooldowns
        for (long rid = 1L; rid <= 4096L; rid++) {
            policy.recordRegionSplit(rid, t0 + rid);
        }
        assertEquals(4096, policy.trackedCooldownCount());
        policy.recordRegionSplit(4097L, t0 + 5000L);
        assertEquals(
            4096,
            policy.trackedCooldownCount(),
            "Cap eviction must prune expired/oldest entries instead of calling clear() at 4,096"
        );
        // Active non-oldest cooldown (region 4000) must still be preserved
        assertFalse(policy.shouldAttemptContextualSplit(null, 4000L, 60.0D, t0 + TimeUnit.SECONDS.toNanos(10L)));
    }
}
