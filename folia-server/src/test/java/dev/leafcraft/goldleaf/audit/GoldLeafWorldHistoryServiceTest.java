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

        // 1. Default first boot writes master switches to goldleaf.yml without creating goldleaf-history.yml
        final GoldLeafConfig defaults = GoldLeafConfig.load(configFile);
        assertFalse(defaults.history.snapshots.enabled);
        assertFalse(defaults.history.actions.enabled);
        assertFalse(Files.exists(historyFile));
        final String defaultYaml = Files.readString(configFile, StandardCharsets.UTF_8);
        assertTrue(defaultYaml.contains("snapshots:"));
        assertTrue(defaultYaml.contains("actions:"));

        // 2. Enabling actions in goldleaf.yml generates sibling goldleaf-history.yml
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
        assertFalse(enabled.history.snapshots.enabled);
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
}
