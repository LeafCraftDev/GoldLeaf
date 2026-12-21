package dev.leafcraft.goldleaf.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.GoldLeafBootstrap;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.diagnostics.GoldLeafHistoryCommand;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrService;
import dev.leafcraft.goldleaf.storage.StorageBootstrapRegistrar;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import io.papermc.paper.spi.PaperHistorySpi;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link RegionAuditRing}, {@link GoldLeafAuditService},
 * {@link GoldLeafAuditRollbackCoordinator}, and {@link GoldLeafCoreProtectApiBridge}
 * ({@code goldleaf-ADR-055}, {@code REQ-GL-STOR-011}, {@code AUDIT-04..08}, {@code S-003..S-005}).
 */
public class GoldLeafAuditRuntimeTest {

    @Test
    void regionAuditRingPacksNegativeCoordsAndDropsDeterministicallyWhenFull() {
        assertThrows(IllegalArgumentException.class, () -> new RegionAuditRing("w", 0, 0, 1000));
        assertThrows(IllegalArgumentException.class, () -> new RegionAuditRing("w", 0, 0, 512));

        final RegionAuditRing ring = new RegionAuditRing("minecraft:overworld", -1, -2, 1_024);
        assertTrue(ring.offer(100L, -12345, -64, -67890, 42, LcauArchiveFormat.ACTION_BLOCK_BREAK, 1, 0, 0, 999L));
        assertTrue(ring.offer(101L, 33000, 319, 12, 7, LcauArchiveFormat.ACTION_CONTAINER_REMOVE, 264, 0, -16, 0L));

        // Fill remaining 1022 slots and verify 1025th drops non-blockingly (S-004, S-005)
        for (int i = 0; i < 1_022; i++) {
            assertTrue(ring.offer(200L + i, i, 64, 0, 1, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 1, 0, 0L));
        }
        assertFalse(ring.offer(9999L, 0, 64, 0, 1, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 1, 0, 0L));
        assertEquals(1L, ring.droppedEvents());

        final List<AuditEvent> drained = new ArrayList<>();
        assertEquals(1_024, ring.drainTo(drained, 2_048, 0L));
        final AuditEvent first = drained.get(0);
        assertEquals(-12345, first.x());
        assertEquals(-64, first.y());
        assertEquals(-67890, first.z());
        assertEquals(42, first.actorId());
        assertEquals(999L, first.rootCauseId());

        final AuditEvent second = drained.get(1);
        assertEquals(319, second.y());
        assertEquals(-16, second.amount());
    }

    @Test
    void auditRingDrainLinkedSnapshotsConflictAwareRollbackAndOfflinePeerRefusal(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "hist/snapshots";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = true;

        final Map<String, String> applied = new LinkedHashMap<>();
        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> {
                for (final BlockEditOp op : ops) {
                    applied.put(op.x() + "," + op.y() + "," + op.z(), op.blockStateSpec());
                }
                return CompletableFuture.completedFuture(
                    new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 1)
                );
            }
        );

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            assertTrue(audit.isActive());
            assertTrue(audit.statusSummary().linkedToSnapshots());

            final int griefer = audit.resolveOrRegisterActor(UUID.randomUUID(), "Griefer");
            final int bob = audit.resolveOrRegisterActor(UUID.randomUUID(), "Bob");
            final long causeId = audit.allocateRootCauseId();

            // Griefer breaks (1,64,1) and (2,64,1) under causeId; Bob later rebuilds (2,64,1)
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 10L, 1, 64, 1, griefer, LcauArchiveFormat.ACTION_BLOCK_BREAK, 4, 0, 0, causeId
            ));
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 11L, 2, 64, 1, griefer, LcauArchiveFormat.ACTION_BLOCK_BREAK, 4, 0, 0, causeId
            ));
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 20L, 2, 64, 1, bob, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 98, 0, 0L
            ));
            assertEquals(3, audit.drainAllRingsNow(0L, 0L));

            // Rebuild sidecar to EXACT_HASH and verify archive health
            assertEquals(1, audit.rebuildSidecarsOffTick(SidecarMode.EXACT_HASH));
            assertTrue(audit.verifyArchive().healthy());

            // 1. Conflict-aware causal undo preserves Bob's newer block at (2,64,1) and reverts only (1,64,1)
            final GoldLeafAuditRollbackCoordinator coord = new GoldLeafAuditRollbackCoordinator(
                audit, bulkSvc, id -> "state:" + id
            );
            final GoldLeafAuditRollbackCoordinator.PreparedRollback plan = coord.planCausalUndo(
                "minecraft:overworld", causeId, ConflictPolicy.PRESERVE_NEWER, ContainerPolicy.QUARANTINE_DIFF, 100
            );
            assertEquals(1, plan.edits().size());
            assertEquals(1, plan.skippedNewerConflicts());

            final GoldLeafAuditRollbackCoordinator.RollbackExecutionReport rep = coord.executeRollback(
                plan, UUID.randomUUID(), "Mod", ClaimVerifier.ALLOW_ALL, "reject", false
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, rep.statusCode());
            assertEquals(1, rep.appliedLocalBlocks());
            assertEquals("state:4", applied.get("1,64,1"));
            assertFalse(applied.containsKey("2,64,1"));

            // 2. Fail-closed STATUS_CONFLICT_UNVERIFIED when remote S_storage peer returns partial coverage (bit0=0)
            final GoldLeafAuditRollbackCoordinator unverifiedCoord = new GoldLeafAuditRollbackCoordinator(
                audit,
                bulkSvc,
                id -> "state:" + id,
                (w, rx, rz) -> new GoldLeafPitrRestoreCoordinator.RegionLocality(
                    GoldLeafPitrRestoreCoordinator.RegionOwnership.LOCAL, "local", 1L
                ),
                null,
                req -> new LshdHistoryRpcCodec.ConflictCheckResponse(
                    LshdHistoryRpcCodec.COVERAGE_PARTIAL_DEGRADED, 1, 1, 100L, List.of()
                )
            );
            final GoldLeafAuditRollbackCoordinator.PreparedRollback unverifiedPlan = unverifiedCoord.planPlayerRollback(
                "minecraft:overworld", griefer, 0, 60, 0, 5, 70, 5, 0L, 100L,
                ConflictPolicy.PRESERVE_NEWER, ContainerPolicy.QUARANTINE_DIFF, 100
            );
            assertFalse(unverifiedPlan.coverageComplete());
            final GoldLeafAuditRollbackCoordinator.RollbackExecutionReport refused = unverifiedCoord.executeRollback(
                unverifiedPlan, UUID.randomUUID(), "Mod", ClaimVerifier.ALLOW_ALL, "reject", false
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_CONFLICT_UNVERIFIED, refused.statusCode());

            // 3. conflicts:overwrite-with-audit denied without goldleaf.history.override
            final GoldLeafAuditRollbackCoordinator.PreparedRollback overwritePlan = coord.planCausalUndo(
                "minecraft:overworld", causeId, ConflictPolicy.OVERWRITE_ALL, ContainerPolicy.QUARANTINE_DIFF, 100
            );
            final GoldLeafAuditRollbackCoordinator.RollbackExecutionReport deniedOverwrite = coord.executeRollback(
                overwritePlan, UUID.randomUUID(), "Mod", ClaimVerifier.ALLOW_ALL, "reject", false
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_POLICY_DISABLED, deniedOverwrite.statusCode());

            // 4. CoreProtectAPI bridge disabled by default, works losslessly when opted in (zero SQL)
            final GoldLeafCoreProtectApiBridge disabledBridge = GoldLeafCoreProtectApiBridge.fromConfig(audit, cfg);
            assertFalse(disabledBridge.isEnabled());
            assertFalse(disabledBridge.logPlacement("Alice", "minecraft:overworld", 5, 64, 5, 0, 1, 50L));

            cfg.history.actions.coreProtectApiCompat = true;
            final GoldLeafCoreProtectApiBridge enabledBridge = GoldLeafCoreProtectApiBridge.fromConfig(audit, cfg);
            assertTrue(enabledBridge.testApi());
            assertTrue(enabledBridge.logPlacement("Alice", "minecraft:overworld", 5, 64, 5, 0, 1, 50L));
            assertEquals(1, audit.drainAllRingsNow(0L, 0L));
            assertTrue(enabledBridge.hasPlaced("Alice", "minecraft:overworld", 5, 64, 5, 0L, 100L));
            assertEquals(1, enabledBridge.blockLookup("minecraft:overworld", 5, 64, 5, 0L, 100L).size());

            // 5. O(1) whole-segment purge
            assertTrue(audit.purgeOlderThanOffTick(1_000L) >= 1);
        }
    }

    @Test
    void storageBootstrapRegistersWorldHistoryServiceAndShutdownDrainsCleanly(@TempDir final Path tempDir) {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = tempDir.resolve("snapshots").toString();
        cfg.history.actions.enabled = false;
        try {
            WorldHistoryService.register(null);
            PaperHistorySpi.register(null);
            StorageBootstrapRegistrar.registerStorageProviders(cfg);
            assertSame(GoldLeafWorldHistoryService.global(), WorldHistoryService.get());
            assertSame(GoldLeafWorldHistoryService.global(), PaperHistorySpi.get());
            assertTrue(WorldHistoryService.get().isSnapshotsEnabled());
            assertFalse(WorldHistoryService.get().isActionsEnabled());
        } finally {
            GoldLeafBootstrap.shutdown();
        }
    }

    @Test
    void coreProtectCompatViewReturnsDocumentedTenColumnRowLayout(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = false;
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.coreProtectApiCompat = true;

        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService();
        final WorldHistoryService previousHistory = WorldHistoryService.get();
        final PaperHistorySpi.Provider previousSpi = PaperHistorySpi.get();
        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService();
             GoldLeafWorldHistoryService history = new GoldLeafWorldHistoryService(
                 pitr, audit, bulkSvc, new GoldLeafHistoryCommand(pitr, audit, null, null, System::currentTimeMillis)
             )) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            history.reconfigure(cfg);

            final WorldHistoryService.CoreProtectCompatView compat = history.coreProtectCompat();
            assertTrue(compat.isEnabled());
            assertTrue(compat.testApi());
            assertEquals(GoldLeafCoreProtectApiBridge.API_VERSION, compat.apiVersion());
            assertTrue(compat.logPlacement("Alice", "minecraft:overworld", 12, 64, -7, "0", "42"));

            final List<String[]> rows = compat.blockLookupAsync(
                "minecraft:overworld", 12, 64, -7, 0L, Long.MAX_VALUE
            ).join();
            assertEquals(1, rows.size());
            final String[] row = rows.get(0);
            assertEquals(10, row.length);
            assertEquals("Alice", row[1]);
            assertEquals("12", row[2]);
            assertEquals("64", row[3]);
            assertEquals("-7", row[4]);
            assertEquals(GoldLeafWorldHistoryService.decodeBlockStateSpec(42), row[5]);
            assertEquals("minecraft:air", row[6]);
            assertEquals(Integer.toString(LcauArchiveFormat.ACTION_BLOCK_PLACE), row[7]);
            assertEquals("minecraft:overworld", row[8]);
            assertEquals("0", row[9]);
        } finally {
            WorldHistoryService.register(previousHistory);
            PaperHistorySpi.register(previousSpi);
        }
    }

    @Test
    void losslessUtf8MetadataSaveAlignedCoalescingAtomicRyowAndLiveStateLinkedEpochs(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "hist/snapshots";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = true;
        cfg.history.actions.epochIntervalSeconds = 300;
        cfg.history.actions.sidecarMode = "bloom-full";

        final int[][] chunkV1 = new int[24][4096];
        chunkV1[4][0] = 1; // (0, 0, 0) -> state 1
        final int[][] chunkV2 = new int[24][4096];
        chunkV2[4][0] = 7; // mutated to state 7

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            pitr.setEpochCommitListener(audit::enqueuePitrEpochCommitted);

            // Commit baseline PITR epoch 1
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, chunkV1);
            final var snap1 = pitr.flushStagedEpochNow(1_000L, io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier.HOT);
            assertEquals(1L, snap1.epochId());
            assertEquals(1L, pitr.latestCommittedEpochId());

            final int alice = audit.resolveOrRegisterActor(UUID.randomUUID(), "Alice");
            final byte[] chatBytes = "hello goldleaf audit!".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            final byte[] cmdBytes = "tp Alice 0 64 0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            final byte[] signBytes = "FRONT:Shop\nDiamonds\n10g\nOpen".getBytes(java.nio.charset.StandardCharsets.UTF_8);

            // Record block mutation + lossless UTF-8 chat/command/sign metadata
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 100L, 0, 0, 0, alice, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 1, 7, 0, 0L
            ));
            assertTrue(audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 101L, 0, 0, 0, alice, LcauArchiveFormat.ACTION_CHAT, 0, 0, 0, 0L, chatBytes
            ));
            assertTrue(audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 102L, 0, 0, 0, alice, LcauArchiveFormat.ACTION_COMMAND, 0, 0, 0, 0L, cmdBytes
            ));
            assertTrue(audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 103L, 2, 64, 2, alice, LcauArchiveFormat.ACTION_SIGN_EDIT, 9, 9, 0, 0L, signBytes
            ));

            // Zero-write RYOW query: inspect and lookup return all staged events WITHOUT creating disk segments!
            assertEquals(0, audit.statusSummary().segmentCount());
            final var ramInspect = audit.inspectBlockOffTick("minecraft:overworld", 0, 0, 0, 0L, 200L, false);
            assertEquals(3, ramInspect.events().size());
            assertEquals(0, audit.statusSummary().segmentCount(), "RYOW queries must not fragment disk with tiny segments");
            assertEquals(4, audit.stagedEventCount());
            assertEquals(
                "hello goldleaf audit!",
                new String(ramInspect.events().get(1).metaBytes(), java.nio.charset.StandardCharsets.UTF_8)
            );
            assertEquals(
                "tp Alice 0 64 0",
                new String(ramInspect.events().get(2).metaBytes(), java.nio.charset.StandardCharsets.UTF_8)
            );

            // Coalesced maintenance without save/PITR/high-water trigger keeps events staged in RAM
            assertEquals(0, audit.runCoalescedMaintenanceNow());
            assertEquals(0, audit.statusSummary().segmentCount());
            assertEquals(4, audit.stagedEventCount());

            // Commit PITR epoch 2 -> FIFO handoff flushes staged audit events with real (1L, 2L) StateLinked epochs!
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, chunkV2);
            final var snap2 = pitr.flushStagedEpochNow(2_000L, io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier.HOT);
            assertEquals(2L, snap2.epochId());
            assertEquals(4, audit.runCoalescedMaintenanceNow());
            assertEquals(0, audit.stagedEventCount());
            assertEquals(1, audit.statusSummary().segmentCount());

            // Verify lossless UTF-8 metadata survives disk flush & readback (and zero double-counting)
            final var diskInspect = audit.inspectBlockOffTick("minecraft:overworld", 0, 0, 0, 0L, 200L, false);
            assertEquals(3, diskInspect.events().size());
            assertEquals(
                "hello goldleaf audit!",
                new String(diskInspect.events().get(1).metaBytes(), java.nio.charset.StandardCharsets.UTF_8)
            );
            final var signInspect = audit.inspectBlockOffTick("minecraft:overworld", 2, 64, 2, 0L, 200L, false);
            assertEquals(1, signInspect.events().size());
            assertEquals(
                "FRONT:Shop\nDiamonds\n10g\nOpen",
                new String(signInspect.events().get(0).metaBytes(), java.nio.charset.StandardCharsets.UTF_8)
            );

            // Verify region-save coalescing flushes strictly the saved region (rx=1,rz=0) while keeping (rx=2,rz=0) in RAM
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 110L, 600, 64, 10, alice, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 3, 0, 0L
            ));
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 111L, 1100, 64, 10, alice, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 4, 0, 0L
            ));
            audit.notifyRegionSavedOffTick("minecraft:overworld", 1, 0);
            assertEquals(1, audit.runCoalescedMaintenanceNow());
            assertEquals(2, audit.statusSummary().segmentCount());
            assertEquals(1, audit.stagedEventCount(), "Unsaved region (2,0) should remain staged in RAM");

            // lookupRecent merges both RAM-staged (tick 111) and disk-committed (tick 110..100) newest-first
            final var recent = audit.lookupRecentOffTick(
                "minecraft:overworld", -30_000_000, 30_000_000, -64, 320, -30_000_000, 30_000_000,
                null, 0L, 200L, 3
            );
            assertEquals(3, recent.events().size());
            assertEquals(111L, recent.events().get(0).tick());
            assertEquals(110L, recent.events().get(1).tick());
        }

        // Reopen archive read-only from disk to prove StateLinked ZoneEntry epochs (1L -> 2L) persisted cleanly
        try (var ro = io.github.dailystruggle.anvil.audit.LcauArchiveEngine.openReadOnly(
            tempDir.resolve("hist/actions"),
            GoldLeafAuditService.toAuditConfig(cfg.history.actions, true),
            null
        )) {
            assertTrue(ro.zoneEntries().size() >= 1);
            final var firstZone = ro.zoneEntries().get(0);
            assertEquals(1L, firstZone.pitrStartEpochId());
            assertEquals(2L, firstZone.pitrEndEpochId());
        }
    }

    @Test
    void statusSummaryIsLockFreeAndReflectsOffTickStatsUnderEngineLockContention(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "hist/snapshots";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = true;

        final int[][] chunkV1 = new int[24][4096];
        chunkV1[4][0] = 3;
        final int[][] chunkV2 = new int[24][4096];
        chunkV2[4][0] = 9;
        final int[][] chunkV3 = new int[24][4096];
        chunkV3[4][0] = 14;

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);

            assertEquals(0, pitr.statusSummary().epochCount());
            assertEquals(0, audit.statusSummary().segmentCount());

            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, chunkV1);
            pitr.flushStagedEpochNow(10_000L, io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier.HOT);
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, chunkV2);
            pitr.flushStagedEpochNow(20_000L, io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier.HOT);

            final GoldLeafPitrService.StatusSummary pitrSummary = pitr.statusSummary();
            assertTrue(pitrSummary.enabled());
            assertEquals(2, pitrSummary.epochCount());
            assertEquals(10_000L, pitrSummary.oldestWallTimeMs());
            assertEquals(20_000L, pitrSummary.newestWallTimeMs());
            assertTrue(pitrSummary.bytesUsed() > 0L);

            final int actor = audit.resolveOrRegisterActor(UUID.randomUUID(), "Tester");
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 100L, 1, 64, 1, actor, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 5, 0, 0L
            ));
            assertEquals(1, audit.drainAllRingsNow(0L, 0L));
            final GoldLeafAuditService.StatusSummary auditSummary = audit.statusSummary();
            assertTrue(auditSummary.enabled());
            assertEquals(1, auditSummary.segmentCount());
            assertTrue(auditSummary.bytesUsed() > 0L);

            // Prove GoldLeafPitrService#statusSummary() does NOT acquire engineLock (S-005).
            final java.util.concurrent.CountDownLatch pitrLocked = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch releasePitr = new java.util.concurrent.CountDownLatch(1);
            pitr.setEpochCommitListener((prevEpoch, committedEpoch) -> {
                pitrLocked.countDown();
                try {
                    releasePitr.await(5L, java.util.concurrent.TimeUnit.SECONDS);
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, chunkV3);
            final Thread pitrHolder = new Thread(() -> {
                try {
                    pitr.flushStagedEpochNow(30_000L, io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier.HOT);
                } catch (final Exception ex) {
                    throw new RuntimeException(ex);
                }
            }, "test-pitr-lock-holder");
            pitrHolder.start();
            try {
                assertTrue(pitrLocked.await(5L, java.util.concurrent.TimeUnit.SECONDS));
                final long startNanos = System.nanoTime();
                final GoldLeafPitrService.StatusSummary contendedPitr = pitr.statusSummary();
                final long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - startNanos
                );
                assertTrue(elapsedMs < 500L, "PITR statusSummary blocked under engineLock: " + elapsedMs + " ms");
                assertEquals(3, contendedPitr.epochCount());
                assertEquals(10_000L, contendedPitr.oldestWallTimeMs());
                assertEquals(30_000L, contendedPitr.newestWallTimeMs());
                assertTrue(contendedPitr.bytesUsed() > 0L);
            } finally {
                releasePitr.countDown();
                pitrHolder.join(5_000L);
                pitr.setEpochCommitListener(null);
            }

            // Prove GoldLeafAuditService#statusSummary() does NOT acquire engineLock (S-005).
            final java.util.concurrent.CountDownLatch auditLocked = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch releaseAudit = new java.util.concurrent.CountDownLatch(1);
            final Thread auditHolder = new Thread(() -> {
                synchronized (audit.engineLockForTest()) {
                    auditLocked.countDown();
                    try {
                        releaseAudit.await(5L, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (final InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
            }, "test-audit-lock-holder");
            auditHolder.start();
            try {
                assertTrue(auditLocked.await(5L, java.util.concurrent.TimeUnit.SECONDS));
                final long startNanos = System.nanoTime();
                final GoldLeafAuditService.StatusSummary contendedAudit = audit.statusSummary();
                final long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - startNanos
                );
                assertTrue(elapsedMs < 500L, "Audit statusSummary blocked under engineLock: " + elapsedMs + " ms");
                assertEquals(1, contendedAudit.segmentCount());
                assertTrue(contendedAudit.bytesUsed() > 0L);
            } finally {
                releaseAudit.countDown();
                auditHolder.join(5_000L);
            }

            // Purge updates cached segment count immediately without requiring a tick-thread disk walk.
            assertEquals(1, audit.purgeOlderThanOffTick(Long.MAX_VALUE));
            assertEquals(0, audit.statusSummary().segmentCount());

            pitr.shutdown();
            audit.shutdown();
            assertFalse(pitr.statusSummary().enabled());
            assertEquals(0, pitr.statusSummary().epochCount());
            assertEquals(0L, pitr.statusSummary().bytesUsed());
            assertFalse(audit.statusSummary().enabled());
            assertEquals(0, audit.statusSummary().segmentCount());
            assertEquals(0L, audit.statusSummary().bytesUsed());
        }
    }

    @Test
    void perChunkSaveNotificationsDebounceInsteadOfFlushingEveryTwoSeconds(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = false;
        cfg.history.actions.epochIntervalSeconds = 300;
        cfg.history.actions.flushBatchKb = 1024;

        try (GoldLeafAuditService audit = new GoldLeafAuditService()) {
            audit.configure(cfg, tempDir, null, false);
            final int alice = audit.resolveOrRegisterActor(UUID.randomUUID(), "Alice");

            // Record a small burst of events and signal stray individual chunk saves.
            for (int i = 0; i < 12; i++) {
                assertTrue(audit.recordActionOnRegionThread(
                    "minecraft:overworld", 100L + i, i, 64, 0, alice,
                    LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 1, 1, 0L
                ));
            }
            final long t0 = System.nanoTime();
            audit.notifyChunkSavedOffTickAtNanos("minecraft:overworld", 0, 0, t0);
            audit.notifyChunkSavedOffTickAtNanos("minecraft:overworld", 0, 0, t0 + 2_000_000_000L);

            // At t0 + 2 s and t0 + 5 s (below 10 s quiet window and 30 s age floor), events stay buffered in RAM.
            assertEquals(0, audit.runCoalescedMaintenanceAtNanos(t0 + 2_000_000_000L));
            assertEquals(12, audit.stagedEventCount());
            assertEquals(0, audit.statusSummary().segmentCount());
            assertEquals(0, audit.runCoalescedMaintenanceAtNanos(t0 + 5_000_000_000L));
            assertEquals(12, audit.stagedEventCount());

            // Once the chunk save wave settles (>= 10 s quiet) AND age floor (>= 30 s) passes, region flushes once.
            final int flushed = audit.runCoalescedMaintenanceAtNanos(t0 + 35_000_000_000L);
            assertEquals(12, flushed);
            assertEquals(0, audit.stagedEventCount());
            assertEquals(1, audit.statusSummary().segmentCount());

            // A real 32-chunk save wave with >= 256 staged events flushes immediately without waiting 30 s.
            for (int i = 0; i < 260; i++) {
                assertTrue(audit.recordActionOnRegionThread(
                    "minecraft:overworld", 500L + i, i & 15, 64, i >> 4, alice,
                    LcauArchiveFormat.ACTION_BLOCK_BREAK, 1, 0, 1, 0L
                ));
            }
            final long tWave = t0 + 40_000_000_000L;
            for (int c = 0; c < 32; c++) {
                audit.notifyChunkSavedOffTickAtNanos("minecraft:overworld", 0, 0, tWave);
            }
            assertEquals(260, audit.runCoalescedMaintenanceAtNanos(tWave + 1_000_000_000L));
            assertEquals(0, audit.stagedEventCount());
            assertEquals(2, audit.statusSummary().segmentCount());
        }
    }

    @Test
    void globalStagedRamCapFlushesLargestRegionFirstWhileKeepingSmallRegionsBuffered(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = false;
        cfg.history.actions.epochIntervalSeconds = 300;
        cfg.history.actions.flushBatchKb = 1024;

        try (GoldLeafAuditService audit = new GoldLeafAuditService()) {
            audit.configure(cfg, tempDir, null, false);
            final int alice = audit.resolveOrRegisterActor(UUID.randomUUID(), "Alice");

            // Spread events across 4 regions: r(0,0)=60, r(1,0)=150, r(2,0)=300, r(3,0)=80 (total=590).
            final int[] counts = {60, 150, 300, 80};
            for (int r = 0; r < counts.length; r++) {
                final int baseX = r * 512;
                for (int i = 0; i < counts[r]; i++) {
                    assertTrue(audit.recordActionOnRegionThread(
                        "minecraft:overworld", 1000L + r * 1000L + i, baseX + (i & 15), 64, i >> 4, alice,
                        LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 1, 1, 0L
                    ));
                }
            }

            // Cap at 500 events (75% target = 375): must flush ONLY the largest region r(2,0)=300,
            // leaving 290 events buffered in RAM across the 3 smaller regions (290 <= 375).
            final long t0 = System.nanoTime();
            final int flushed = audit.runCoalescedMaintenanceAtNanos(t0 + 1_000_000_000L, 500);
            assertEquals(300, flushed, "Global cap should evict largest staged region first");
            assertEquals(290, audit.stagedEventCount(), "Smaller regions should stay buffered in RAM");
            assertEquals(1, audit.statusSummary().segmentCount());

            // Verify r(2,0) is now queryable from disk while smaller regions remain RAM-buffered.
            final var diskCheck = audit.inspectBlockOffTick("minecraft:overworld", 2 * 512, 64, 0, 0L, 10_000L, false);
            assertFalse(diskCheck.events().isEmpty());
        }
    }

    @Test
    void selectiveContainerReplayEnforcesQuarantineOverrideClaimsAndUndoRoundtrip(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = false;

        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> CompletableFuture.completedFuture(
                new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 1)
            )
        );

        final java.util.Map<String, Integer> simulatedChests = new java.util.concurrent.ConcurrentHashMap<>();
        simulatedChests.put("2,64,2:777", 0);
        simulatedChests.put("3,64,2:777", 0);

        try (GoldLeafAuditService audit = new GoldLeafAuditService()) {
            audit.configure(cfg, tempDir, null, false);
            final int griefer = audit.resolveOrRegisterActor(UUID.randomUUID(), "Griefer");
            // Griefer steals 12 diamonds from chest (2,64,2) and 8 diamonds from claimed chest (3,64,2)
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 100L, 2, 64, 2, griefer,
                LcauArchiveFormat.ACTION_CONTAINER_REMOVE, 777, 0, 12, 0L
            ));
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 101L, 3, 64, 2, griefer,
                LcauArchiveFormat.ACTION_CONTAINER_REMOVE, 777, 0, 8, 0L
            ));
            assertEquals(2, audit.drainAllRingsNow(0L, 0L));

            final GoldLeafAuditRollbackCoordinator coord = new GoldLeafAuditRollbackCoordinator(
                audit, bulkSvc, id -> "state:" + id
            );
            coord.setLiveContainerDeltaApplier((worldId, actorUuid, deltas, claimVerifier) -> {
                int applied = 0;
                int denied = 0;
                final java.util.List<io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedContainerDelta> inv =
                    new java.util.ArrayList<>();
                for (final var d : deltas) {
                    if (!claimVerifier.canModifyBlock(actorUuid, worldId, d.x(), d.y(), d.z())) {
                        denied++;
                        continue;
                    }
                    final String key = d.x() + "," + d.y() + "," + d.z() + ":" + d.itemStateId();
                    simulatedChests.merge(key, d.signedDelta(), Integer::sum);
                    applied++;
                    inv.add(new io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedContainerDelta(
                        d.x(), d.y(), d.z(), d.itemStateId(), -d.signedDelta()
                    ));
                }
                return java.util.concurrent.CompletableFuture.completedFuture(
                    new GoldLeafAuditRollbackCoordinator.ContainerApplyResult(applied, denied, 0, List.copyOf(inv))
                );
            });

            final io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier claims =
                (actor, world, x, y, z) -> x != 3;

            // 1. Default QUARANTINE_DIFF never touches chests; reports quarantinedContainers=2
            final var quarantinePlan = coord.planPlayerRollback(
                "minecraft:overworld", griefer, 0, 60, 0, 10, 70, 10, 0L, 500L,
                ConflictPolicy.PRESERVE_NEWER, ContainerPolicy.QUARANTINE_DIFF, 100
            );
            assertEquals(2, quarantinePlan.containerDeltas().size());
            final var qRep = coord.executeRollback(quarantinePlan, UUID.randomUUID(), "Admin", claims, "reject", true).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, qRep.statusCode());
            assertEquals(0, qRep.appliedContainerDeltas());
            assertEquals(2, qRep.quarantinedContainers());
            assertEquals(0, simulatedChests.get("2,64,2:777"));

            // 2. FORCE_WITH_AUDIT without override fails closed (STATUS_POLICY_DISABLED)
            final var forcePlan = coord.planPlayerRollback(
                "minecraft:overworld", griefer, 0, 60, 0, 10, 70, 10, 0L, 500L,
                ConflictPolicy.PRESERVE_NEWER, ContainerPolicy.FORCE_WITH_AUDIT, 100
            );
            final var deniedRep = coord.executeRollback(forcePlan, UUID.randomUUID(), "Mod", claims, "reject", false).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_POLICY_DISABLED, deniedRep.statusCode());
            assertEquals(0, simulatedChests.get("2,64,2:777"));

            // 3. FORCE_WITH_AUDIT with override applies (2,64,2) (+12), denies claimed (3,64,2), and undo reverses it
            final var okRep = coord.executeRollback(forcePlan, UUID.randomUUID(), "Admin", claims, "reject", true).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, okRep.statusCode());
            assertEquals(1, okRep.appliedContainerDeltas());
            assertEquals(1, okRep.skippedClaimBlocks());
            assertEquals(12, simulatedChests.get("2,64,2:777"));
            assertEquals(0, simulatedChests.get("3,64,2:777"));

            final var undoRep = coord.executeUndo(okRep.undoId(), UUID.randomUUID(), "Admin", claims).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, undoRep.statusCode());
            assertEquals(1, undoRep.appliedContainerDeltas());
            assertEquals(0, simulatedChests.get("2,64,2:777"));
        }
    }

    @Test
    void urgentHighWaterMarkDrainPreventsRingDropsUnderBurstLoad(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = false;
        cfg.history.actions.regionRingSlots = 1024;

        try (GoldLeafAuditService audit = new GoldLeafAuditService()) {
            audit.configure(cfg, tempDir, null, false);
            final int actor = audit.resolveOrRegisterActor(UUID.randomUUID(), "BurstBot");
            final int totalEvents = 5_000;
            for (int i = 0; i < totalEvents; i++) {
                assertTrue(audit.recordActionOnRegionThread(
                    "minecraft:overworld", 10L + i, i & 15, 64, (i >> 4) & 15, actor,
                    LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 1, 1, 0L
                ));
                if ((i & 255) == 255) {
                    Thread.sleep(2L);
                }
            }
            audit.drainAllRingsNow(0L, 0L);
            assertEquals(0L, audit.statusSummary().ringDropsTotal(), "Urgent watermark drain must prevent drops");
        }
    }

    @Test
    void adaptiveBurstCoalescingAndPressureTriggeredLodPruneDefeatStorageFlooding(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = false;
        cfg.history.actions.compaction.enabled = true;
        cfg.history.actions.compaction.adaptiveBurstCoalesce = true;
        cfg.history.actions.compaction.burstActorChunkThreshold = 64;
        cfg.history.actions.compaction.prunePressureRatio = 0.80D;

        try (GoldLeafAuditService audit = new GoldLeafAuditService()) {
            audit.configure(cfg, tempDir, null, false);
            final int flooder = audit.resolveOrRegisterActor(UUID.randomUUID(), "MacroFlooder");
            final int innocent = audit.resolveOrRegisterActor(UUID.randomUUID(), "InnocentBuilder");

            // 1. Hot anti-flood test: flooder spams 200 place/break cycles on (1,64,1) while innocent builds 1 block at (2,64,2)
            for (int i = 0; i < 100; i++) {
                final long t = 100L + i * 2L;
                assertTrue(audit.recordActionOnRegionThread(
                    "minecraft:overworld", t, 1, 64, 1, flooder, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 4, 0, 0L
                ));
                assertTrue(audit.recordActionOnRegionThread(
                    "minecraft:overworld", t + 1, 1, 64, 1, flooder, LcauArchiveFormat.ACTION_BLOCK_BREAK, 4, 0, 0, 0L
                ));
            }
            assertTrue(audit.recordActionOnRegionThread(
                "minecraft:overworld", 150L, 2, 64, 2, innocent, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 57, 0, 0L
            ));
            audit.drainAllRingsNow(0L, 0L);

            assertEquals(200L, audit.statusSummary().burstFoldedEventsTotal());
            assertTrue(audit.inspectBlockOffTick("minecraft:overworld", 1, 64, 1, 0L, 1_000L, false).events().isEmpty());
            assertEquals(1, audit.inspectBlockOffTick("minecraft:overworld", 2, 64, 2, 0L, 1_000L, false).events().size());

            // 2. Pressure-triggered LOD compaction + hard cap pruning prevents storage ballooning
            final long hour = io.github.dailystruggle.anvil.audit.LcauLodCompactor.TICKS_PER_HOUR;
            final long now = 10L * hour;
            // Write two 2h-old segments (still inside 24h Hot window, eligible under aggressive pressure mode)
            audit.appendEventsOffTick(
                "minecraft:overworld", 0, 0,
                List.of(
                    new AuditEvent(now - 2L * hour, "minecraft:overworld", 5, 64, 5, innocent, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 4, 0, null, 0L),
                    new AuditEvent(now - 2L * hour + 1L, "minecraft:overworld", 5, 64, 5, innocent, LcauArchiveFormat.ACTION_BLOCK_BREAK, 4, 0, 0, null, 0L)
                ),
                0L, 0L
            );
            audit.appendEventsOffTick(
                "minecraft:overworld", 0, 0,
                List.of(
                    new AuditEvent(now, "minecraft:overworld", 6, 64, 6, innocent, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 1, 0, null, 0L)
                ),
                0L, 0L
            );
            assertTrue(audit.statusSummary().segmentCount() >= 3);

            // Force tight byte cap so archive is > 80% pressure AND > 100% hard cap -> compacts + prunes down to 1 segment
            assertTrue(audit.enforceCapForTest(128L));
            assertTrue(audit.statusSummary().lodCompactedSegmentsTotal() >= 1L);
            assertEquals(1, audit.statusSummary().segmentCount());
        }
    }
}
