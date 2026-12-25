package dev.leafcraft.goldleaf.audit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.GlobalStatusPlane;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.diagnostics.GoldLeafHistoryCommand;
import dev.leafcraft.goldleaf.storage.GoldLeafChunkDataReadService;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrService;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.history.WorldHistoryService.ResolutionPolicy;
import io.papermc.paper.history.WorldHistoryService.ResolutionQuality;
import io.papermc.paper.history.WorldHistoryService.TemporalBlockResult;
import io.papermc.paper.history.WorldHistoryService.TemporalEntityResult;
import io.papermc.paper.history.WorldHistoryService.TemporalMetricsResult;
import io.papermc.paper.history.WorldHistoryService.TemporalQuery;
import io.papermc.paper.history.WorldHistoryService.TemporalReadOutcome;
import io.papermc.paper.history.WorldHistoryService.TemporalWorldView;
import io.papermc.paper.spi.PaperChunkDataReadSpi;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ChunkNbtData;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ReadSource;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatStatusSpi.EntityStatusSnapshot;
import io.papermc.paper.spi.PaperCompatStatusSpi.RegionStatusDelta;
import io.papermc.paper.spi.PaperHistorySpi;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 verification suite for scoped async {@link TemporalWorldView} reads,
 * {@code PaperChunkDataReadSpi#readChunkNbtAtAsync}, and {@code goldleaf-ADR-044} Class 1
 * synchronous locality-routed temporal getters ({@code goldleaf-ADR-044}, {@code goldleaf-ADR-054},
 * {@code goldleaf-ADR-055}, {@code S-002}, {@code S-004}, {@code S-005}).
 */
final class TemporalReadViewsAndLocalityTest {

    @AfterEach
    void cleanSystemPropertiesAndStaticSpis() {
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);
        PaperHistorySpi.resetDefault();
        WorldHistoryService.register(null);
    }

    @Test
    void scopedAsyncWorldViewPinsEpochProtectsCompactionReadsAllLayersAndClosesIdempotently(
        @TempDir final Path tempDir
    ) throws Exception {
        final GoldLeafConfig cfg = enabledHistoryConfig();
        final AtomicLong clock = new AtomicLong(10_000L);
        final GlobalStatusPlane statusPlane = new GlobalStatusPlane(clock::get);
        final UUID playerId = UUID.randomUUID();
        statusPlane.seedPlayerJoin(new EntityStatusSnapshot(
            playerId, "Builder", "world", 12.5d, 64.0d, -3.5d, 45.0f, 10.0f,
            19.0d, 20.0d, 18, 0, 7, true, true, false, null, 100L
        ));

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService();
             GoldLeafWorldHistoryService svc = newService(pitr, audit)) {
            svc.setTickThreadDetectorForTest(() -> false);
            svc.setStatusProviderSupplierForTest(() -> statusPlane);
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            svc.reconfigure(cfg);

            // Epoch 1 at wallTime 10_000 ms: overworld minSectionY=-4 -> y=16 is section index 5, ly=0.
            final int[][] ep1Sections = new int[24][4096];
            ep1Sections[5][(0 << 8) | (3 << 4) | 2] = 17; // (2, 16, 3)
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, ep1Sections);
            final byte[] chestNbt = encodeSimpleTag("minecraft:chest", 2, 16, 3);
            pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK, "minecraft:overworld", 0, 0, 0, Map.of("2,16,3", chestNbt)
            );
            final byte[] entityNbt = encodeSimpleTag("minecraft:cow", 4, 16, 4);
            pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_ENTITY_POI, "minecraft:overworld", 0, 0, 0, Map.of("cow-1", entityNbt)
            );
            final byte[] playerDat = "player-inv-v1".getBytes(StandardCharsets.UTF_8);
            final int pHash = playerId.hashCode();
            pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_PLAYERDATA,
                "global",
                (pHash >>> 10) & 255,
                (pHash >>> 18) & 255,
                pHash & 1023,
                Map.of(playerId + ".dat", playerDat)
            );
            assertNotNull(pitr.flushStagedEpochNow(10_000L, EpochTier.HOT));

            // Epoch 2 at wallTime 20_000 ms: overwrites (2, 16, 3) and adds higher block at (2, 32, 3).
            final int[][] ep2Sections = new int[24][4096];
            ep2Sections[5][(0 << 8) | (3 << 4) | 2] = 42;
            ep2Sections[6][(0 << 8) | (3 << 4) | 2] = 55; // (2, 32, 3)
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, ep2Sections);
            assertNotNull(pitr.flushStagedEpochNow(20_000L, EpochTier.HOT));

            // Open scoped view pinned to wallTime 15_000 ms -> resolves Epoch 1.
            final TemporalWorldView view = svc.openWorldViewAsync(
                "world",
                TemporalQuery.atWallTimeMillis(15_000L),
                WorldHistoryService.LAYER_ALL,
                ResolutionPolicy.EPOCH_ONLY
            ).join();

            assertEquals(ResolutionQuality.EPOCH_APPROXIMATED, view.provenance().quality());
            assertEquals(1L, view.provenance().resolvedEpochId());
            assertEquals(10_000L, view.provenance().resolvedWallTimeMillis());
            assertFalse(view.provenance().partialOrDegraded());
            assertEquals(1, pitr.activePinnedEpochCount());
            assertEquals(Set.of(1L), pitr.activePinnedEpochIds());

            // Run compaction far in the future while view holds pin -> Epoch 1 MUST survive (S-002).
            pitr.compactNow(10_000L + 400L * 24L * 3600L * 1000L, Set.of());

            assertEquals(GoldLeafWorldHistoryService.decodeBlockStateSpec(17), view.getBlockState(2, 16, 3));
            assertEquals("minecraft:air", view.getBlockState(2, 32, 3));
            assertEquals(16, view.getHighestBlockY(2, 3));

            final byte[] readChest = view.getContainerNbt(2, 16, 3);
            assertArrayEquals(chestNbt, readChest);
            assertNotNull(readChest);
            readChest[0] ^= (byte) 0xFF; // Mutating returned array must not corrupt view.
            assertArrayEquals(chestNbt, view.getContainerNbt(2, 16, 3));

            assertEquals(1, view.getEntityNbtInChunk(0, 0).size());
            assertArrayEquals(entityNbt, view.getEntityNbtInChunk(0, 0).get("cow-1"));
            assertArrayEquals(playerDat, view.getPlayerDataNbt(playerId));

            final WorldHistoryService.TemporalEntityStatus entityStatus = view.getEntityStatus(playerId);
            assertNotNull(entityStatus);
            assertEquals("Builder", entityStatus.name());
            assertEquals(12.5d, entityStatus.x());

            // Idempotent close releases pin cleanly and rejects subsequent reads (S-002, S-006).
            view.close();
            view.close();
            assertTrue(view.isClosed());
            assertEquals(0, pitr.activePinnedEpochCount());
            assertThrows(IllegalStateException.class, () -> view.getBlockState(2, 16, 3));
            assertThrows(IllegalStateException.class, () -> view.getHighestBlockY(2, 3));
            assertThrows(IllegalStateException.class, () -> view.getContainerNbt(2, 16, 3));
            assertThrows(IllegalStateException.class, () -> view.getPlayerDataNbt(playerId));
        }
    }

    @Test
    void scopedViewReplaysSubEpochAuditActionsAndEnforcesS005OnTickThreads(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = enabledHistoryConfig();
        final AtomicBoolean onTick = new AtomicBoolean(false);

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService();
             GoldLeafWorldHistoryService svc = newService(pitr, audit)) {
            svc.setTickThreadDetectorForTest(onTick::get);
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            svc.reconfigure(cfg);

            final int[][] sections = new int[24][4096];
            sections[8][(0 << 8) | (5 << 4) | 5] = 10; // (5, 64, 5) -> section 8 (minSectionY=-4 -> y=64..79)
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, sections);
            assertNotNull(pitr.flushStagedEpochNow(5_000L, EpochTier.HOT));

            final int actor = audit.resolveOrRegisterActor(UUID.randomUUID(), "Mason");
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 100L, 5, 64, 5, actor, LcauArchiveFormat.ACTION_BLOCK_PLACE, 10, 20, 0, 1L
            ));
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 200L, 5, 64, 5, actor, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 20, 30, 0, 2L
            ));
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 300L, 5, 64, 5, actor, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 30, 40, 0, 3L
            ));

            try (TemporalWorldView view = svc.openWorldViewAsync(
                "world",
                TemporalQuery.atServerTick(250L),
                WorldHistoryService.LAYER_VOXEL,
                ResolutionPolicy.EXACT_IF_AVAILABLE
            ).join()) {
                assertEquals(ResolutionQuality.EXACT_TICK, view.provenance().quality());
                assertEquals(GoldLeafWorldHistoryService.decodeBlockStateSpec(30), view.getBlockState(5, 64, 5));

                // Switching to tick thread prohibits cold chunk checkout from disk (S-005).
                onTick.set(true);
                final IllegalStateException ex = assertThrows(
                    IllegalStateException.class,
                    () -> view.getBlockState(128, 64, 128)
                );
                assertTrue(ex.getMessage().contains("S-005"));
            }
        }
    }

    @Test
    void adr044SyncLocalityGettersServeRamRingsOnTickThreadsFailClosedOnColdAndFallbackOffTick(
        @TempDir final Path tempDir
    ) throws Exception {
        final GoldLeafConfig cfg = enabledHistoryConfig();
        final AtomicBoolean onTick = new AtomicBoolean(true);
        final AtomicLong clock = new AtomicLong(50_000L);
        final GlobalStatusPlane statusPlane = new GlobalStatusPlane(clock::get);
        final UUID playerId = UUID.randomUUID();
        statusPlane.seedPlayerJoin(new EntityStatusSnapshot(
            playerId, "Scout", "world", 10.0d, 70.0d, 20.0d, 0.0f, 0.0f,
            20.0d, 20.0d, 20, 0, 1, true, true, false, null, 100L
        ));
        clock.set(51_000L);
        statusPlane.publishRegionStatusDelta(new RegionStatusDelta(
            1L, "world",
            new EntityStatusSnapshot(
                playerId, "Scout", "world", 25.0d, 70.0d, 20.0d, 0.0f, 0.0f,
                16.0d, 20.0d, 19, 0, 2, true, true, false, null, 120L
            ),
            false
        ));
        statusPlane.drainPendingDeltas();
        statusPlane.recordRegionTickMetrics(1L, "world", 15_000_000L, 1, 16);

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService();
             GoldLeafWorldHistoryService svc = newService(pitr, audit)) {
            svc.setTickThreadDetectorForTest(onTick::get);
            svc.setStatusProviderSupplierForTest(() -> statusPlane);
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            svc.reconfigure(cfg);

            // Commit Epoch 1 at wallTime 10_000 ms for cold-archive verification.
            final int[][] ep1 = new int[24][4096];
            ep1[8][(0 << 8) | (1 << 4) | 1] = 77; // (1, 64, 1)
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, ep1);
            assertNotNull(pitr.flushStagedEpochNow(10_000L, EpochTier.HOT));

            // Stage in-RAM chunk voxels for (3, 64, 3) to test UNMODIFIED_SINCE_TARGET baseline on tick thread.
            final int[][] staged = new int[24][4096];
            staged[8][(0 << 8) | (3 << 4) | 3] = 88;
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, staged);

            // Record recent mutations in RegionAuditRing (ticks 100 and 150).
            final int actor = audit.resolveOrRegisterActor(playerId, "Scout");
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 100L, 2, 64, 2, actor, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 11, 0, 1L
            ));
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 150L, 2, 64, 2, actor, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 11, 22, 0, 2L
            ));

            // --- ON TICK THREAD (ADR-044 Class 1) ---
            // 1) Exact hit directly from RegionAuditRing (no disk I/O).
            final TemporalBlockResult tick120 = svc.getBlockStateAt("world", 2, 64, 2, TemporalQuery.atServerTick(120L));
            assertEquals(TemporalReadOutcome.HIT, tick120.outcome());
            assertEquals(ResolutionQuality.EXACT_TICK, tick120.quality());
            assertEquals(GoldLeafWorldHistoryService.decodeBlockStateSpec(11), tick120.blockStateSpec());

            // 2) Unmodified block within ring coverage served from RAM stagedVoxels on tick thread.
            final TemporalBlockResult unmodified = svc.getBlockStateAt("world", 3, 64, 3, TemporalQuery.atServerTick(120L));
            assertEquals(TemporalReadOutcome.HIT, unmodified.outcome());
            assertEquals(ResolutionQuality.EXACT_TICK, unmodified.quality());
            assertEquals(GoldLeafWorldHistoryService.decodeBlockStateSpec(88), unmodified.blockStateSpec());

            // 3) Cold disk query on tick thread MUST fail closed without blocking (S-005).
            final TemporalBlockResult coldOnTick = svc.getBlockStateAt("world", 1, 64, 1, TemporalQuery.atEpochId(1L));
            assertEquals(TemporalReadOutcome.REJECTED_COLD_ON_TICK_THREAD, coldOnTick.outcome());
            assertNull(coldOnTick.blockStateSpec());

            // 4) Entity status & server metrics served lock-free from GlobalStatusPlane rings on tick thread.
            final TemporalEntityResult entityAt100 = svc.getEntityStatusAt(playerId, TemporalQuery.atServerTick(100L));
            assertEquals(TemporalReadOutcome.HIT, entityAt100.outcome());
            assertEquals(ResolutionQuality.EXACT_TICK, entityAt100.quality());
            assertNotNull(entityAt100.status());
            assertEquals(10.0d, entityAt100.status().x());

            final TemporalMetricsResult metricsAt51s = svc.getServerMetricsAt(TemporalQuery.atWallTimeMillis(51_000L));
            assertEquals(TemporalReadOutcome.HIT, metricsAt51s.outcome());
            assertNotNull(metricsAt51s.metrics());
            assertEquals(1, metricsAt51s.metrics().activeRegionCount());

            // 5) Strict locality QA mode rejects tick-thread temporal reads cleanly (ADR-044 COMPAT-01/09).
            System.setProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY, "true");
            assertEquals(
                TemporalReadOutcome.REJECTED_STRICT_MODE,
                svc.getBlockStateAt("world", 2, 64, 2, TemporalQuery.atServerTick(120L)).outcome()
            );
            assertEquals(
                TemporalReadOutcome.REJECTED_STRICT_MODE,
                svc.getEntityStatusAt(playerId, TemporalQuery.atServerTick(100L)).outcome()
            );
            assertEquals(
                TemporalReadOutcome.REJECTED_STRICT_MODE,
                svc.getServerMetricsAt(TemporalQuery.atWallTimeMillis(51_000L)).outcome()
            );
            System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);

            // --- OFF TICK THREAD ---
            // Synchronous cold archive fallback succeeds cleanly off-tick (zero S-005 violation).
            onTick.set(false);
            final TemporalBlockResult coldOffTick = svc.getBlockStateAt("world", 1, 64, 1, TemporalQuery.atEpochId(1L));
            assertEquals(TemporalReadOutcome.HIT, coldOffTick.outcome());
            assertEquals(ResolutionQuality.EPOCH_APPROXIMATED, coldOffTick.quality());
            assertEquals(GoldLeafWorldHistoryService.decodeBlockStateSpec(77), coldOffTick.blockStateSpec());
            assertEquals(1L, coldOffTick.resolvedEpochId());
        }
    }

    @Test
    void regionAuditRingNonDestructivePeekIsSafeUnderConcurrentOfferAndDrain() throws Exception {
        final RegionAuditRing ring = new RegionAuditRing("minecraft:overworld", 0, 0, RegionAuditRing.MIN_SLOTS);
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch started = new CountDownLatch(3);
        final ExecutorService pool = Executors.newFixedThreadPool(3);

        try {
            // Producer thread
            pool.submit(() -> {
                started.countDown();
                try {
                    for (int i = 1; i <= 40_000 && failure.get() == null; i++) {
                        final int state = 100 + (i % 50);
                        ring.offer(i, 7, 64, 9, 1, LcauArchiveFormat.ACTION_BLOCK_CHANGE, state - 1, state, 0, i);
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    running.set(false);
                }
            });

            // Off-tick drainer thread
            pool.submit(() -> {
                started.countDown();
                final RegionAuditRing.SoaAuditBatch batch = new RegionAuditRing.SoaAuditBatch(256);
                try {
                    while (running.get() && failure.get() == null) {
                        ring.drainToSoa(batch, 256, 0L);
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });

            // Concurrent lock-free reader thread
            pool.submit(() -> {
                started.countDown();
                try {
                    while (running.get() && failure.get() == null) {
                        final RegionAuditRing.PeekResult res = ring.peekBlockStateAtTick(7, 64, 9, 40_000L, 0L);
                        if (res.status() == RegionAuditRing.PeekStatus.EXACT_STATE) {
                            assertTrue(
                                res.blockStateId() >= 100 && res.blockStateId() < 150,
                                "Observed torn blockStateId: " + res.blockStateId()
                            );
                        }
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });

            assertTrue(started.await(5, TimeUnit.SECONDS));
            pool.shutdown();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
            assertNull(failure.get(), "Concurrent ring peek failed: " + failure.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void paperChunkDataReadSpiReconstructsHistoricalChunkNbtOffTickWithoutPinLeak(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = enabledHistoryConfig();
        try (GoldLeafPitrService pitr = new GoldLeafPitrService()) {
            pitr.configure(cfg, tempDir, false);

            final int[][] ep1 = new int[4][4096];
            ep1[1][(2 << 8) | (3 << 4) | 4] = 9;
            ep1[1][(2 << 8) | (3 << 4) | 5] = 14;
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, ep1);
            pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK,
                "minecraft:overworld",
                0,
                0,
                0,
                Map.of("4,-46,3", encodeSimpleTag("minecraft:barrel", 4, -46, 3))
            );
            pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_ENTITY_POI,
                "minecraft:overworld",
                0,
                0,
                0,
                Map.of("e-1", encodeSimpleTag("minecraft:sheep", 6, -46, 6))
            );
            assertNotNull(pitr.flushStagedEpochNow(10_000L, EpochTier.HOT));

            final int[][] ep2 = new int[4][4096];
            ep2[1][(2 << 8) | (3 << 4) | 4] = 99;
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, ep2);
            assertNotNull(pitr.flushStagedEpochNow(20_000L, EpochTier.HOT));

            final GoldLeafChunkDataReadService readSvc = new GoldLeafChunkDataReadService(
                ignored -> null,
                ignored -> null,
                Runnable::run,
                () -> pitr
            );
            PaperChunkDataReadSpi.register(readSvc);
            try {
                final Optional<ChunkNbtData> opt =
                    PaperChunkDataReadSpi.readChunkNbtAtAsync("world", 0, 0, 15_000L).join();
                assertTrue(opt.isPresent());
                final ChunkNbtData data = opt.get();
                assertEquals(ReadSource.HISTORICAL_ARCHIVE, data.source());
                assertEquals(0, data.chunkX());
                assertEquals(0, data.chunkZ());

                final CompoundTag root = NbtIo.read(
                    new DataInputStream(new ByteArrayInputStream(data.uncompressedNbtBytes())),
                    NbtAccounter.unlimitedHeap()
                );
                assertNotNull(root);
                assertEquals(0, root.getIntOr("xPos", -1));
                assertEquals(0, root.getIntOr("zPos", -1));
                assertEquals(1L, root.getLongOr("GoldLeafEpochId", -1L));
                assertEquals(10_000L, root.getLongOr("GoldLeafEpochWallTimeMs", -1L));

                final ListTag sections = root.getListOrEmpty("sections");
                assertEquals(4, sections.size());
                final CompoundTag sec1 = sections.getCompoundOrEmpty(1);
                final CompoundTag blockStates = sec1.getCompoundOrEmpty("block_states");
                assertEquals(3, blockStates.getListOrEmpty("palette").size());
                assertTrue(blockStates.getLongArray("data").orElse(new long[0]).length > 0);
                assertEquals(1, root.getListOrEmpty("block_entities").size());
                assertEquals(1, root.getListOrEmpty("entities").size());
                assertEquals(0, pitr.activePinnedEpochCount(), "Transient historical read must unpin epoch (S-002)");
            } finally {
                PaperChunkDataReadSpi.resetDefault();
            }
        }
    }

    @Test
    void benchmarkTemporalGetterLatenciesP50AndP95(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = enabledHistoryConfig();
        cfg.history.snapshots.hotRetentionHours = 1;
        cfg.history.snapshots.warmEpochIntervalMinutes = 60;
        cfg.history.snapshots.warmRetentionDays = 2;
        cfg.history.snapshots.coldRetentionDays = 30;
        cfg.history.actions.linkSnapshots = true;

        final long hourMs = 3_600_000L;
        final long dayMs = 86_400_000L;
        final long nowMs = 30L * dayMs;
        final AtomicLong clock = new AtomicLong(nowMs);
        final GlobalStatusPlane statusPlane = new GlobalStatusPlane(clock::get);
        final UUID playerId = UUID.randomUUID();
        for (int i = 0; i < 32; i++) {
            clock.set(nowMs - (32 - i) * 1_000L);
            statusPlane.seedPlayerJoin(new EntityStatusSnapshot(
                playerId, "BenchPlayer", "world", 10.0d + i, 64.0d, 10.0d, 0.0f, 0.0f,
                20.0d, 20.0d, 20, 0, 5, true, true, false, null, 100_000L + i * 20L
            ));
            statusPlane.recordRegionTickMetrics(1L, "world", 12_000_000L + i * 10_000L, 1, 64);
        }

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService();
             GoldLeafWorldHistoryService svc = newService(pitr, audit)) {
            final AtomicBoolean onTick = new AtomicBoolean(false);
            svc.setTickThreadDetectorForTest(onTick::get);
            svc.setStatusProviderSupplierForTest(() -> statusPlane);
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            svc.reconfigure(cfg);

            // Populate 14 days of skip-point history across 16 chunks so compaction creates
            // COLD_24H_ANCHOR and WARM_1H_REVERSE_DIFF epochs.
            final int totalChunks = 16;
            final int[][] baseSec = new int[24][4096];
            baseSec[5][(0 << 8) | (3 << 4) | 2] = 17; // (2, 16, 3)

            // Cold 24h epoch (10 days ago, tick 10_000)
            for (int cx = 0; cx < totalChunks; cx++) {
                final int[][] sec = new int[24][4096];
                sec[5][(0 << 8) | (3 << 4) | 2] = 100 + cx;
                pitr.stageChunkVoxelsOffTick("minecraft:overworld", cx, 0, sec);
            }
            assertNotNull(pitr.flushStagedEpochCoCompressedNow(nowMs - 10L * dayMs, EpochTier.HOT, false, 10_000L));

            // Warm 1h epoch (10 hours ago, tick 50_000) - mutate only chunk 0
            final int[][] warmChunk0 = new int[24][4096];
            warmChunk0[5][(0 << 8) | (3 << 4) | 2] = 55;
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, warmChunk0);
            assertNotNull(pitr.flushStagedEpochCoCompressedNow(nowMs - 10L * hourMs, EpochTier.HOT, false, 50_000L));

            // Record flushed audit mutation at tick 50_500 (after warm skip point 50_000) on (2, 16, 3)
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 50_500L, 2, 16, 3, 1, LcauArchiveFormat.ACTION_BLOCK_PLACE, 55, 77, 0, 1L
            );
            audit.drainAllRingsNow(2L, 2L);
            audit.runCoalescedMaintenanceNow();

            // Newest Hot anchor (5m ago, tick 90_000) - mutate chunk 1 so chunk 0..15 stay inherited
            final int[][] hotChunk1 = new int[24][4096];
            hotChunk1[5][(0 << 8) | (3 << 4) | 2] = 91;
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 1, 0, hotChunk1);
            assertNotNull(pitr.flushStagedEpochCoCompressedNow(nowMs - 300_000L, EpochTier.HOT, false, 90_000L));

            pitr.compactNow(nowMs, Set.of());

            // Hot RAM ring mutation at tick 100_100 (unflushed in RegionAuditRing)
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 100_100L, 2, 16, 3, 1, LcauArchiveFormat.ACTION_BLOCK_PLACE, 77, 88, 0, 2L
            );

            final int warmup = 150;
            final int iters = 400;

            // 1. getEntityStatusAt (RAM ring, tick-thread safe)
            onTick.set(true);
            final long[] entityNs = timeNanos(warmup, iters, () -> {
                final TemporalEntityResult r = svc.getEntityStatusAt(playerId, TemporalQuery.atServerTick(100_300L));
                assertEquals(TemporalReadOutcome.HIT, r.outcome());
            });

            // 2. getServerMetricsAt (RAM ring, tick-thread safe)
            final long[] metricsNs = timeNanos(warmup, iters, () -> {
                final TemporalMetricsResult r = svc.getServerMetricsAt(TemporalQuery.atWallTimeMillis(nowMs - 5_000L));
                assertEquals(TemporalReadOutcome.HIT, r.outcome());
            });

            // 3. getBlockStateAt (Hot RAM RegionAuditRing hit, tick-thread safe)
            final long[] hotRamBlockNs = timeNanos(warmup, iters, () -> {
                final TemporalBlockResult r = svc.getBlockStateAt(
                    "minecraft:overworld", 2, 16, 3, TemporalQuery.atServerTick(100_100L)
                );
                assertEquals(TemporalReadOutcome.HIT, r.outcome());
            });

            // 4. TemporalWorldView#getBlockState (same-chunk cursor hit, EPOCH_ONLY)
            onTick.set(false);
            final long[] cursorHitNs;
            try (TemporalWorldView view = svc.openWorldViewAsync(
                "minecraft:overworld",
                TemporalQuery.atWallTimeMillis(nowMs - 10L * dayMs),
                WorldHistoryService.LAYER_VOXEL,
                ResolutionPolicy.EPOCH_ONLY
            ).join()) {
                assertNotNull(view.getBlockState(2, 16, 3)); // prime single-slot cursor
                cursorHitNs = timeNanos(warmup, iters, () -> assertNotNull(view.getBlockState(2, 16, 3)));
            }

            // 5. getBlockStateAt (Cold 24h COLD_24H_ANCHOR, off-tick)
            final long[] coldAnchorNs = timeNanos(warmup, iters, () -> {
                final TemporalBlockResult r = svc.getBlockStateAt(
                    "minecraft:overworld", 2, 16, 3, TemporalQuery.atWallTimeMillis(nowMs - 10L * dayMs)
                );
                assertEquals(TemporalReadOutcome.HIT, r.outcome());
            });

            // 6. getBlockStateAt (Warm 1h WARM_1H_REVERSE_DIFF inherited chunk 5, off-tick)
            final long[] warmReverseDiffNs = timeNanos(warmup, iters, () -> {
                final TemporalBlockResult r = svc.getBlockStateAt(
                    "minecraft:overworld", 5 * 16 + 2, 16, 3, TemporalQuery.atWallTimeMillis(nowMs - 10L * hourMs)
                );
                assertEquals(TemporalReadOutcome.HIT, r.outcome());
            });

            // 7. getBlockStateAt (Warm skip point + clamped [50_000, 50_600] LCAU audit replay, off-tick)
            final long[] clampedReplayNs = timeNanos(warmup, iters, () -> {
                final TemporalBlockResult r = svc.getBlockStateAt(
                    "minecraft:overworld", 2, 16, 3, TemporalQuery.atServerTick(50_600L)
                );
                assertEquals(TemporalReadOutcome.HIT, r.outcome());
                assertEquals(ResolutionQuality.EXACT_TICK, r.quality());
            });

            System.out.printf(
                "[TemporalGetterBench p50/p95]%n"
                    + "  getEntityStatusAt (RAM ring):            p50=%.2f us, p95=%.2f us%n"
                    + "  getServerMetricsAt (RAM ring):           p50=%.2f us, p95=%.2f us%n"
                    + "  TemporalWorldView#getBlockState (hit):   p50=%.2f us, p95=%.2f us%n"
                    + "  getBlockStateAt (Hot RAM ring):          p50=%.2f us, p95=%.2f us%n"
                    + "  getBlockStateAt (Cold 24h anchor):       p50=%.2f us, p95=%.2f us%n"
                    + "  getBlockStateAt (Warm 1h star-rev-diff): p50=%.2f us, p95=%.2f us%n"
                    + "  getBlockStateAt (Clamped LCAU replay):   p50=%.2f us, p95=%.2f us%n",
                percentileUs(entityNs, 50), percentileUs(entityNs, 95),
                percentileUs(metricsNs, 50), percentileUs(metricsNs, 95),
                percentileUs(cursorHitNs, 50), percentileUs(cursorHitNs, 95),
                percentileUs(hotRamBlockNs, 50), percentileUs(hotRamBlockNs, 95),
                percentileUs(coldAnchorNs, 50), percentileUs(coldAnchorNs, 95),
                percentileUs(warmReverseDiffNs, 50), percentileUs(warmReverseDiffNs, 95),
                percentileUs(clampedReplayNs, 50), percentileUs(clampedReplayNs, 95)
            );
        }
    }

    private static long[] timeNanos(final int warmup, final int iters, final Runnable fn) {
        for (int i = 0; i < warmup; i++) {
            fn.run();
        }
        final long[] samples = new long[iters];
        for (int i = 0; i < iters; i++) {
            final long t0 = System.nanoTime();
            fn.run();
            samples[i] = System.nanoTime() - t0;
        }
        Arrays.sort(samples);
        return samples;
    }

    private static double percentileUs(final long[] sortedNs, final int pct) {
        final int idx = Math.min(sortedNs.length - 1, (sortedNs.length * pct) / 100);
        return sortedNs[idx] / 1_000.0d;
    }

    private static GoldLeafConfig enabledHistoryConfig() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "hist/snapshots";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = true;
        return cfg;
    }

    private static GoldLeafWorldHistoryService newService(
        final GoldLeafPitrService pitr,
        final GoldLeafAuditService audit
    ) {
        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            2,
            (regionKey, ops, relight, notify) -> CompletableFuture.completedFuture(
                new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 1)
            )
        );
        final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
            pitr, audit, null, null, System::currentTimeMillis
        );
        return new GoldLeafWorldHistoryService(pitr, audit, bulkSvc, cmd);
    }

    private static byte[] encodeSimpleTag(final String id, final int x, final int y, final int z) throws Exception {
        final CompoundTag tag = new CompoundTag();
        tag.putString("id", id);
        tag.putInt("x", x);
        tag.putInt("y", y);
        tag.putInt("z", z);
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(tag, dos);
        }
        return baos.toByteArray();
    }
}
