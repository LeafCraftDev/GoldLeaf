package dev.leafcraft.goldleaf.threading;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import ca.spottedleaf.moonrise.patches.chunk_system.queue.ChunkUnloadQueue;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import dev.leafcraft.goldleaf.compute.EntityComputeSlab;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.spi.PaperThreadingSpi;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Verifies {@code goldleaf-ADR-039} Pillar 2 (opt-in level 34..44 regionizer stub deferral &amp;
 * Global Region unowned-stub draining) and Pillar 3 (Phase-Split read-only dynamic fan-out).
 */
@VanillaFeature
class RegionizerStubDeferralAndFanOutTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
    }

    @AfterEach
    void resetSpi() {
        PaperThreadingSpi.resetDefault();
        RegionReadFanOutSpi.resetDefault();
    }

    @Test
    void deferUnloadedRegionizerStubsDefaultsTrueAndBridgesThroughPaperThreadingSpi() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertTrue(cfg.threading.deferUnloadedRegionizerStubs,
            "threading.defer-unloaded-regionizer-stubs must default to true");

        ThreadingBootstrapRegistrar.register(cfg);
        assertTrue(PaperThreadingSpi.isDeferUnloadedRegionizerStubsEnabled());

        cfg.threading.deferUnloadedRegionizerStubs = false;
        ThreadingBootstrapRegistrar.register(cfg);
        assertFalse(PaperThreadingSpi.isDeferUnloadedRegionizerStubsEnabled());

        cfg.threading.deferUnloadedRegionizerStubs = true;
        ThreadingBootstrapRegistrar.register(cfg);
        assertTrue(PaperThreadingSpi.isDeferUnloadedRegionizerStubsEnabled());

        PaperThreadingSpi.resetDefault();
        assertFalse(PaperThreadingSpi.isDeferUnloadedRegionizerStubsEnabled());
    }

    @Test
    void newChunkHolderExposesRegioniserFlagAndChunkHolderManagerExposesUnownedStubDrain() throws Exception {
        final Method isInRegioniser = NewChunkHolder.class.getMethod("paper$isInRegioniser");
        final Method ensureInRegioniser = NewChunkHolder.class.getMethod("paper$ensureInRegioniser");
        final Method processUnowned = ChunkHolderManager.class.getMethod("processUnownedStubUnloads");
        assertEquals(boolean.class, isInRegioniser.getReturnType());
        assertEquals(void.class, ensureInRegioniser.getReturnType());
        assertEquals(int.class, processUnowned.getReturnType());
    }

    @Test
    void chunkUnloadQueueRetrieveUnownedSectionsFiltersOwnedSectionsAndPreservesFifoOrder() {
        final ServerLevel world = mock(ServerLevel.class);
        final ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regionizer =
            createTestRegionizer(world, 2, 1, 2); // grid-exponent=2 (4-chunk sections), createRadius=2, mergeRadius=1

        // Own section around chunk (0, 0)
        regionizer.addChunk(0, 0);
        assertNotNull(regionizer.getRegionAtUnsynchronised(0, 0));

        // Unowned sections far away: chunks (100, 0) and (200, 0)
        assertNull(regionizer.getRegionAtUnsynchronised(100, 0));
        assertNull(regionizer.getRegionAtUnsynchronised(200, 0));

        final ChunkUnloadQueue queue = new ChunkUnloadQueue(2);
        queue.addChunk(0, 0);     // owned section (0, 0)
        queue.addChunk(200, 0);   // unowned section (50, 0), order 1
        queue.addChunk(100, 0);   // unowned section (25, 0), order 2

        final List<ChunkUnloadQueue.SectionToUnload> unowned = queue.retrieveUnownedSections(regionizer);
        assertEquals(2, unowned.size(), "only unowned sections must be returned");
        assertEquals(50, unowned.get(0).sectionX(), "FIFO order must be preserved (first added first)");
        assertEquals(25, unowned.get(1).sectionX(), "FIFO order must be preserved (second added second)");

        // Once chunk (200, 0) enters regionizer, it must no longer appear as unowned
        regionizer.addChunk(200, 0);
        final List<ChunkUnloadQueue.SectionToUnload> afterPromote = queue.retrieveUnownedSections(regionizer);
        assertEquals(1, afterPromote.size());
        assertEquals(25, afterPromote.get(0).sectionX());
    }

    @Test
    void deferringLevel34To44StubsSplitsNight50At671BlockSpacingWithGridExponent2() {
        final ServerLevel world = mock(ServerLevel.class);
        // grid-exponent = 2 -> sectionChunkShift = 2 (4 chunks/section), emptySectionCreateRadius = 2, mergeRadius = 1
        final ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> stockRegionizer =
            createTestRegionizer(world, 2, 1, 2);
        final ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> deferredRegionizer =
            createTestRegionizer(world, 2, 1, 2);

        // 50 players laid out on a 7x8 grid (first 50 cells) at 671-block spacing (~41.94 chunks)
        final int spacingBlocks = 671;
        final it.unimi.dsi.fastutil.longs.LongOpenHashSet stockSeen = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        final it.unimi.dsi.fastutil.longs.LongOpenHashSet deferredSeen = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        int placed = 0;
        for (int gx = 0; gx < 8 && placed < 50; gx++) {
            for (int gz = 0; gz < 7 && placed < 50; gz++) {
                final int centerChunkX = (gx * spacingBlocks) >> 4;
                final int centerChunkZ = (gz * spacingBlocks) >> 4;
                // Stock Folia registers level 34..44 stubs (radius 10 + 11 = 21 chunks)
                for (int dx = -21; dx <= 21; dx += 4) {
                    for (int dz = -21; dz <= 21; dz += 4) {
                        final int cx = centerChunkX + dx;
                        final int cz = centerChunkZ + dz;
                        if (stockSeen.add(ca.spottedleaf.moonrise.common.util.CoordinateUtils.getChunkKey(cx, cz))) {
                            stockRegionizer.addChunk(cx, cz);
                        }
                    }
                }
                // Deferred <= 33 registers only loaded FULL chunks (radius = 10 chunks)
                for (int dx = -10; dx <= 10; dx += 4) {
                    for (int dz = -10; dz <= 10; dz += 4) {
                        final int cx = centerChunkX + dx;
                        final int cz = centerChunkZ + dz;
                        if (deferredSeen.add(ca.spottedleaf.moonrise.common.util.CoordinateUtils.getChunkKey(cx, cz))) {
                            deferredRegionizer.addChunk(cx, cz);
                        }
                    }
                }
                placed++;
            }
        }

        final AtomicInteger stockRegions = new AtomicInteger();
        stockRegionizer.computeForAllRegionsUnsynchronised(r -> stockRegions.incrementAndGet());
        final AtomicInteger deferredRegions = new AtomicInteger();
        deferredRegionizer.computeForAllRegionsUnsynchronised(r -> deferredRegions.incrementAndGet());

        assertEquals(1, stockRegions.get(), "stock level 34..44 stubs collapse 671-block night50 into 1 giant region");
        assertTrue(deferredRegions.get() >= 12,
            "deferring level 34..44 stubs at ge=2 must split 671-block night50 into many independent regions, got "
                + deferredRegions.get());
    }

    @Test
    void regionReadOnlyFanOutHysteresisIdleScalingFailClosedAndShutdown() {
        final AtomicInteger idleWorkers = new AtomicInteger(3);
        final AtomicReference<Double> rollingMspt = new AtomicReference<>(15.0D);

        final RegionReadOnlyFanOut fanOut = new RegionReadOnlyFanOut(
            true,
            35.0D,
            25.0D,
            4,
            max -> Math.min(max, idleWorkers.get()),
            rollingMspt::get,
            () -> 42L
        );
        try {
            // Below enterMspt -> inactive
            assertFalse(fanOut.isFanOutActive(null, 512));

            // Cross enterMspt (35.0) -> activates
            rollingMspt.set(36.0D);
            assertTrue(fanOut.isFanOutActive(null, 512));

            // Drop between exitMspt (25.0) and enterMspt (35.0) -> stays active via hysteresis
            rollingMspt.set(28.0D);
            assertTrue(fanOut.isFanOutActive(null, 512));

            // Drop to <= exitMspt (25.0) -> disengages
            rollingMspt.set(25.0D);
            assertFalse(fanOut.isFanOutActive(null, 512));

            // Re-engage, then saturate all cores (idle=0) -> scales to 0 workers immediately
            rollingMspt.set(45.0D);
            assertTrue(fanOut.isFanOutActive(null, 512));
            idleWorkers.set(0);
            assertFalse(fanOut.isFanOutActive(null, 512));
            assertEquals(0, fanOut.availableIdleWorkers());

            // Restore idle workers and verify deterministic disjoint range execution
            idleWorkers.set(3);
            final int total = 1024;
            final int[] touched = new int[total];
            assertTrue(fanOut.dispatchRange(total, 64, (s, e) -> {
                for (int i = s; i < e; i++) {
                    touched[i] = i * 3 + 7;
                }
            }));
            for (int i = 0; i < total; i++) {
                assertEquals(i * 3 + 7, touched[i], "element mismatch at " + i);
            }
            assertEquals(1L, fanOut.parallelDispatches());

            // Fail-closed (S-004): worker exception returns false & increments fallback counter
            assertFalse(fanOut.dispatchRange(total, 64, (s, e) -> {
                if (s > 0) {
                    throw new IllegalStateException("injected worker fault");
                }
            }));
            assertEquals(1L, fanOut.workerExceptionFallbacks());
        } finally {
            fanOut.shutdown();
        }
        assertEquals(0, fanOut.availableIdleWorkers(), "shutdown must disable fan-out");
    }

    @Test
    void fanOutConfigBoundsFailClosedOnInvalidValues() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertTrue(cfg.threading.intraRegionReadFanoutEnabled);
        assertEquals(35.0D, cfg.threading.intraRegionReadFanoutEnterMspt);
        assertEquals(25.0D, cfg.threading.intraRegionReadFanoutExitMspt);
        assertEquals(0, cfg.threading.intraRegionReadFanoutMaxWorkers);

        cfg.threading.intraRegionReadFanoutExitMspt = 40.0D; // > enterMspt (35.0)
        boolean threw = false;
        try {
            cfg.validate();
        } catch (final ConfigurateException expected) {
            threw = true;
        }
        assertTrue(threw, "exit-mspt > enter-mspt must fail closed");
    }

    @Test
    void parallelEntityComputeSlabSlicesMatchSingleThreadedBitExactly() {
        final RegionReadOnlyFanOut fanOut = new RegionReadOnlyFanOut(
            true, 10.0D, 5.0D, 4, max -> Math.min(max, 3), () -> 50.0D, () -> 7L
        );
        RegionReadFanOutSpi.register(fanOut);
        final int nEntities = 1024;
        final int nPlayers = 12;
        final int modeFlags = EntityComputeSlab.packModeFlags(
            EntityComputeSlab.MODE_K2 | EntityComputeSlab.MODE_K3 | EntityComputeSlab.MODE_K3_FILTER_MOBS,
            8
        );
        try (EntityComputeSlab serialSlab = new EntityComputeSlab(1024, false);
             EntityComputeSlab parallelSlab = new EntityComputeSlab(1024, false)) {
            final Random rng = new Random(0xBEEF2026L);
            for (int i = 0; i < nEntities; i++) {
                final float x = (rng.nextFloat() - 0.5f) * 24.0f;
                final float y = 64.0f + (rng.nextFloat() - 0.5f) * 2.0f;
                final float z = (rng.nextFloat() - 0.5f) * 24.0f;
                final int flags = EntityComputeSlab.FLAG_PUSHABLE
                    | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE
                    | ((i % 2 == 0) ? EntityComputeSlab.FLAG_DESPAWN_ELIGIBLE : 0);
                serialSlab.writeEntity(0, i, x, y, z, 0.3f, 0.9f, 0.3f, 4096.0f, flags);
                parallelSlab.writeEntity(0, i, x, y, z, 0.3f, 0.9f, 0.3f, 4096.0f, flags);
            }
            for (int p = 0; p < nPlayers; p++) {
                final float px = (rng.nextFloat() - 0.5f) * 60.0f;
                final float py = 64.0f;
                final float pz = (rng.nextFloat() - 0.5f) * 60.0f;
                serialSlab.writePlayer(0, nEntities, p, px, py, pz);
                parallelSlab.writePlayer(0, nEntities, p, px, py, pz);
            }

            assertTrue(serialSlab.evalCpu(0, nEntities, nPlayers, 0, modeFlags, null, false));
            assertTrue(parallelSlab.evalCpu(0, nEntities, nPlayers, 0, modeFlags, null, true));
            assertTrue(fanOut.parallelDispatches() >= 1L, "parallel slab path must engage fan-out");

            for (int i = 0; i < nEntities; i++) {
                assertEquals(serialSlab.readOutPushDx(0, i), parallelSlab.readOutPushDx(0, i), "pushDx mismatch at " + i);
                assertEquals(serialSlab.readOutPushDz(0, i), parallelSlab.readOutPushDz(0, i), "pushDz mismatch at " + i);
                assertEquals(serialSlab.readOutCramCount(0, i), parallelSlab.readOutCramCount(0, i), "cram mismatch at " + i);
                assertEquals(serialSlab.readOutNearestPlayerIdx(0, i), parallelSlab.readOutNearestPlayerIdx(0, i), "npIdx mismatch at " + i);
                assertEquals(serialSlab.readOutNearestPlayerDist2(0, i), parallelSlab.readOutNearestPlayerDist2(0, i), "npD2 mismatch at " + i);
            }
        } finally {
            fanOut.shutdown();
        }
    }

    @Test
    void workStealingBalancesFrontLoadedStragglersAndBoundedTimeoutFailsClosed() {
        final RegionReadOnlyFanOut fanOut = new RegionReadOnlyFanOut(
            true,
            10.0D,
            5.0D,
            4,
            max -> Math.min(max, 3),
            () -> 50.0D,
            () -> 99L,
            java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(150L)
        );
        try {
            // 1. Front-loaded straggler workload (heavy work concentrated in first quarter [0..256)):
            //    dynamic work-stealing distributes chunks across multiple threads instead of pinning slice 0 to owner.
            final int total = 1024;
            final java.util.Set<Long> frontThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();
            final boolean[] visited = new boolean[total];
            assertTrue(fanOut.dispatchRange(total, 16, (s, e) -> {
                for (int i = s; i < e; i++) {
                    visited[i] = true;
                    if (i < 256) {
                        frontThreads.add(Thread.currentThread().threadId());
                        try {
                            Thread.sleep(0L, 100_000); // ~0.1 ms per heavy front item -> ~25 ms total work
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }));
            for (int i = 0; i < total; i++) {
                assertTrue(visited[i], "Work-stealing missed index " + i);
            }
            assertTrue(
                frontThreads.size() >= 2,
                "Dynamic work-stealing must let multiple threads share front-loaded straggler chunks, got " + frontThreads.size()
            );

            // 2. Hung worker trips bounded dispatch timeout cleanly and fails closed without hanging caller
            final long ownerThreadId = Thread.currentThread().threadId();
            final java.util.concurrent.CountDownLatch releaseHung = new java.util.concurrent.CountDownLatch(1);
            final long startNanos = System.nanoTime();
            try {
                final boolean ok = fanOut.dispatchRange(256, 32, (s, e) -> {
                    if (Thread.currentThread().threadId() != ownerThreadId) {
                        try {
                            releaseHung.await(5L, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    } else {
                        try {
                            Thread.sleep(10L);
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
                final long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertFalse(ok, "Hung worker must fail closed via bounded timeout");
                assertTrue(elapsedMs < 2_000L, "Bounded await must return promptly on hung worker, took " + elapsedMs + " ms");
                assertTrue(fanOut.workerExceptionFallbacks() >= 1L);
            } finally {
                releaseHung.countDown();
            }
        } finally {
            fanOut.shutdown();
        }
    }

    private static ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> createTestRegionizer(
        final ServerLevel world,
        final int emptySectionCreateRadius,
        final int regionSectionMergeRadius,
        final int sectionChunkShift
    ) {
        return new ThreadedRegionizer<>(
            8,
            0.25,
            emptySectionCreateRadius,
            regionSectionMergeRadius,
            sectionChunkShift,
            world,
            new ThreadedRegionizer.RegionCallbacks<TickRegions.TickRegionData, TickRegions.TickRegionSectionData>() {
                @Override
                public TickRegions.TickRegionSectionData createNewSectionData(final int sectionX, final int sectionZ, final int sectionShift) {
                    return new TickRegions.TickRegionSectionData();
                }

                @Override
                public TickRegions.TickRegionData createNewData(
                    final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> forRegion
                ) {
                    return mock(TickRegions.TickRegionData.class);
                }

                @Override
                public void onRegionCreate(
                    final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region
                ) {
                }

                @Override
                public void onRegionDestroy(
                    final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region
                ) {
                }

                @Override
                public void onRegionActive(
                    final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region
                ) {
                }

                @Override
                public void onRegionInactive(
                    final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region
                ) {
                }

                @Override
                public void preMerge(
                    final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> from,
                    final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> into
                ) {
                }

                @Override
                public void preSplit(
                    final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> from,
                    final java.util.List<ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData>> into
                ) {
                }
            }
        );
    }
}
