package dev.leafcraft.goldleaf.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.diagnostics.GoldLeafHistoryCommand;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrService;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperHistorySpi;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 tests for {@link GoldLeafWorldHistoryService}, {@link WorldHistoryService},
 * {@link PaperHistorySpi}, atomic actor persistence across restarts, real {@code undo} execution,
 * {@code checkpoint}/{@code verify} commands, Layer 3 playerdata PITR staging, and
 * {@code config/goldleaf-history.yml} split ({@code goldleaf-ADR-054}, {@code goldleaf-ADR-055},
 * {@code REQ-GL-STOR-010}, {@code REQ-GL-STOR-011}, {@code S-002..S-005}).
 */
public class GoldLeafWorldHistoryServiceTest {

    @AfterEach
    void resetStaticSpis() {
        PaperHistorySpi.resetDefault();
        WorldHistoryService.register(null);
    }

    @Test
    void worldHistoryServiceCoreProtectCompatRollbackAndRealUndo(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "hist/snapshots";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";
        cfg.history.actions.linkSnapshots = true;
        cfg.history.actions.coreProtectApiCompat = true;

        final Map<String, String> worldBlocks = new LinkedHashMap<>();
        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> {
                for (final BlockEditOp op : ops) {
                    worldBlocks.put(op.x() + "," + op.y() + "," + op.z(), op.blockStateSpec());
                }
                return CompletableFuture.completedFuture(
                    new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 1)
                );
            }
        );

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, null, null, System::currentTimeMillis
            );
            try (GoldLeafWorldHistoryService historySvc = new GoldLeafWorldHistoryService(pitr, audit, bulkSvc, cmd)) {
                pitr.configure(cfg, tempDir, false);
                audit.configure(cfg, tempDir, pitr, false);
                historySvc.reconfigure(cfg);

                // Verify global plugin discovery and Layer 1 volatile fast-path flags
                assertEquals(historySvc, WorldHistoryService.get());
                assertTrue(PaperHistorySpi.isActionsActive());
                assertTrue(PaperHistorySpi.isSnapshotsActive());
                assertTrue(historySvc.isActionsEnabled());
                assertTrue(historySvc.isSnapshotsEnabled());
                assertTrue(historySvc.isCoreProtectCompatEnabled());

                final long causeId = historySvc.allocateRootCauseId();
                final UUID aliceId = UUID.randomUUID();
                assertTrue(historySvc.recordBlockPlace("world", aliceId, "Alice", 10, 64, 10, "0", "4", causeId));
                assertTrue(historySvc.recordContainerTransaction("world", null, "#hopper", 10, 65, 10, "264", -8, 0L));

                // CoreProtectAPI compat view logging + async lookup with world name normalization
                final WorldHistoryService.CoreProtectCompatView cp = historySvc.coreProtectCompat();
                assertEquals(10, cp.apiVersion());
                assertTrue(cp.testApi());
                assertTrue(cp.logPlacement("Bob", "world", 12, 64, 12, "0", "98"));
                assertTrue(cp.hasPlacedAsync("Bob", "minecraft:overworld", 12, 64, 12, Long.MIN_VALUE, Long.MAX_VALUE).join());
                assertEquals(1, cp.blockLookupAsync("world", 12, 64, 12, Long.MIN_VALUE, Long.MAX_VALUE).join().size());
                assertTrue(cp.performLookupAsync("world", 11, 64, 11, 4, "Alice", Long.MIN_VALUE, Long.MAX_VALUE).join().size() >= 1);

                // Native typed async queries
                final List<WorldHistoryService.ActionRecord> blockHistory =
                    historySvc.inspectBlockAsync("world", 10, 64, 10, Long.MIN_VALUE, Long.MAX_VALUE).join();
                assertEquals(1, blockHistory.size());
                assertEquals("Alice", blockHistory.get(0).actorName());
                assertEquals(WorldHistoryService.ActionType.BLOCK_PLACE, blockHistory.get(0).actionType());
                assertEquals(causeId, blockHistory.get(0).rootCauseId());

                // Causal rollback reverts Alice's placed block to old state (0 -> minecraft:air)
                final WorldHistoryService.RestoreOutcome rb = historySvc.rollbackCauseAsync(
                    "world", causeId, "preserve-newer", "quarantine-diff", UUID.randomUUID(), "Admin"
                ).join();
                assertTrue(rb.isSuccess());
                assertNotNull(rb.undoId());
                assertEquals(1, rb.appliedBlocks());
                assertEquals("minecraft:air", worldBlocks.get("10,64,10"));

                // Real undo restores Alice's pre-rollback state (id 4)
                final WorldHistoryService.RestoreOutcome undone = historySvc.undoAsync(
                    rb.undoId(), UUID.randomUUID(), "Admin"
                ).join();
                assertTrue(undone.isSuccess());
                assertEquals(1, undone.appliedBlocks());
                assertEquals(GoldLeafWorldHistoryService.decodeBlockStateSpec(4), worldBlocks.get("10,64,10"));

                // Live /goldleaf history command verbs: checkpoint, verify, rollback, and undo
                final int[][] chunkSections = new int[24][4096];
                chunkSections[4][0] = 4;
                assertTrue(pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, chunkSections));

                // Layer 3 playerdata PITR staging via PaperHistorySpi
                final UUID playerId = UUID.randomUUID();
                PaperHistorySpi.onPlayerDataSaved(playerId, new byte[]{1, 2, 3, 4});
                // Flush via command checkpoint verb
                final List<String> messages = new ArrayList<>();
                final CommandSender opSender = createOpSender("Console", messages);
                // Drain all off-tick workers before checkpoint so async playerdata staging is committed
                drainExecutor(historySvc.offTickExecutor());
                cmd.execute(opSender, new String[]{"checkpoint"});
                assertTrue(messages.stream().anyMatch(m -> m.contains("Committed snapshot#")));

                // Verify Layer 3 playerdata made it into the committed snapshot
                final var snaps = historySvc.listSnapshotsAsync().join();
                assertFalse(snaps.isEmpty());
                final int hash = playerId.hashCode();
                final Map<String, byte[]> checkedOutPlayer = pitr.checkoutLayerNbt(
                    LcpArchiveFormat.LAYER_PLAYERDATA,
                    "global",
                    (hash >>> 10) & 255,
                    (hash >>> 18) & 255,
                    hash & 1023,
                    snaps.get(snaps.size() - 1).epochId()
                );
                assertNotNull(checkedOutPlayer);
                assertEquals(4, checkedOutPlayer.get(playerId + ".dat").length);

                messages.clear();
                cmd.execute(opSender, new String[]{"verify"});
                assertTrue(messages.stream().anyMatch(m -> m.contains("Snapshots verify: ok=true")));
                assertTrue(messages.stream().anyMatch(m -> m.contains("Actions verify: ok=true")));

                // Command-driven rollback + real undo execution
                worldBlocks.clear();
                messages.clear();
                cmd.execute(opSender, new String[]{"rollback", "u:Bob", "box:10,60,10,15,70,15", "w:world"});
                final String rbLine = messages.stream().filter(m -> m.contains("undoId=")).findFirst().orElseThrow();
                assertEquals("minecraft:air", worldBlocks.get("12,64,12"));
                final String undoToken = rbLine.substring(rbLine.indexOf("undoId=") + 7).split("\\s+")[0];
                messages.clear();
                cmd.execute(opSender, new String[]{"undo", undoToken});
                assertTrue(messages.stream().anyMatch(m -> m.contains("Undo status=0x0")));
                assertEquals(GoldLeafWorldHistoryService.decodeBlockStateSpec(98), worldBlocks.get("12,64,12"));
            }
        }
    }

    @Test
    void persistsActorTableAtomicallyAcrossRestarts(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist/actions";

        final UUID aliceUuid = UUID.randomUUID();
        final int aliceId;
        final int hopperId;
        try (GoldLeafAuditService firstBoot = new GoldLeafAuditService()) {
            firstBoot.configure(cfg, tempDir, null, false);
            aliceId = firstBoot.resolveOrRegisterActor(aliceUuid, "Alice");
            hopperId = firstBoot.resolveOrRegisterActor(null, "#hopper");
            assertTrue(firstBoot.recordActionOnRegionThread(
                "minecraft:overworld", 50L, 1, 64, 1, aliceId, 1, 0, 4, 0, 0L
            ));
            assertEquals(1, firstBoot.drainAllRingsNow(0L, 0L));
        }

        assertTrue(Files.isRegularFile(tempDir.resolve("hist/actions/actors.tsv")));

        try (GoldLeafAuditService secondBoot = new GoldLeafAuditService()) {
            secondBoot.configure(cfg, tempDir, null, false);
            assertEquals(aliceId, secondBoot.findActorIdByName("Alice"));
            assertEquals(hopperId, secondBoot.findActorIdByName("#hopper"));
            assertEquals("Alice", secondBoot.resolveActorName(aliceId));
            assertEquals(aliceId, secondBoot.resolveOrRegisterActor(aliceUuid, "Alice"));
            assertEquals(1, secondBoot.lookupActorOffTick(aliceId, Long.MIN_VALUE, Long.MAX_VALUE).events().size());
        }
    }

    @Test
    void splitsHistoryConfigIntoSiblingFileWhenEnabledAndFailsClosedOnInvalidValues(@TempDir final Path tempDir)
        throws Exception {
        final Path configDir = tempDir.resolve("cfg");
        final Path configFile = configDir.resolve(GoldLeafConfig.FILE_NAME);
        final Path historyFile = configDir.resolve(GoldLeafConfig.HISTORY_FILE_NAME);

        // 1. Legacy history.snapshots.enabled=false is ignored (4D snapshots are always-on); actions can still be disabled
        Files.createDirectories(configDir);
        Files.writeString(
            configFile,
            """
                history:
                  snapshots:
                    enabled: false
                  actions:
                    enabled: false
                """,
            StandardCharsets.UTF_8
        );
        final GoldLeafConfig disabledActions = GoldLeafConfig.load(configFile);
        assertTrue(disabledActions.history.snapshots.enabled);
        assertFalse(disabledActions.history.actions.enabled);
        assertTrue(Files.isRegularFile(historyFile));

        // 2. Default first boot keeps snapshots always active, enables actions, and generates sibling goldleaf-history.yml
        final Path defaultDir = tempDir.resolve("cfg-defaults");
        final Path defaultConfigFile = defaultDir.resolve(GoldLeafConfig.FILE_NAME);
        final Path defaultHistoryFile = defaultDir.resolve(GoldLeafConfig.HISTORY_FILE_NAME);
        final GoldLeafConfig defaults = GoldLeafConfig.load(defaultConfigFile);
        assertTrue(defaults.history.snapshots.enabled);
        assertTrue(defaults.history.actions.enabled);
        assertTrue(defaults.history.snapshots.copyOnFirstEdit);
        assertTrue(defaults.history.snapshots.hotElisionWithStrictAudit);
        assertEquals(8, defaults.history.snapshots.maxArchiveGb);
        assertEquals(4, defaults.history.actions.maxArchiveGb);
        assertTrue(Files.isRegularFile(defaultHistoryFile));
        final String defaultYaml = Files.readString(defaultConfigFile, StandardCharsets.UTF_8);
        assertFalse(defaultYaml.contains("snapshots:"));
        assertTrue(defaultYaml.contains("actions:"));

        // 3. Re-enabling actions in goldleaf.yml preserves always-on snapshots and updates goldleaf-history.yml
        Files.writeString(
            configFile,
            """
                history:
                  snapshots:
                    enabled: false
                  actions:
                    enabled: true
                """,
            StandardCharsets.UTF_8
        );
        final GoldLeafConfig enabled = GoldLeafConfig.load(configFile);
        assertTrue(enabled.history.snapshots.enabled);
        assertTrue(enabled.history.actions.enabled);
        assertTrue(Files.isRegularFile(historyFile));
        final String generatedHistoryYaml = Files.readString(historyFile, StandardCharsets.UTF_8);
        assertTrue(generatedHistoryYaml.contains("coreprotect-api-compat:"));
        assertTrue(generatedHistoryYaml.contains("sidecar-mode:"));

        // 3. Editing goldleaf-history.yml persists and is respected even after toggling enabled
        Files.writeString(
            historyFile,
            """
                commands:
                  aliases:
                    - glh
                  require-preview-above-blocks: 2048
                actions:
                  retention-days: 14
                  coreprotect-api-compat: true
                """,
            StandardCharsets.UTF_8
        );
        final GoldLeafConfig customized = GoldLeafConfig.load(configFile);
        assertTrue(customized.history.actions.enabled);
        assertTrue(customized.history.actions.coreProtectApiCompat);
        assertEquals(14, customized.history.actions.retentionDays);
        assertEquals(2048, customized.history.commands.requirePreviewAboveBlocks);
        assertEquals(List.of("glh"), customized.history.commands.aliases);

        // 4. Fails closed on invalid goldleaf-history.yml bounds (S-004)
        Files.writeString(historyFile, "actions:\n  retention-days: 9999\n", StandardCharsets.UTF_8);
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(configFile));
    }

    @Test
    void purgeUsesGameTicksFiltersWorkClaimsAreEnforcedAndUndoSurvivesRestart(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "hist2/snapshots";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist2/actions";
        cfg.history.actions.coreProtectApiCompat = true;

        final Map<String, String> worldBlocks = new ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicBoolean sawSuppressTrue = new java.util.concurrent.atomic.AtomicBoolean();
        final GoldLeafBulkBlockEditService bulk = new GoldLeafBulkBlockEditService(4, (regionKey, ops, relight, notify) -> {
            if (Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get())) {
                sawSuppressTrue.set(true);
            }
            for (final var op : ops) {
                worldBlocks.put(op.x() + "," + op.y() + "," + op.z(), op.blockStateSpec());
            }
            return CompletableFuture.completedFuture(
                new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 0)
            );
        });

        final UUID undoId;
        final UUID playerId = UUID.randomUUID();
        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);

            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, null, null, () -> 1_700_000_000_000L
            );
            try (GoldLeafWorldHistoryService service = new GoldLeafWorldHistoryService(pitr, audit, bulk, cmd)) {
                service.reconfigure(cfg, null);

                // 1. Inspect wand disconnect cleanup (S-002)
                final List<String> wandMsgs = new ArrayList<>();
                final Player mockPlayer = createOpPlayer("Inspector", playerId, wandMsgs);
                cmd.execute(mockPlayer, new String[]{"inspect"});
                assertTrue(cmd.isInspectWandEnabled(playerId));
                assertTrue(cmd.hasAnyInspectWandEnabled());
                service.onPlayerDisconnect(playerId);
                assertFalse(cmd.isInspectWandEnabled(playerId));
                assertFalse(cmd.hasAnyInspectWandEnabled());

                // 2. Record old event (tick 100) in region (0,0) and recent event (tick 10_000) in region (1,0)
                final int grieferId = audit.resolveOrRegisterActor(UUID.randomUUID(), "Griefer");
                audit.appendEventsOffTick(
                    "minecraft:overworld", 0, 0,
                    List.of(new io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent(
                        100L, "minecraft:overworld", 10, 64, 10, grieferId, 1, 0, 7, 0, new byte[0], 0L
                    )),
                    0L, 0L
                );
                audit.appendEventsOffTick(
                    "minecraft:overworld", 1, 0,
                    List.of(new io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent(
                        10_000L, "minecraft:overworld", 520, 64, 10, grieferId, 0, 9, 0, 0, new byte[0], 0L
                    )),
                    0L, 0L
                );

                // 3. Lookup filters (a:, b:, w:, t:) + human-readable formatting
                final List<String> msgs = new ArrayList<>();
                final CommandSender op = createOpSender("Console", msgs);
                cmd.execute(op, new String[]{"lookup", "u:Griefer", "a:block_break", "w:world", "t:5m"});
                assertTrue(msgs.stream().anyMatch(m -> m.contains("act=block_break") && m.contains("520,64,10")), msgs.toString());
                assertFalse(msgs.stream().anyMatch(m -> m.contains("10,64,10")), msgs.toString());

                // 4. Tick-based purge (5m = 6000 ticks -> cutoffTick=4000) purges tick 100 segment, keeps tick 10_000
                msgs.clear();
                cmd.execute(op, new String[]{"purge", "5m"});
                final String preview = msgs.stream().filter(m -> m.contains("cutoffTick=4000")).findFirst().orElseThrow();
                final String confirmTok = preview.substring(preview.lastIndexOf(' ') + 1).trim();
                msgs.clear();
                cmd.execute(op, new String[]{"confirm", confirmTok});
                assertTrue(msgs.stream().anyMatch(m -> m.contains("actionSegmentsPurged=1")), msgs.toString());
                assertEquals(1, audit.lookupActorOffTick(grieferId, Long.MIN_VALUE, Long.MAX_VALUE).events().size());

                // 5. ClaimHook (S-003) denies protected coordinate (520,64,10) on plugin rollback
                service.registerClaimHook("test-claim", (actor, w, x, y, z) -> !(x == 520 && y == 64 && z == 10));
                final WorldHistoryService.RestoreOutcome deniedOutcome = service.rollbackPlayerAsync(
                    "world", "Griefer", 500, 60, 0, 540, 70, 20,
                    0L, Long.MAX_VALUE, "preserve-newer", "quarantine-diff", UUID.randomUUID(), "Admin"
                ).join();
                assertEquals(1, deniedOutcome.skippedClaimBlocks());
                assertEquals(0, deniedOutcome.appliedBlocks());
                assertFalse(worldBlocks.containsKey("520,64,10"));

                // 6. Unregister ClaimHook -> rollback applies cleanly, sets SUPPRESS_AUDIT_FOR_RESTORE, persists undo batch
                service.unregisterClaimHook("test-claim");
                final WorldHistoryService.RestoreOutcome okOutcome = service.rollbackPlayerAsync(
                    "world", "Griefer", 500, 60, 0, 540, 70, 20,
                    0L, Long.MAX_VALUE, "preserve-newer", "quarantine-diff", UUID.randomUUID(), "Admin"
                ).join();
                assertTrue(okOutcome.isSuccess());
                assertEquals(1, okOutcome.appliedBlocks());
                assertTrue(sawSuppressTrue.get());
                assertFalse(Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get()));
                undoId = okOutcome.undoId();
                assertNotNull(undoId);
            }
        }

        // 7. Restart persistence: fresh coordinator loads undo-batches.tsv from disk
        assertTrue(Files.isRegularFile(tempDir.resolve("hist2/actions/undo-batches.tsv")));
        try (GoldLeafAuditService rebootAudit = new GoldLeafAuditService()) {
            rebootAudit.configure(cfg, tempDir, null, false);
            final GoldLeafAuditRollbackCoordinator rebootCoord = new GoldLeafAuditRollbackCoordinator(
                rebootAudit, bulk, GoldLeafWorldHistoryService::decodeBlockStateSpec
            );
            assertTrue(rebootCoord.hasUndoBatch(undoId));
        }

        // 8. Layer 1 block-entity extraction from uncompressed Mojang chunk NBT
        final net.minecraft.nbt.CompoundTag root = new net.minecraft.nbt.CompoundTag();
        final net.minecraft.nbt.ListTag bes = new net.minecraft.nbt.ListTag();
        final net.minecraft.nbt.CompoundTag chest = new net.minecraft.nbt.CompoundTag();
        chest.putString("id", "minecraft:chest");
        chest.putInt("x", 4);
        chest.putInt("y", 64);
        chest.putInt("z", 8);
        bes.add(chest);
        root.put("block_entities", bes);
        final java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream dos = new java.io.DataOutputStream(baos)) {
            net.minecraft.nbt.NbtIo.write(root, dos);
        }
        final Map<String, byte[]> extracted = dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider
            .extractBlockEntitiesForPitr(baos.toByteArray());
        assertEquals(1, extracted.size());
        assertTrue(extracted.containsKey("4,64,8"));
    }

    @Test
    void playerDataStagingDrainIsDeterministicAcrossMultiWorkerExecutor(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "hist3/snapshots";
        cfg.history.actions.enabled = false;

        final GoldLeafBulkBlockEditService bulk = new GoldLeafBulkBlockEditService(
            2,
            (regionKey, ops, relight, notify) -> CompletableFuture.completedFuture(
                new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 0)
            )
        );

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, null, null, System::currentTimeMillis
            );
            try (GoldLeafWorldHistoryService historySvc = new GoldLeafWorldHistoryService(pitr, audit, bulk, cmd)) {
                pitr.configure(cfg, tempDir, false);
                audit.configure(cfg, tempDir, pitr, false);
                historySvc.reconfigure(cfg);

                // Warm up both off-tick workers just like earlier async queries in the full test.
                final var warmup = historySvc.listSnapshotsAsync();
                warmup.join();

                for (int i = 0; i < 50; i++) {
                    final int[][] chunkSections = new int[24][4096];
                    chunkSections[4][0] = i + 1;
                    assertTrue(pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, chunkSections));

                    final UUID playerId = UUID.randomUUID();
                    final byte[] payload = new byte[]{(byte) i, 2, 3, 4};
                    PaperHistorySpi.onPlayerDataSaved(playerId, payload);
                    drainExecutor(historySvc.offTickExecutor());

                    final var committed = pitr.flushStagedEpochNow(
                        1_700_000_000_000L + i,
                        LcpArchiveFormat.EpochTier.HOT
                    );
                    assertNotNull(committed, "Expected committed snapshot at iteration " + i);

                    final int hash = playerId.hashCode();
                    final Map<String, byte[]> checkedOut = pitr.checkoutLayerNbt(
                        LcpArchiveFormat.LAYER_PLAYERDATA,
                        "global",
                        (hash >>> 10) & 255,
                        (hash >>> 18) & 255,
                        hash & 1023,
                        committed.epochId()
                    );
                    assertNotNull(checkedOut, "Layer 3 playerdata missing from snapshot at iteration " + i);
                    assertEquals(4, checkedOut.get(playerId + ".dat").length);
                }
            }
        }
    }

    @Test
    void zeroWriteRyowReadsMetadataLookupRecentRedactionEntityHooksAndTickGuard(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = false;
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "hist-polish/actions";
        cfg.history.actions.coreProtectApiCompat = true;

        final GoldLeafBulkBlockEditService bulk = new GoldLeafBulkBlockEditService(
            2,
            (regionKey, ops, relight, notify) -> CompletableFuture.completedFuture(
                new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 0)
            )
        );

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, null, null, System::currentTimeMillis
            );
            try (GoldLeafWorldHistoryService historySvc = new GoldLeafWorldHistoryService(pitr, audit, bulk, cmd)) {
                pitr.configure(cfg, tempDir, false);
                audit.configure(cfg, tempDir, pitr, false);
                historySvc.reconfigure(cfg);

                final UUID aliceId = UUID.randomUUID();
                assertTrue(historySvc.recordBlockPlace("world", aliceId, "Alice", 5, 64, 5, "0", "1", 0L));
                assertTrue(historySvc.recordSignEdit("world", aliceId, "Alice", 6, 64, 6, "42", "FRONT:Hello\nSign", 0L));
                assertTrue(historySvc.recordChat("world", aliceId, "Alice", 7, 64, 7, "hello world"));
                assertTrue(historySvc.recordCommand("world", aliceId, "Alice", 8, 64, 8, "/login supersecret123"));
                assertTrue(historySvc.recordCommand("world", aliceId, "Alice", 8, 64, 8, "register pass1 pass1"));
                assertTrue(historySvc.recordCommand("world", aliceId, "Alice", 8, 64, 8, "/l mypass"));
                assertTrue(historySvc.recordCommand("world", aliceId, "Alice", 8, 64, 8, "/list"));
                assertTrue(historySvc.recordCommand("world", aliceId, "Alice", 8, 64, 8, "/l2 safe-arg"));
                assertTrue(historySvc.recordEntityKill("world", aliceId, "Alice", 9, 64, 9, "minecraft:villager", 0L));
                assertTrue(historySvc.recordHangingPlace("world", aliceId, "Alice", 10, 64, 10, "minecraft:item_frame", 0L));
                assertTrue(historySvc.recordHangingBreak("world", aliceId, "Alice", 11, 64, 11, "minecraft:painting", 0L));

                // All read queries must serve atomic Disk U RAM without forcing tiny disk segments!
                final List<WorldHistoryService.ActionRecord> signRecs =
                    historySvc.inspectBlockAsync("world", 6, 64, 6, Long.MIN_VALUE, Long.MAX_VALUE).join();
                assertEquals(1, signRecs.size());
                assertEquals(WorldHistoryService.ActionType.SIGN_EDIT, signRecs.get(0).actionType());
                assertEquals("FRONT:Hello\nSign", signRecs.get(0).metadata());

                final List<WorldHistoryService.ActionRecord> chatRecs =
                    historySvc.inspectBlockAsync("world", 7, 64, 7, Long.MIN_VALUE, Long.MAX_VALUE).join();
                assertEquals(1, chatRecs.size());
                assertEquals(WorldHistoryService.ActionType.CHAT, chatRecs.get(0).actionType());
                assertEquals("", chatRecs.get(0).oldStateSpec());
                assertEquals("", chatRecs.get(0).newStateSpec());
                assertEquals("hello world", chatRecs.get(0).metadata());

                final List<WorldHistoryService.ActionRecord> cmdRecs =
                    historySvc.inspectBlockAsync("world", 8, 64, 8, Long.MIN_VALUE, Long.MAX_VALUE).join();
                assertEquals(5, cmdRecs.size());
                final List<String> cmdTexts = cmdRecs.stream().map(WorldHistoryService.ActionRecord::metadata).toList();
                assertTrue(cmdTexts.contains("/login <redacted>"));
                assertTrue(cmdTexts.contains("register <redacted>"));
                assertTrue(cmdTexts.contains("/l <redacted>"));
                assertTrue(cmdTexts.contains("/list"));
                assertTrue(cmdTexts.contains("/l2 safe-arg"));
                assertFalse(cmdTexts.stream().anyMatch(s -> s.contains("supersecret123") || s.contains("pass1") || s.contains("mypass")));

                final List<WorldHistoryService.ActionRecord> killRecs =
                    historySvc.inspectBlockAsync("world", 9, 64, 9, Long.MIN_VALUE, Long.MAX_VALUE).join();
                assertEquals(1, killRecs.size());
                assertEquals(WorldHistoryService.ActionType.ENTITY_KILL, killRecs.get(0).actionType());
                assertEquals("minecraft:villager", killRecs.get(0).oldStateSpec());
                assertEquals("minecraft:villager", killRecs.get(0).metadata());

                final List<WorldHistoryService.ActionRecord> hangPlace =
                    historySvc.inspectBlockAsync("world", 10, 64, 10, Long.MIN_VALUE, Long.MAX_VALUE).join();
                assertEquals(1, hangPlace.size());
                assertEquals(WorldHistoryService.ActionType.HANGING_PLACE, hangPlace.get(0).actionType());
                assertEquals("minecraft:item_frame", hangPlace.get(0).newStateSpec());

                final List<WorldHistoryService.ActionRecord> hangBreak =
                    historySvc.inspectBlockAsync("world", 11, 64, 11, Long.MIN_VALUE, Long.MAX_VALUE).join();
                assertEquals(1, hangBreak.size());
                assertEquals(WorldHistoryService.ActionType.HANGING_BREAK, hangBreak.get(0).actionType());
                assertEquals("minecraft:painting", hangBreak.get(0).oldStateSpec());

                // lookupRadiusAsync, lookupActorAsync, lookupRecentAsync, and CoreProtectCompatView async reads
                assertEquals(11, historySvc.lookupRadiusAsync("world", 8, 64, 8, 10, "Alice", Long.MIN_VALUE, Long.MAX_VALUE).join().size());
                assertEquals(11, historySvc.lookupActorAsync("Alice", Long.MIN_VALUE, Long.MAX_VALUE).join().size());
                final List<WorldHistoryService.ActionRecord> recent3 = historySvc.lookupRecentAsync(
                    "world", 0, 0, 0, 20, 128, 20, "Alice", Long.MIN_VALUE, Long.MAX_VALUE, 3
                ).join();
                assertEquals(3, recent3.size());
                assertThrows(
                    IllegalArgumentException.class,
                    () -> historySvc.lookupRecentAsync("world", 0, 0, 0, 20, 128, 20, null, 0L, 100L, 0)
                );

                final WorldHistoryService.CoreProtectCompatView cp = historySvc.coreProtectCompat();
                assertTrue(cp.hasPlacedAsync("Alice", "world", 5, 64, 5, Long.MIN_VALUE, Long.MAX_VALUE).join());
                assertEquals(1, cp.blockLookupAsync("world", 5, 64, 5, Long.MIN_VALUE, Long.MAX_VALUE).join().size());
                assertTrue(cp.performLookupAsync("world", 8, 64, 8, 10, "Alice", Long.MIN_VALUE, Long.MAX_VALUE).join().size() >= 11);

                // Prove ZERO .lcau data segment files were written by all of those read queries!
                final Path dataDir = tempDir.resolve("hist-polish/actions/data");
                if (Files.isDirectory(dataDir)) {
                    try (var stream = Files.list(dataDir)) {
                        assertEquals(0L, stream.count(), "API read queries must not flush tiny .lcau segments to disk");
                    }
                }

                // AUDIT-08 / S-005: synchronous GoldLeafCoreProtectApiBridge lookups fail closed on tick threads
                final GoldLeafCoreProtectApiBridge bridge = historySvc.coreProtectBridge();
                bridge.setTickThreadDetectorForTest(() -> true);
                assertThrows(IllegalStateException.class, () -> bridge.blockLookup("minecraft:overworld", 5, 64, 5, 0L, 100L));
                assertThrows(IllegalStateException.class, () -> bridge.performLookup("minecraft:overworld", 5, 64, 5, 4, null, 0L, 100L));
                assertThrows(IllegalStateException.class, () -> bridge.hasPlaced("Alice", "minecraft:overworld", 5, 64, 5, 0L, 100L));
                assertThrows(IllegalStateException.class, () -> bridge.hasRemoved("Alice", "minecraft:overworld", 5, 64, 5, 0L, 100L));
                bridge.setTickThreadDetectorForTest(() -> false);
                assertTrue(bridge.hasPlaced("Alice", "minecraft:overworld", 5, 64, 5, Long.MIN_VALUE, Long.MAX_VALUE));
            }
        }
    }

    @Test
    void pairedPlayerDataSyncMatchesOnPlayerDataSavedCapturesUndoAndManagesFence(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = "pd-sync/snapshots";
        cfg.history.actions.enabled = false;

        final Path playerDataDir = tempDir.resolve("playerdata");
        Files.createDirectories(playerDataDir);
        final UUID playerId = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        final byte[] oldDat = "playerdata-epoch-1-diamond-gear".getBytes(StandardCharsets.UTF_8);
        final byte[] newDat = "playerdata-current-empty-inv".getBytes(StandardCharsets.UTF_8);

        final GoldLeafBulkBlockEditService bulk = new GoldLeafBulkBlockEditService();
        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, null, null, System::currentTimeMillis
            );
            try (GoldLeafWorldHistoryService historySvc = new GoldLeafWorldHistoryService(pitr, audit, bulk, cmd)) {
                pitr.configure(cfg, tempDir, false);
                audit.configure(cfg, tempDir, pitr, false);
                historySvc.setPlayerDataDirForTest(playerDataDir);
                historySvc.reconfigure(cfg);

                // 1. Save playerdata via SPI hook and commit PITR epoch 1
                historySvc.onPlayerDataSaved(playerId, oldDat);
                drainExecutor(historySvc.offTickExecutor());
                final var ep1 = pitr.flushStagedEpochNow(1_700_000_000_000L, io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier.HOT);
                assertNotNull(ep1);

                // Live disk now holds newer playerdata
                final Path liveDatFile = playerDataDir.resolve(playerId + ".dat");
                Files.write(liveDatFile, newDat);

                // 2. Fence-and-capture stage fences the player and captures a real pre-op undo epoch
                final UUID tx1 = UUID.randomUUID();
                final UUID undoId = UUID.randomUUID();
                final var phase1 = historySvc.dispatchPlayerDataSync(
                    new dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PlayerDataSyncRequest(
                        tx1, undoId, UUID.randomUUID(), "Admin",
                        dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO,
                        playerId, (int) ep1.epochId(), ep1.wallTimeMillis(), new byte[0]
                    )
                ).join();
                assertEquals(dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.STATUS_OK, phase1.statusCode());
                assertNotNull(phase1.response());
                assertTrue(phase1.response().undoPlayerDataEpochId() > ep1.epochId(), "Fence-and-capture stage must commit pre-op undo epoch");
                assertTrue(historySvc.isPlayerDataFenced(playerId));

                // Concurrent fence-and-capture with a different txId must fail closed while fenced
                final var concurrent = historySvc.dispatchPlayerDataSync(
                    new dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PlayerDataSyncRequest(
                        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "Admin2",
                        dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO,
                        playerId, (int) ep1.epochId(), ep1.wallTimeMillis(), new byte[0]
                    )
                ).join();
                assertEquals(dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.STATUS_PLAYER_IN_HANDOFF, concurrent.statusCode());

                // 3. Apply stage restores epoch 1 bytes to playerdata/<uuid>.dat and releases fence
                final var phase2 = historySvc.dispatchPlayerDataSync(
                    new dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PlayerDataSyncRequest(
                        tx1, undoId, UUID.randomUUID(), "Admin",
                        dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PD_PHASE_APPLY_PLAYERDATA,
                        playerId, (int) ep1.epochId(), ep1.wallTimeMillis(), new byte[0]
                    )
                ).join();
                assertEquals(dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.STATUS_OK, phase2.statusCode());
                assertFalse(historySvc.isPlayerDataFenced(playerId));
                org.junit.jupiter.api.Assertions.assertArrayEquals(oldDat, Files.readAllBytes(liveDatFile));

                // Undo epoch captured during fence-and-capture holds the pre-op newDat bytes
                final var undoLayer = pitr.checkoutLayerNbt(
                    io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.LAYER_PLAYERDATA,
                    GoldLeafWorldHistoryService.PLAYERDATA_WORLD_ID,
                    GoldLeafWorldHistoryService.playerDataRx(playerId),
                    GoldLeafWorldHistoryService.playerDataRz(playerId),
                    GoldLeafWorldHistoryService.playerDataLocalIdx(playerId),
                    phase1.response().undoPlayerDataEpochId()
                );
                assertNotNull(undoLayer);
                org.junit.jupiter.api.Assertions.assertArrayEquals(
                    newDat, undoLayer.get(GoldLeafWorldHistoryService.playerDataEntryKey(playerId))
                );
            }
        }
    }

    @Test
    void containerRollbackPreservesDistinctItemMetadataAndUndoSurvivesRestart(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = "cmeta/snapshots";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "cmeta/actions";

        final byte[] sharpV = "components:sharpness=5".getBytes(StandardCharsets.UTF_8);
        final byte[] smiteV = "components:smite=5".getBytes(StandardCharsets.UTF_8);
        final GoldLeafBulkBlockEditService bulk = new GoldLeafBulkBlockEditService();

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);

            final int thief = audit.resolveOrRegisterActor(UUID.randomUUID(), "Thief");
            audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 100L, 10, 64, 10, thief,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_REMOVE,
                849, 0, 1, 0L, sharpV
            );
            audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 101L, 10, 64, 10, thief,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_REMOVE,
                849, 0, 2, 0L, smiteV
            );
            assertEquals(2, audit.drainAllRingsNow(0L, 0L));

            final List<io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedContainerDelta> seenApply =
                new ArrayList<>();
            final GoldLeafAuditRollbackCoordinator coord = new GoldLeafAuditRollbackCoordinator(
                audit, bulk, GoldLeafWorldHistoryService::decodeBlockStateSpec
            );
            coord.setLiveContainerDeltaApplier((worldId, actorUuid, deltas, verifier) -> {
                seenApply.addAll(deltas);
                final List<io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedContainerDelta> inv =
                    new ArrayList<>(deltas.size());
                for (final var d : deltas) {
                    inv.add(new io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedContainerDelta(
                        d.x(), d.y(), d.z(), d.itemStateId(), -d.signedDelta(), d.metaBytes()
                    ));
                }
                return CompletableFuture.completedFuture(
                    new GoldLeafAuditRollbackCoordinator.ContainerApplyResult(deltas.size(), 0, 0, inv)
                );
            });

            final var plan = coord.planPlayerRollback(
                "minecraft:overworld", thief, 0, 0, 0, 20, 100, 20, 0L, 200L,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy.PRESERVE_NEWER,
                io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy.FORCE_WITH_AUDIT,
                1000
            );
            assertEquals(2, plan.containerDeltas().size(), "Distinct item component blobs must not merge");
            final var rep = coord.executeRollback(
                plan, UUID.randomUUID(), "Admin",
                io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier.ALLOW_ALL, "reject", true
            ).join();
            assertEquals(dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.STATUS_OK, rep.statusCode());
            assertEquals(2, rep.appliedContainerDeltas());
            assertTrue(seenApply.stream().anyMatch(d -> d.signedDelta() == 1 && java.util.Arrays.equals(sharpV, d.metaBytes())));
            assertTrue(seenApply.stream().anyMatch(d -> d.signedDelta() == 2 && java.util.Arrays.equals(smiteV, d.metaBytes())));

            // Reload coordinator from disk and verify undo replays inverse container deltas WITH metaBytes!
            final List<io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedContainerDelta> seenUndo =
                new ArrayList<>();
            final GoldLeafAuditRollbackCoordinator reloaded = new GoldLeafAuditRollbackCoordinator(
                audit, bulk, GoldLeafWorldHistoryService::decodeBlockStateSpec
            );
            reloaded.setLiveContainerDeltaApplier((worldId, actorUuid, deltas, verifier) -> {
                seenUndo.addAll(deltas);
                return CompletableFuture.completedFuture(
                    new GoldLeafAuditRollbackCoordinator.ContainerApplyResult(deltas.size(), 0, 0, List.of())
                );
            });
            assertTrue(reloaded.hasUndoBatch(rep.undoId()));
            final var undoRep = reloaded.executeUndo(
                rep.undoId(), UUID.randomUUID(), "Admin",
                io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier.ALLOW_ALL
            ).join();
            assertEquals(2, undoRep.appliedContainerDeltas());
            assertTrue(seenUndo.stream().anyMatch(d -> d.signedDelta() == -1 && java.util.Arrays.equals(sharpV, d.metaBytes())));
            assertTrue(seenUndo.stream().anyMatch(d -> d.signedDelta() == -2 && java.util.Arrays.equals(smiteV, d.metaBytes())));
        }
    }

    @Test
    void playerAuxDataAdvancementsAndStatsSyncAndUndoRoundTrip(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = "pd-aux/snapshots";
        cfg.history.actions.enabled = false;

        final Path playerDataDir = tempDir.resolve("playerdata");
        final Path advDir = tempDir.resolve("advancements");
        final Path statsDir = tempDir.resolve("stats");
        Files.createDirectories(playerDataDir);
        Files.createDirectories(advDir);
        Files.createDirectories(statsDir);

        final UUID playerId = UUID.fromString("22345678-1234-5678-9abc-def012345678");
        final byte[] oldDat = "dat-v1".getBytes(StandardCharsets.UTF_8);
        final byte[] oldAdv = "{\"minecraft:story/root\":{\"done\":true}}".getBytes(StandardCharsets.UTF_8);
        final byte[] oldStats = "{\"stats\":{\"minecraft:mined\":{\"minecraft:stone\":5}}}".getBytes(StandardCharsets.UTF_8);
        final byte[] newDat = "dat-v2".getBytes(StandardCharsets.UTF_8);
        final byte[] newAdv = "{\"minecraft:story/root\":{\"done\":true},\"minecraft:story/mine_diamond\":{\"done\":true}}".getBytes(StandardCharsets.UTF_8);
        final byte[] newStats = "{\"stats\":{\"minecraft:mined\":{\"minecraft:stone\":99}}}".getBytes(StandardCharsets.UTF_8);

        final GoldLeafBulkBlockEditService bulk = new GoldLeafBulkBlockEditService();
        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, null, null, System::currentTimeMillis
            );
            try (GoldLeafWorldHistoryService historySvc = new GoldLeafWorldHistoryService(pitr, audit, bulk, cmd)) {
                pitr.configure(cfg, tempDir, false);
                audit.configure(cfg, tempDir, pitr, false);
                historySvc.setPlayerDataDirForTest(playerDataDir);
                historySvc.reconfigure(cfg);

                historySvc.onPlayerDataSaved(playerId, oldDat);
                historySvc.onPlayerAuxDataSaved(playerId, "advancements/" + playerId + ".json", oldAdv);
                historySvc.onPlayerAuxDataSaved(playerId, "stats/" + playerId + ".json", oldStats);
                drainExecutor(historySvc.offTickExecutor());
                final var ep1 = pitr.flushStagedEpochNow(1_700_000_000_000L, LcpArchiveFormat.EpochTier.HOT);
                assertNotNull(ep1);

                Files.write(playerDataDir.resolve(playerId + ".dat"), newDat);
                Files.write(advDir.resolve(playerId + ".json"), newAdv);
                Files.write(statsDir.resolve(playerId + ".json"), newStats);

                final UUID txId = UUID.randomUUID();
                final UUID undoId = UUID.randomUUID();
                final var p1 = historySvc.dispatchPlayerDataSync(
                    new dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PlayerDataSyncRequest(
                        txId, undoId, UUID.randomUUID(), "Admin",
                        dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO,
                        playerId, (int) ep1.epochId(), ep1.wallTimeMillis(), new byte[0]
                    )
                ).join();
                assertEquals(dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.STATUS_OK, p1.statusCode());
                assertNotNull(p1.response());

                final var p2 = historySvc.dispatchPlayerDataSync(
                    new dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PlayerDataSyncRequest(
                        txId, undoId, UUID.randomUUID(), "Admin",
                        dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.PD_PHASE_APPLY_PLAYERDATA,
                        playerId, (int) ep1.epochId(), ep1.wallTimeMillis(), new byte[0]
                    )
                ).join();
                assertEquals(dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.STATUS_OK, p2.statusCode());

                org.junit.jupiter.api.Assertions.assertArrayEquals(oldDat, Files.readAllBytes(playerDataDir.resolve(playerId + ".dat")));
                org.junit.jupiter.api.Assertions.assertArrayEquals(oldAdv, Files.readAllBytes(advDir.resolve(playerId + ".json")));
                org.junit.jupiter.api.Assertions.assertArrayEquals(oldStats, Files.readAllBytes(statsDir.resolve(playerId + ".json")));

                final Map<String, byte[]> undoLayer = pitr.checkoutLayerNbt(
                    LcpArchiveFormat.LAYER_PLAYERDATA,
                    GoldLeafWorldHistoryService.PLAYERDATA_WORLD_ID,
                    GoldLeafWorldHistoryService.playerDataRx(playerId),
                    GoldLeafWorldHistoryService.playerDataRz(playerId),
                    GoldLeafWorldHistoryService.playerDataLocalIdx(playerId),
                    p1.response().undoPlayerDataEpochId()
                );
                assertNotNull(undoLayer);
                org.junit.jupiter.api.Assertions.assertArrayEquals(newDat, undoLayer.get(GoldLeafWorldHistoryService.playerDataEntryKey(playerId)));
                org.junit.jupiter.api.Assertions.assertArrayEquals(newAdv, undoLayer.get("advancements/" + playerId + ".json"));
                org.junit.jupiter.api.Assertions.assertArrayEquals(newStats, undoLayer.get("stats/" + playerId + ".json"));
            }
        }
    }

    @Test
    void blockEntityAndEntityRollbackPersistUndoAcrossRestartAndSuppressRepeatingPlainHopper(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = "be-ent/snapshots";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "be-ent/actions";

        final GoldLeafBulkBlockEditService bulk = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> CompletableFuture.completedFuture(
                new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 0)
            )
        );

        final net.minecraft.nbt.CompoundTag signTag = new net.minecraft.nbt.CompoundTag();
        signTag.putString("id", "minecraft:sign");
        signTag.putInt("x", 10);
        signTag.putInt("y", 64);
        signTag.putInt("z", 10);
        final java.io.ByteArrayOutputStream signOut = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream dos = new java.io.DataOutputStream(signOut)) {
            net.minecraft.nbt.NbtIo.write(signTag, dos);
        }
        final byte[] beNbt = signOut.toByteArray();

        final net.minecraft.nbt.CompoundTag cartTag = new net.minecraft.nbt.CompoundTag();
        cartTag.putString("id", "minecraft:hopper_minecart");
        final net.minecraft.nbt.ListTag motion = new net.minecraft.nbt.ListTag();
        motion.add(net.minecraft.nbt.DoubleTag.valueOf(0.4));
        motion.add(net.minecraft.nbt.DoubleTag.valueOf(0.0));
        motion.add(net.minecraft.nbt.DoubleTag.valueOf(0.0));
        cartTag.put("Motion", motion);
        final java.io.ByteArrayOutputStream cartOut = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream dos = new java.io.DataOutputStream(cartOut)) {
            net.minecraft.nbt.NbtIo.write(cartTag, dos);
        }
        final byte[] entityNbt = cartOut.toByteArray();

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, null, null, System::currentTimeMillis
            );
            try (GoldLeafWorldHistoryService historySvc = new GoldLeafWorldHistoryService(pitr, audit, bulk, cmd)) {
                historySvc.reconfigure(cfg);

                // 1. Repeating plain-item hopper suppressor: allows full 64-item stack, suppresses 65+ continuous transfers, resets after >40 idle ticks
                for (int i = 0; i < 64; i++) {
                    assertFalse(historySvc.shouldSuppressRepeatingPlainHopper(987654L, 264, 100L + (i * 8L)), "transfer " + (i + 1) + " should pass");
                }
                for (int i = 64; i < 80; i++) {
                    assertTrue(historySvc.shouldSuppressRepeatingPlainHopper(987654L, 264, 100L + (i * 8L)), "transfer " + (i + 1) + " should suppress");
                }
                assertFalse(historySvc.shouldSuppressRepeatingPlainHopper(987654L, 264, 100L + (80 * 8L) + 100L), "streak should reset after >40 idle ticks");
            }

            // 2. Record BlockEntity break, Tier 1 container minecart kill, hanging place, and 20 proximal Tier 2 cow kills
            final int griefer = audit.resolveOrRegisterActor(UUID.randomUUID(), "Griefer");
            audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 100L, 10, 64, 10, griefer,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_BLOCK_BREAK, 42, 0, 0, 0L, beNbt
            );
            audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 101L, 12, 64, 12, griefer,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_ENTITY_KILL, 9001, 0, 1, 0L, entityNbt
            );
            audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 102L, 14, 64, 14, griefer,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_HANGING_PLACE, 0, 9002, 1, 0L, entityNbt
            );
            final byte[] cowSpec = "minecraft:cow".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 20; i++) {
                audit.recordActionWithMetaOnRegionThread(
                    "minecraft:overworld", 110L + i, 16 + (i & 3), 64, 16 + ((i >>> 2) & 3), griefer,
                    io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_ENTITY_KILL, 555, 0, 1, 0L, cowSpec
                );
            }
            assertEquals(23, audit.drainAllRingsNow(0L, 0L));

            final List<io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedVoxelRevert> seenBe = new ArrayList<>();
            final List<io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedEntityRevert> seenEnt = new ArrayList<>();
            final GoldLeafAuditRollbackCoordinator coord = new GoldLeafAuditRollbackCoordinator(
                audit, bulk, GoldLeafWorldHistoryService::decodeBlockStateSpec
            );
            coord.setLiveBlockEntityApplier((worldId, actorUuid, bes, policy, verifier) -> {
                seenBe.addAll(bes);
                return CompletableFuture.completedFuture(
                    new GoldLeafAuditRollbackCoordinator.BlockEntityApplyResult(bes.size(), 0, 0, List.copyOf(bes))
                );
            });
            coord.setLiveEntityRevertApplier((worldId, actorUuid, ents, policy, verifier) -> {
                seenEnt.addAll(ents);
                return CompletableFuture.completedFuture(
                    new GoldLeafAuditRollbackCoordinator.EntityRevertApplyResult(ents.size(), 0, 0, List.copyOf(ents))
                );
            });

            final var plan = coord.planPlayerRollback(
                "minecraft:overworld", griefer, 0, 0, 0, 32, 100, 32, 0L, 300L,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy.PRESERVE_NEWER,
                io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy.FORCE_WITH_AUDIT,
                1000
            );
            assertEquals(1, plan.blockEntityReverts().size());
            assertEquals(3, plan.entityReverts().size());
            assertTrue(plan.entityReverts().stream().anyMatch(e ->
                !e.hasBinaryNbt() && "minecraft:cow".equals(e.entityTypeSpec()) && e.count() == 20
            ));

            final var rep = coord.executeRollback(
                plan, UUID.randomUUID(), "Admin",
                io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier.ALLOW_ALL, "reject", true
            ).join();
            assertEquals(dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec.STATUS_OK, rep.statusCode());
            assertEquals(1, seenBe.size());
            org.junit.jupiter.api.Assertions.assertArrayEquals(beNbt, seenBe.get(0).restoreBlockEntityNbt());
            assertEquals(3, seenEnt.size());

            final Path undoFile = tempDir.resolve("be-ent/actions/undo-batches.tsv");
            assertTrue(Files.isRegularFile(undoFile));
            final String undoTsv = Files.readString(undoFile, StandardCharsets.UTF_8);
            assertTrue(undoTsv.contains("\nB\t"), "Expected persisted block-entity undo entry");
            assertTrue(undoTsv.contains("\nE\t"), "Expected persisted entity-revert undo entry");

            // Reload fresh coordinator from disk and verify undo replays both block entities and entities
            final List<io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedVoxelRevert> undoBe = new ArrayList<>();
            final List<io.github.dailystruggle.anvil.audit.LcauArchiveEngine.PlannedEntityRevert> undoEnt = new ArrayList<>();
            final GoldLeafAuditRollbackCoordinator reloaded = new GoldLeafAuditRollbackCoordinator(
                audit, bulk, GoldLeafWorldHistoryService::decodeBlockStateSpec
            );
            reloaded.setLiveBlockEntityApplier((worldId, actorUuid, bes, policy, verifier) -> {
                undoBe.addAll(bes);
                return CompletableFuture.completedFuture(
                    new GoldLeafAuditRollbackCoordinator.BlockEntityApplyResult(bes.size(), 0, 0, List.of())
                );
            });
            reloaded.setLiveEntityRevertApplier((worldId, actorUuid, ents, policy, verifier) -> {
                undoEnt.addAll(ents);
                return CompletableFuture.completedFuture(
                    new GoldLeafAuditRollbackCoordinator.EntityRevertApplyResult(ents.size(), 0, 0, List.of())
                );
            });
            assertTrue(reloaded.hasUndoBatch(rep.undoId()));
            reloaded.executeUndo(
                rep.undoId(), UUID.randomUUID(), "Admin",
                io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier.ALLOW_ALL
            ).join();
            assertEquals(1, undoBe.size());
            org.junit.jupiter.api.Assertions.assertArrayEquals(beNbt, undoBe.get(0).restoreBlockEntityNbt());
            assertEquals(3, undoEnt.size());
        }
    }

    private static void drainExecutor(final ExecutorService executor) throws Exception {
        if (executor instanceof ThreadPoolExecutor tpe) {
            tpe.prestartAllCoreThreads();
            final int workers = Math.max(1, tpe.getCorePoolSize());
            final CyclicBarrier barrier = new CyclicBarrier(workers);
            final List<Future<Void>> futures = new ArrayList<>(workers);
            for (int i = 0; i < workers; i++) {
                futures.add(tpe.submit(() -> {
                    barrier.await(5L, TimeUnit.SECONDS);
                    return null;
                }));
            }
            for (final Future<Void> future : futures) {
                future.get(5L, TimeUnit.SECONDS);
            }
            return;
        }
        executor.submit(() -> { }).get(5L, TimeUnit.SECONDS);
    }

    private static Player createOpPlayer(final String name, final UUID uuid, final List<String> sink) {
        return (Player) Proxy.newProxyInstance(
            Player.class.getClassLoader(),
            new Class<?>[]{Player.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "isOp", "hasPermission" -> true;
                case "getName" -> name;
                case "getUniqueId" -> uuid;
                case "sendMessage" -> {
                    if (args != null && args.length > 0 && args[0] != null) {
                        sink.add(args[0].toString());
                    }
                    yield null;
                }
                default -> null;
            }
        );
    }

    private static CommandSender createOpSender(final String name, final List<String> sink) {
        return (CommandSender) Proxy.newProxyInstance(
            CommandSender.class.getClassLoader(),
            new Class<?>[]{CommandSender.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "isOp", "hasPermission" -> true;
                case "getName" -> name;
                case "sendMessage" -> {
                    if (args != null && args.length > 0 && args[0] != null) {
                        sink.add(args[0].toString());
                    }
                    yield null;
                }
                default -> null;
            }
        );
    }

    @Test
    void layer3ComputeNbtUnwrapsAndRewrapsVanillaDatCleanly() throws Exception {
        // Minimal valid named root TAG_Compound (0x0A, u16 nameLen=0, TAG_Int "XpLevel"=42, TAG_End=0x00)
        final java.io.ByteArrayOutputStream nbtOut = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream dos = new java.io.DataOutputStream(nbtOut)) {
            dos.writeByte(0x0A);
            dos.writeShort(0);
            dos.writeByte(0x03);
            dos.writeUTF("XpLevel");
            dos.writeInt(42);
            dos.writeByte(0x00);
        }
        final byte[] rawNbt = nbtOut.toByteArray();

        // Raw NBT passes through stripGzipIfPresent unchanged and wraps into valid GZIP on vanilla .dat export.
        org.junit.jupiter.api.Assertions.assertArrayEquals(rawNbt, GoldLeafPitrService.stripGzipIfPresent(rawNbt));
        final byte[] wrapped = GoldLeafPitrService.ensureGzipForVanillaDat(rawNbt);
        assertTrue(wrapped.length >= 2 && (wrapped[0] & 0xFF) == 0x1F && (wrapped[1] & 0xFF) == 0x8B);
        org.junit.jupiter.api.Assertions.assertArrayEquals(rawNbt, GoldLeafPitrService.stripGzipIfPresent(wrapped));

        // Already-GZIP'd and synthetic non-NBT payloads pass through ensureGzipForVanillaDat unchanged.
        org.junit.jupiter.api.Assertions.assertArrayEquals(wrapped, GoldLeafPitrService.ensureGzipForVanillaDat(wrapped));
        final byte[] synthetic = "playerdata-test-payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertArrayEquals(synthetic, GoldLeafPitrService.ensureGzipForVanillaDat(synthetic));
        org.junit.jupiter.api.Assertions.assertArrayEquals(synthetic, GoldLeafPitrService.stripGzipIfPresent(synthetic));
    }

    @Test
    void auditServiceCondensesStaticFiltersClocksAndMonotonicFarmsMinusRemovalsInRam(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "condense/actions";
        cfg.history.actions.captureMode = "strict";
        cfg.history.actions.sidecarMode = "bloom-4b";

        try (GoldLeafAuditService audit = new GoldLeafAuditService()) {
            audit.configure(cfg, tempDir, null, false);
            final int hopperId = audit.resolveOrRegisterActor(null, "#hopper");
            final int aliceId = audit.resolveOrRegisterActor(UUID.randomUUID(), "Alice");

            // 1) Static sorter filter at (10,64,10): 100 zero-net +1/-1 pass-throughs -> 0 events on disk.
            for (int i = 0; i < 100; i++) {
                audit.recordActionOnRegionThread(
                    "minecraft:overworld", 100L + i * 8L, 10, 64, 10, hopperId,
                    io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_ADD, 501, 0, 1, 0L
                );
                audit.recordActionOnRegionThread(
                    "minecraft:overworld", 104L + i * 8L, 10, 64, 10, hopperId,
                    io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_REMOVE, 501, 0, 1, 0L
                );
            }

            // 2) Farm chest at (20,64,20): +250 iron -> Alice takes -64 -> +150 iron -> 3 events on disk, net +336.
            for (int i = 0; i < 250; i++) {
                audit.recordActionOnRegionThread(
                    "minecraft:overworld", 1000L + i * 8L, 20, 64, 20, hopperId,
                    io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_ADD, 801, 0, 1, 0L
                );
            }
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 4000L, 20, 64, 20, aliceId,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_REMOVE, 801, 0, 64, 0L
            );
            for (int i = 0; i < 150; i++) {
                audit.recordActionOnRegionThread(
                    "minecraft:overworld", 4100L + i * 8L, 20, 64, 20, hopperId,
                    io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_ADD, 801, 0, 1, 0L
                );
            }

            // 3) Periodic Etho clock hopper at (30,64,30): +20 then -20 then +12 at 8-tick cadence -> 1 event (+12).
            long ct = 6000L;
            for (int i = 0; i < 20; i++) {
                audit.recordActionOnRegionThread(
                    "minecraft:overworld", ct, 30, 64, 30, hopperId,
                    io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_ADD, 901, 0, 1, 0L
                );
                ct += 8L;
            }
            for (int i = 0; i < 20; i++) {
                audit.recordActionOnRegionThread(
                    "minecraft:overworld", ct, 30, 64, 30, hopperId,
                    io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_REMOVE, 901, 0, 1, 0L
                );
                ct += 8L;
            }
            for (int i = 0; i < 12; i++) {
                audit.recordActionOnRegionThread(
                    "minecraft:overworld", ct, 30, 64, 30, hopperId,
                    io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_CONTAINER_ADD, 901, 0, 1, 0L
                );
                ct += 8L;
            }

            final int persisted = audit.drainAllRingsNow(0L, 0L);
            assertEquals(4, persisted, "653 raw hopper/player transfers must condense to 4 persisted events");
            assertEquals(200L, audit.hopperStaticDroppedTotal());
            assertEquals(398L, audit.hopperMonotonicCondensedTotal());
            assertEquals(51L, audit.hopperClockCondensedTotal());

            // Global rollback of farm chest restores exact n accumulated items minus Alice's removal (-336).
            final var farmPlan = audit.planFilteredRollbackOffTick(
                "minecraft:overworld",
                java.util.Set.of(),
                java.util.Set.of(),
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ACTION_MASK_CONTAINER,
                null,
                19, 63, 19, 21, 65, 21,
                0L, 10_000L,
                io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy.OVERWRITE_ALL
            );
            assertEquals(1, farmPlan.containerDeltas().size());
            assertEquals(-336, farmPlan.containerDeltas().get(0).signedDelta());
        }
    }
}
