package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.spi.ContextualRegionSplitSpi;
import io.papermc.paper.threadedregions.spi.VirtualSeamSpi;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for local virtual seam fencing, bounded TTL/flux lifecycle, load-weighted
 * Edmonds-Karp min-cut partitioning, and live {@link ThreadedRegionizer} Pass 1 bridge fencing,
 * reactive min-cut splitting, and causal re-merging ({@code goldleaf-ADR-061} Milestones 2-3,
 * {@code REQ-GL-SCHED-009}).
 *
 * @governedBy goldleaf-ADR-061, goldleaf-ADR-041, goldleaf-ADR-008
 * @trace REQ-GL-SCHED-009, F-001, S-002
 */
class VirtualSeamAndMinCutSplitTest {

    @AfterEach
    void resetSpis() {
        VirtualSeamSpi.resetDefault();
        ContextualRegionSplitSpi.resetDefault();
    }

    @Test
    void virtualSeamRegistryBoundsExpiryAndFluxAutoDissolution() {
        final AtomicLong clock = new AtomicLong(1_000_000_000L);
        final VirtualSeamFenceRegistry registry = new VirtualSeamFenceRegistry(
            TimeUnit.SECONDS.toNanos(10L),
            clock::get
        );

        assertFalse(registry.hasActiveSeams(null));
        registry.installVirtualSeamEdge(null, 1, 0, 2, 0, clock.get());
        assertTrue(registry.hasActiveSeams(null));
        assertTrue(registry.isVirtualSeamEdge(null, 1, 0, 2, 0));
        assertTrue(registry.isVirtualSeamEdge(null, 2, 0, 1, 0), "Virtual seam edges must be undirected");
        assertTrue(registry.isSectionAdjacentToVirtualSeam(null, 1, 0));
        assertTrue(registry.isSectionAdjacentToVirtualSeam(null, 2, 0));
        assertFalse(registry.isSectionAdjacentToVirtualSeam(null, 5, 5));

        // Causal flux dissolves automatically at STRONG_MERGE_FLUX_THRESHOLD (4)
        assertFalse(registry.recordCrossSeamCausalFlux(null, 1, 0, 2, 0));
        assertFalse(registry.recordCrossSeamCausalFlux(null, 1, 0, 2, 0));
        assertFalse(registry.recordCrossSeamCausalFlux(null, 1, 0, 2, 0));
        assertTrue(registry.recordCrossSeamCausalFlux(null, 1, 0, 2, 0));
        assertFalse(registry.isVirtualSeamEdge(null, 1, 0, 2, 0));
        assertFalse(registry.hasActiveSeams(null));
        assertFalse(registry.isSectionAdjacentToVirtualSeam(null, 1, 0));
        assertEquals(1L, registry.seamsDissolvedByFlux());

        // TTL expiry lazily evicts and resets hasActiveSeams
        registry.installVirtualSeamEdge(null, 10, 0, 11, 0, clock.get());
        assertTrue(registry.isVirtualSeamEdge(null, 10, 0, 11, 0));
        clock.addAndGet(TimeUnit.SECONDS.toNanos(11L));
        assertFalse(registry.isVirtualSeamEdge(null, 10, 0, 11, 0));
        assertFalse(registry.hasActiveSeams(null));
        assertEquals(1L, registry.seamsExpired());

        // Bounded capacity cap (S-002)
        for (int i = 0; i < VirtualSeamFenceRegistry.MAX_SEAM_EDGES_PER_WORLD + 25; i++) {
            registry.installVirtualSeamEdge(null, i * 2, 0, i * 2 + 1, 0, clock.get());
        }
        assertEquals(VirtualSeamFenceRegistry.MAX_SEAM_EDGES_PER_WORLD, registry.activeEdgeCount(null));
        registry.clearWorld(null);
        assertEquals(0, registry.activeEdgeCount(null));
        assertFalse(registry.hasActiveSeams(null));
    }

    @Test
    void loadWeightedMinCutCutsZeroFluxCorridorAndRefusesActiveFluxOrSingleSettlement() {
        // 7-section corridor: Settlement A at (0,0), corridor (1..5,0), Settlement B at (6,0)
        final int n = 7;
        final long[] keys = new long[n];
        final int[] loads = new int[n];
        final int[] players = new int[n];
        for (int i = 0; i < n; i++) {
            keys[i] = CoordinateUtils.getChunkKey(i, 0);
            loads[i] = (i == 0 || i == 6) ? 850 : 16;
            players[i] = (i == 0 || i == 6) ? 50 : 0;
        }

        // Zero-flux corridor -> balanced 2-way cut separating (0,0) and (6,0)
        final byte[] cut = LoadWeightedMinCutPartitioner.partition(keys, loads, players, n, 1, (a, b, c, d) -> 0);
        assertNotNull(cut);
        assertNotSame(cut[0], cut[6]);
        assertTrue(cut[0] != cut[6], "Min-cut must place separated heavy settlements on opposite sides");

        // Active redstone/combat flux on every corridor edge -> must return null (ADR-008)
        final byte[] blocked = LoadWeightedMinCutPartitioner.partition(keys, loads, players, n, 1, (a, b, c, d) -> 1);
        assertNull(blocked, "Min-cut must never sever active causal-flux edges");

        // Tight single settlement (2x3 sections, players only in adjacent (0,0) and (1,0)) -> must return null
        final long[] singleKeys = {
            CoordinateUtils.getChunkKey(0, 0),
            CoordinateUtils.getChunkKey(1, 0),
            CoordinateUtils.getChunkKey(0, 1),
            CoordinateUtils.getChunkKey(1, 1),
            CoordinateUtils.getChunkKey(-1, 0),
            CoordinateUtils.getChunkKey(-1, 1)
        };
        final int[] singleLoads = {800, 800, 0, 0, 0, 0};
        final int[] singlePlayers = {50, 50, 0, 0, 0, 0};
        assertNull(
            LoadWeightedMinCutPartitioner.partition(singleKeys, singleLoads, singlePlayers, 6, 1, (a, b, c, d) -> 0),
            "Min-cut must not split a single tight settlement with Chebyshev seed distance < 2"
        );
    }

    @Test
    void threadedRegionizerPass1BridgeFenceMinCutSplitAndCausalReMerge() {
        final Set<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> active =
            ConcurrentHashMap.newKeySet();
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = new ThreadedRegionizer<>(
            4, 1.0D / 6.0D, 1, 1, 4, null,
            new ThreadedRegionizer.RegionCallbacks<DummyRegionData, DummySectionData>() {
                @Override
                public DummySectionData createNewSectionData(final int sx, final int sz, final int shift) {
                    return new DummySectionData();
                }

                @Override
                public DummyRegionData createNewData(
                    final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> r
                ) {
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

        // 1. Pass 1 bridge-weld fencing: R1 at (0,0) with halo (1,0), R2 at (4,0) with halo (3,0).
        //    When an explorer activates (2,0), Pass 1 touches both halos -> fenced instead of welding!
        final VirtualSeamFenceRegistry seams = new VirtualSeamFenceRegistry(
            TimeUnit.SECONDS.toNanos(60L),
            System::nanoTime,
            false
        );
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
                return sourceRegionId >= 0L && sourceRegionId != neighbourRegionId;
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
        VirtualSeamSpi.register(seams);

        regionizer.addChunk(0, 0);
        regionizer.addChunk(4 << 4, 0);
        assertEquals(2, active.size());
        final var regLeft = regionizer.getRegionAtUnsynchronised(0, 0);
        final var regRight = regionizer.getRegionAtUnsynchronised(4 << 4, 0);
        assertNotSame(regLeft, regRight);

        // Explorer enters (2,0) touching both (1,0) [R1's halo] and (3,0) [R2's halo] in Pass 1 -> Pass 1 fences!
        regionizer.addChunk(2 << 4, 0);
        assertSame(regLeft, regionizer.getRegionAtUnsynchronised(0, 0));
        assertSame(regRight, regionizer.getRegionAtUnsynchronised(4 << 4, 0));
        assertNotSame(
            regionizer.getRegionAtUnsynchronised(2 << 4, 0),
            regionizer.getRegionAtUnsynchronised(4 << 4, 0),
            "Pass 1 bridge fence must prevent welding two heavy settlements"
        );
        assertTrue(seams.isVirtualSeamEdge(null, 2, 0, 3, 0));

        // 2. Causal flux dissolves the seam and mergeSectionsIfUnfenced re-merges R1 + R2 cleanly
        assertTrue(seams.dissolveVirtualSeamEdge(null, 2, 0, 3, 0));
        seams.dissolveVirtualSeamEdge(null, 2, 0, 3, -1);
        seams.dissolveVirtualSeamEdge(null, 2, 0, 3, 1);
        regionizer.mergeSectionsIfUnfenced(2, 0, 3, 0);
        final var merged = regionizer.getRegionAtUnsynchronised(0, 0);
        assertSame(merged, regionizer.getRegionAtUnsynchronised(4 << 4, 0), "Dissolved seam must merge back cleanly");

        // 3. Reactive load-weighted min-cut split on onRegionRelease:
        //    Extend merged region into a heavy-ended corridor (0,0)..(6,0) and trigger contextual split.
        VirtualSeamSpi.resetDefault();
        ContextualRegionSplitSpi.resetDefault();
        for (int cx = 0; cx < 16; cx++) {
            if (cx > 0) {
                regionizer.addChunk(cx, 0);
            }
            regionizer.addChunk((6 << 4) + cx, 0);
        }
        regionizer.addChunk(1 << 4, 0);
        regionizer.addChunk(3 << 4, 0);
        regionizer.addChunk(5 << 4, 0);
        final var blob = regionizer.getRegionAtUnsynchronised(0, 0);
        assertSame(blob, regionizer.getRegionAtUnsynchronised(6 << 4, 0));

        final VirtualSeamFenceRegistry cutSeams = new VirtualSeamFenceRegistry();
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
            public boolean shouldAttemptContextualSplit(
                final @Nullable ServerLevel world,
                final long regionId,
                final double regionRollingMspt5s,
                final long nowNanos
            ) {
                return true;
            }

            @Override
            public void recordRegionSplit(final long regionId, final long nowNanos) {}

            @Override
            public void recordRegionMerged(final long regionId, final long nowNanos) {}

            @Override
            public void recordRegionRemoved(final long regionId) {}
        });
        VirtualSeamSpi.register(cutSeams);

        assertTrue(blob.tryMarkTicking(() -> false));
        assertFalse(blob.markNotTicking(), "markNotTicking returns false when region splits into child regions");

        final var splitLeft = regionizer.getRegionAtUnsynchronised(0, 0);
        final var splitRight = regionizer.getRegionAtUnsynchronised(6 << 4, 0);
        assertNotNull(splitLeft);
        assertNotNull(splitRight);
        assertNotSame(splitLeft, splitRight, "Min-cut split must cleave overloaded corridor into 2 live regions");
        assertTrue(cutSeams.hasActiveSeams(null), "Min-cut split must install virtual seam edges along cut");
        assertEquals(1L, cutSeams.minCutSplitsComputed());

        // Subsequent removeChunk across cut boundary must remain invariant-safe (no nonEmptyNeighbours underflow)
        regionizer.removeChunk(2 << 4, 0);
        regionizer.removeChunk(4 << 4, 0);
    }

    @Test
    void singleServerVirtualSeamCollisionAndMovementGuardsNeverInvokeGetCenterChunk() throws Exception {
        // Gate 1 regression guard (goldleaf-ADR-061): ThreadedRegion#getCenterChunk sorts all owned
        // region chunks via LongArrays.mergeSort; Layer 1 virtual-seam hot paths in CollisionUtil and
        // ServerLevel must guard getCenterChunk() behind shardFence != null so single-server virtual
        // seams never sort region chunks on tick threads.
        final String rel = "minecraft-patches/features/0078-Paper-Layer-1-virtual-seam-fence-and-mincut-split.patch";
        java.nio.file.Path patchPath = null;
        for (java.nio.file.Path dir = java.nio.file.Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            final java.nio.file.Path direct = dir.resolve(rel);
            if (java.nio.file.Files.isRegularFile(direct)) {
                patchPath = direct;
                break;
            }
            final java.nio.file.Path nested = dir.resolve("folia-server").resolve(rel);
            if (java.nio.file.Files.isRegularFile(nested)) {
                patchPath = nested;
                break;
            }
        }
        assertNotNull(patchPath, "Missing patch 0078 above " + java.nio.file.Path.of("").toAbsolutePath());
        final String patch = java.nio.file.Files.readString(patchPath);
        final String[] lines = patch.split("\n");
        int checked = 0;
        for (int i = 0; i < lines.length; i++) {
            final String line = lines[i];
            if (line.startsWith("+") && line.contains("getCenterChunk()")) {
                checked++;
                final StringBuilder window = new StringBuilder();
                for (int j = Math.max(0, i - 10); j <= i; j++) {
                    window.append(lines[j]).append('\n');
                }
                assertTrue(
                    window.toString().contains("shardFence != null"),
                    "Added getCenterChunk() call in patch 0078 line " + (i + 1)
                        + " must be guarded by shardFence != null:\n" + window
                );
            }
        }
        assertTrue(checked >= 2, "Expected to verify CollisionUtil and ServerLevel getCenterChunk() guards");
    }

    private static final class DummySectionData implements ThreadedRegionizer.ThreadedRegionSectionData {
    }

    private static final class DummyRegionData
        implements ThreadedRegionizer.ThreadedRegionData<DummyRegionData, DummySectionData> {
        @Override
        public void split(
            final ThreadedRegionizer<DummyRegionData, DummySectionData> regioniser,
            final Long2ReferenceOpenHashMap<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> into,
            final ReferenceOpenHashSet<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> regions
        ) {
        }

        @Override
        public void mergeInto(
            final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> into
        ) {
        }
    }
}
