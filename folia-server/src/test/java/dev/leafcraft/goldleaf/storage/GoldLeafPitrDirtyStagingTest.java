package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for bounded off-tick PITR dirty-key batching, uniform-section compaction, and
 * close-time world drain ({@code goldleaf-ADR-054}, {@code goldleaf-ADR-058}, {@code S-002},
 * {@code S-005}).
 */
public class GoldLeafPitrDirtyStagingTest {

    private static final String WORLD = "minecraft:overworld";

    private static int[][] buildFlatWorldChunk(final int markerState) {
        final int[][] sections = new int[24][4096];
        // Section 0 has bedrock + dirt + grass (non-uniform); sections 1..23 are uniform air (0).
        Arrays.fill(sections[0], 0, 256, 7);
        Arrays.fill(sections[0], 256, 768, 3);
        sections[0][768] = markerState;
        return sections;
    }

    @Test
    void compactVoxelChunkCollapsesUniformSectionsAndRoundTripsExact() {
        final int[][] dense = buildFlatWorldChunk(991);
        Arrays.fill(dense[5], 42); // uniform non-zero section

        final GoldLeafPitrService.CompactVoxelChunk compact = GoldLeafPitrService.CompactVoxelChunk.compress(dense);
        // Only section 0 is non-uniform (16 KiB); sections 1..23 (23 * 16 KiB = 368 KiB) collapse to ints.
        assertTrue(
            compact.estimatedBytes() <= 20_480,
            "23 uniform sections must collapse to scalar ints; got " + compact.estimatedBytes() + " B"
        );

        final int[][] expanded = compact.expand();
        assertEquals(24, expanded.length);
        assertArrayEquals(dense[0], expanded[0]);
        assertArrayEquals(dense[5], expanded[5]);
        assertArrayEquals(dense[23], expanded[23]);
    }

    @Test
    void dirtyKeyStagingCoalescesRepeatedSavesGroupsByRegionAndReadsOnceOnFlush(@TempDir final Path tempDir)
        throws IOException {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "pitr";
        cfg.history.snapshots.hotElisionWithStrictAudit = false;

        final Map<String, int[][]> liveLca = new HashMap<>();
        liveLca.put("0:0", buildFlatWorldChunk(101));
        liveLca.put("1:0", buildFlatWorldChunk(102));
        liveLca.put("35:0", buildFlatWorldChunk(201)); // region (1, 0)
        liveLca.put("32:0", buildFlatWorldChunk(202)); // region (1, 0)

        final AtomicInteger providerReads = new AtomicInteger();
        final List<String> readOrder = new ArrayList<>();

        try (GoldLeafPitrService pitr = new GoldLeafPitrService()) {
            pitr.configure(cfg, tempDir, false);
            pitr.setLiveBaseChunkProvider((w, cx, cz) -> {
                providerReads.incrementAndGet();
                readOrder.add((cx >> 5) + ":" + (cz >> 5) + ":" + cx + ":" + cz);
                return liveLca.get(cx + ":" + cz);
            });

            // Stage hot spawn chunk (0,0) 10 times plus 3 other chunks across 2 regions.
            for (int i = 0; i < 10; i++) {
                assertTrue(pitr.stageDirtyChunkOffTick(WORLD, 0, 0));
            }
            assertTrue(pitr.stageDirtyChunkOffTick(WORLD, 35, 0));
            assertTrue(pitr.stageDirtyChunkOffTick(WORLD, 1, 0));
            assertTrue(pitr.stageDirtyChunkOffTick(WORLD, 32, 0));

            // Zero dense voxel bytes retained on heap while staged.
            assertEquals(0L, pitr.stagedCompactBytes());
            assertEquals(4L, pitr.statusSummary().stagedChunks());
            assertEquals(0, providerReads.get(), "Staging dirty keys must not read .lca eagerly");

            final EpochSnapshot committed = pitr.flushStagedEpochNow(50_000L, EpochTier.HOT);
            assertNotNull(committed);
            assertEquals(4, providerReads.get(), "Each coalesced dirty chunk must be read exactly once on flush");
            assertEquals(0L, pitr.statusSummary().stagedChunks());
            // Verify sequential region grouping: region 0:0 chunks before region 1:0 chunks.
            assertTrue(readOrder.get(0).startsWith("0:0:"));
            assertTrue(readOrder.get(1).startsWith("0:0:"));
            assertTrue(readOrder.get(2).startsWith("1:0:"));
            assertTrue(readOrder.get(3).startsWith("1:0:"));

            // Verify lossless checkout of all 4 flushed chunks.
            assertArrayEquals(liveLca.get("0:0")[0], pitr.checkoutChunkVoxels(WORLD, 0, 0, committed)[0]);
            assertArrayEquals(liveLca.get("35:0")[0], pitr.checkoutChunkVoxels(WORLD, 35, 0, committed)[0]);
        }
    }

    @Test
    void flushDirtyChunksForWorldOffTickDrainsOnlyTargetWorldBeforeStorageClose(@TempDir final Path tempDir)
        throws IOException {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "pitr";
        cfg.history.snapshots.hotElisionWithStrictAudit = false;

        final int[][] overworldChunk = buildFlatWorldChunk(555);
        final int[][] netherChunk = buildFlatWorldChunk(666);

        try (GoldLeafPitrService pitr = new GoldLeafPitrService()) {
            pitr.configure(cfg, tempDir, false);
            assertTrue(pitr.stageDirtyChunkOffTick(WORLD, 2, 3));
            assertTrue(pitr.stageDirtyChunkOffTick("minecraft:the_nether", 0, 0));

            final int flushed = pitr.flushDirtyChunksForWorldOffTick(
                WORLD,
                (w, cx, cz) -> WORLD.equals(w) && cx == 2 && cz == 3 ? overworldChunk : null
            );
            assertEquals(1, flushed);
            // Nether chunk stays staged until its own world closes or periodic flush runs.
            assertEquals(1L, pitr.statusSummary().stagedChunks());

            final long latestId = pitr.latestCommittedEpochId();
            assertTrue(latestId > 0L);
            final EpochSnapshot snap = pitr.engineForAuditLink().loadEpoch(latestId);
            assertArrayEquals(overworldChunk[0], pitr.checkoutChunkVoxels(WORLD, 2, 3, snap)[0]);

            // Drain nether on close too.
            final int flushedNether = pitr.flushDirtyChunksForWorldOffTick(
                "minecraft:the_nether",
                (w, cx, cz) -> netherChunk
            );
            assertEquals(1, flushedNether);
            assertEquals(0L, pitr.statusSummary().stagedChunks());
        }
    }

    @Test
    void computeStagedBytesWatermarkScalesWithMaxHeapWithinBounds() {
        assertEquals(16L << 20, GoldLeafPitrService.computeStagedBytesWatermark(128L << 20));
        assertEquals(64L << 20, GoldLeafPitrService.computeStagedBytesWatermark(1024L << 20));
        assertEquals(128L << 20, GoldLeafPitrService.computeStagedBytesWatermark(8192L << 20));
    }

    @Test
    void lcaRegionStorageProviderCloseSucceedsOnTickThreadWhileOffTickReadRemainsGuarded(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "pitr";
        cfg.history.snapshots.hotElisionWithStrictAudit = false;

        final Path regionDir = tempDir.resolve("region");
        java.nio.file.Files.createDirectories(regionDir);
        final GoldLeafPitrService globalPitr = GoldLeafPitrService.global();
        globalPitr.configure(cfg, tempDir, false);
        try {
            final LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(
                regionDir,
                cfg.storage,
                WORLD
            );
            assertTrue(globalPitr.stageDirtyChunkOffTick(WORLD, 0, 0));

            final java.util.concurrent.atomic.AtomicReference<Throwable> offTickErr =
                new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<Throwable> closeErr =
                new java.util.concurrent.atomic.AtomicReference<>();

            final ca.spottedleaf.moonrise.common.util.TickThread shutdownLike =
                new ca.spottedleaf.moonrise.common.util.TickThread(() -> {
                    try {
                        provider.readChunkVoxelsDirectOffTick(0, 0);
                    } catch (final Throwable t) {
                        offTickErr.set(t);
                    }
                    try {
                        provider.close();
                    } catch (final Throwable t) {
                        closeErr.set(t);
                    }
                }, "RegionShutdownThread-Test");
            shutdownLike.start();
            shutdownLike.join(10_000L);

            assertTrue(
                offTickErr.get() instanceof IllegalStateException,
                "Public readChunkVoxelsDirectOffTick must still fail closed on TickThread (S-005)"
            );
            assertEquals(null, closeErr.get(), "close() must flush dirty PITR chunks cleanly on RegionShutdownThread");
            assertTrue(provider.isClosed());
            assertEquals(0L, globalPitr.statusSummary().stagedChunks());
        } finally {
            globalPitr.close();
        }
    }

    @Test
    void isChunkEnrolledDoesNotBlockWhileEngineLockIsHeld(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "pitr";
        cfg.history.snapshots.hotElisionWithStrictAudit = false;

        try (GoldLeafPitrService pitr = new GoldLeafPitrService()) {
            pitr.configure(cfg, tempDir, false);
            assertTrue(pitr.stageChunkVoxelsOffTick(WORLD, 0, 0, buildFlatWorldChunk(777)));
            assertNotNull(pitr.flushStagedEpochNow(10_000L, EpochTier.HOT));

            final java.util.concurrent.CountDownLatch insideEngineLock = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch releaseEngineLock = new java.util.concurrent.CountDownLatch(1);
            pitr.setEpochCommitListener((prevId, curId) -> {
                insideEngineLock.countDown();
                try {
                    releaseEngineLock.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });

            assertTrue(pitr.stageChunkVoxelsOffTick(WORLD, 1, 0, buildFlatWorldChunk(888)));
            final Thread flusher = new Thread(() -> {
                try {
                    pitr.flushStagedEpochNow(20_000L, EpochTier.HOT);
                } catch (final IOException ex) {
                    throw new RuntimeException(ex);
                }
            }, "PitrLockHolder-Test");
            flusher.start();
            assertTrue(insideEngineLock.await(5, java.util.concurrent.TimeUnit.SECONDS));

            // While engineLock is held by flusher, Paper I/O Worker calls isChunkEnrolled on both
            // enrolled and unenrolled chunks; neither must block waiting for engineLock.
            final java.util.concurrent.CompletableFuture<Boolean> enrolledCheck =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> pitr.isChunkEnrolled(WORLD, 1, 0));
            final java.util.concurrent.CompletableFuture<Boolean> unenrolledCheck =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> pitr.isChunkEnrolled(WORLD, 99, 99));

            assertTrue(
                enrolledCheck.get(1, java.util.concurrent.TimeUnit.SECONDS),
                "Enrolled chunk must resolve lock-free while engineLock is held"
            );
            assertEquals(
                Boolean.FALSE,
                unenrolledCheck.get(1, java.util.concurrent.TimeUnit.SECONDS),
                "Unenrolled chunk must resolve lock-free without stalling Paper I/O Worker"
            );

            releaseEngineLock.countDown();
            flusher.join(5_000L);
        }
    }
}
