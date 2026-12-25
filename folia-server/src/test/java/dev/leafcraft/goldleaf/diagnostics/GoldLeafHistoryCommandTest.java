package dev.leafcraft.goldleaf.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.audit.GoldLeafAuditRollbackCoordinator;
import dev.leafcraft.goldleaf.audit.GoldLeafAuditService;
import dev.leafcraft.goldleaf.audit.GoldLeafWorldHistoryService;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrService;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 tests for {@link GoldLeafHistoryCommand}, decoupled {@link GoldLeafCommands} root
 * permissions, sender-bound preview confirmation tokens, and {@link GoldLeafConfig} fail-closed
 * validation bounds ({@code goldleaf-ADR-054}, {@code goldleaf-ADR-055}, {@code S-004}, {@code S-007}).
 */
public class GoldLeafHistoryCommandTest {

    @Test
    void historyConfigDefaultsValidAndOutOfRangeValuesFailClosed() throws Exception {
        final GoldLeafConfig clean = new GoldLeafConfig();
        clean.validate();
        assertTrue(clean.history.snapshots.enabled);
        assertTrue(clean.history.actions.enabled);
        assertTrue(clean.history.snapshots.copyOnFirstEdit);
        assertTrue(clean.history.snapshots.hotElisionWithStrictAudit);
        assertEquals(8, clean.history.snapshots.maxArchiveGb);
        assertEquals(4, clean.history.actions.maxArchiveGb);
        assertEquals("reject", clean.history.commands.offlineRegionPolicy);
        assertEquals("quarantine-diff", clean.history.snapshots.defaultContainerPolicy);
        assertEquals("preserve-newer", clean.history.actions.conflictPolicy);

        final GoldLeafConfig badRing = new GoldLeafConfig();
        badRing.history.actions.regionRingSlots = 3000; // non-power-of-two
        assertThrows(ConfigurateException.class, badRing::validate);

        final GoldLeafConfig badFlush = new GoldLeafConfig();
        badFlush.history.snapshots.flushBatchKb = 64; // < 256 KiB E3-A WAF guard
        assertThrows(ConfigurateException.class, badFlush::validate);

        final GoldLeafConfig badOffline = new GoldLeafConfig();
        badOffline.history.commands.offlineRegionPolicy = "invalid";
        assertThrows(ConfigurateException.class, badOffline::validate);

        final GoldLeafConfig badTtl = new GoldLeafConfig();
        badTtl.history.commands.previewTtlSeconds = 5;
        assertThrows(ConfigurateException.class, badTtl::validate);
    }

    @Test
    void rootCommandDecoupledFromHudPermissionAndEnforcesFineGrainedHistoryRbac() {
        final List<String> modOut = new ArrayList<>();
        final CommandSender mod = fakeSender("ModAlice", false, Set.of(GoldLeafHistoryCommand.PERM_INSPECT), modOut);
        final Command root = GoldLeafCommands.createGoldLeafCommand();

        // Moderator with ONLY goldleaf.history.inspect can see /goldleaf and invoke history,
        // but is denied /goldleaf hud and /goldleaf history rewind
        assertTrue(root.tabComplete(mod, "goldleaf", new String[]{""}).contains("history"));
        assertTrue(root.tabComplete(mod, "goldleaf", new String[]{""}).contains("h"));

        modOut.clear();
        root.execute(mod, "goldleaf", new String[]{"hud"});
        assertTrue(modOut.stream().anyMatch(m -> m.contains(GoldLeafCommands.PERM_HUD)));

        modOut.clear();
        root.execute(mod, "goldleaf", new String[]{"h", "rewind", "t:10m", "box:0,0,0,5,5,5"});
        assertTrue(modOut.stream().anyMatch(m -> m.contains(GoldLeafHistoryCommand.PERM_REWIND)));
    }

    @Test
    void previewTokenSenderBindingTtlExpiryNoPolicyOverrideAndCancel(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "cmd-snaps";
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "cmd-acts";
        cfg.history.commands.previewTtlSeconds = 30;

        final AtomicLong fakeClock = new AtomicLong(1_700_000_000_000L);
        final int[][] snapChunk = new int[24][4096];
        snapChunk[4][0] = 57;
        final int[][] liveChunk = new int[24][4096];
        liveChunk[4][0] = 1;
        final AtomicInteger editsExecuted = new AtomicInteger();

        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> {
                editsExecuted.addAndGet(ops.size());
                return CompletableFuture.completedFuture(
                    new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 1)
                );
            }
        );

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);

            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, snapChunk);
            pitr.flushStagedEpochNow(fakeClock.get() - 60_000L, EpochTier.HOT);

            final int actorId = audit.resolveOrRegisterActor(UUID.randomUUID(), "Builder");
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 10L, 1, 64, 1, actorId, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 1, 0, 0L
            );
            audit.drainAllRingsNow(0L, 0L);

            final GoldLeafPitrRestoreCoordinator pitrCoord = new GoldLeafPitrRestoreCoordinator(
                pitr, bulkSvc, (w, cx, cz) -> liveChunk, id -> "state:" + id
            );
            final GoldLeafAuditRollbackCoordinator auditCoord = new GoldLeafAuditRollbackCoordinator(
                audit, bulkSvc, id -> "state:" + id
            );
            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, pitrCoord, auditCoord, fakeClock::get
            );

            final List<String> adminOut = new ArrayList<>();
            final CommandSender admin = fakeSender("AdminA", true, Set.of(), adminOut);
            final List<String> otherOut = new ArrayList<>();
            final CommandSender other = fakeSender("AdminB", true, Set.of(), otherOut);

            // Inspect + pagination
            cmd.execute(admin, new String[]{"inspect", "1", "64", "1", "w:minecraft:overworld"});
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("Builder")));
            adminOut.clear();
            cmd.execute(admin, new String[]{"page", "1"});
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("page 1/1")));

            // Rewind with explicit preview mints a 6-hex token
            adminOut.clear();
            cmd.execute(admin, new String[]{"rewind", "snapshot:1", "box:0,0,0,5,5,5", "w:minecraft:overworld", "preview"});
            final String token = extractToken(adminOut);
            assertEquals(0, editsExecuted.get());

            // 1. Another sender cannot confirm AdminA's token
            cmd.execute(other, new String[]{"confirm", token});
            assertTrue(otherOut.stream().anyMatch(s -> s.contains("unknown, expired, or bound to another sender")));
            assertEquals(0, editsExecuted.get());

            // 2. Policy override arguments on confirm are rejected fail-closed (ADR-054 §5.2)
            adminOut.clear();
            cmd.execute(admin, new String[]{"confirm", token, "containers:force-with-audit"});
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("Invalid /goldleaf history syntax")));
            assertEquals(0, editsExecuted.get());

            // 3. Valid confirm by original sender executes once and consumes token
            adminOut.clear();
            cmd.execute(admin, new String[]{"confirm", token});
            assertEquals(1, editsExecuted.get());
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("Rewind status=0x0")));

            // 4. Token expiry after preview-ttl-seconds (60s default -> advance 120s)
            adminOut.clear();
            cmd.execute(admin, new String[]{"rewind", "snapshot:1", "box:0,0,0,5,5,5", "w:minecraft:overworld", "preview"});
            final String expiringToken = extractToken(adminOut);
            fakeClock.addAndGet(120_000L);
            adminOut.clear();
            cmd.execute(admin, new String[]{"confirm", expiringToken});
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("unknown, expired, or bound to another sender")));
            assertEquals(1, editsExecuted.get());

            // 5. Status & snapshots verbs work cleanly
            adminOut.clear();
            cmd.execute(admin, new String[]{"status"});
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("snapshots[mode=standalone")));
            adminOut.clear();
            cmd.execute(admin, new String[]{"snapshots"});
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("snapshot#1")));

            // 6. Zero-write inspect/lookup shows container item labels and UTF-8 chat/sign text cleanly
            final int beforeSegs = audit.statusSummary().segmentCount();
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 20L, 4, 64, 4, actorId, LcauArchiveFormat.ACTION_CONTAINER_ADD, 55, 0, 12, 0L
            );
            audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 21L, 4, 64, 4, actorId, LcauArchiveFormat.ACTION_CHAT, 0, 0, 0, 0L,
                "found diamonds!".getBytes(java.nio.charset.StandardCharsets.UTF_8)
            );
            audit.recordActionWithMetaOnRegionThread(
                "minecraft:overworld", 22L, 4, 64, 4, actorId, LcauArchiveFormat.ACTION_SIGN_EDIT, 2, 2, 0, 0L,
                "FRONT:Vault".getBytes(java.nio.charset.StandardCharsets.UTF_8)
            );
            adminOut.clear();
            final String item55Label = GoldLeafWorldHistoryService.LIVE_STATE_CODEC.decodeItem(55);
            cmd.execute(admin, new String[]{"inspect", "4", "64", "4", "w:minecraft:overworld"});
            assertEquals(beforeSegs, audit.statusSummary().segmentCount(), "inspect must not force disk flush");
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("item=" + item55Label + " amount=12")));
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("text=\"found diamonds!\"")));
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("text=\"FRONT:Vault\"")));

            // Unbounded lookup uses lookupRecentOffTick and filters container item specs cleanly
            adminOut.clear();
            cmd.execute(admin, new String[]{"lookup", "b:" + item55Label, "w:minecraft:overworld"});
            assertEquals(beforeSegs, audit.statusSummary().segmentCount(), "lookup must not force disk flush");
            assertTrue(adminOut.stream().anyMatch(s -> s.contains("item=" + item55Label + " amount=12")));
        }
    }

    @Test
    void coreProtectParityFiltersConsoleFailClosedAndZeroArgUndo(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = false;
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "cp-parity-acts";

        final java.util.Map<String, String> worldBlocks = new java.util.LinkedHashMap<>();
        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> {
                for (final io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp op : ops) {
                    worldBlocks.put(op.x() + "," + op.y() + "," + op.z(), op.blockStateSpec());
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

            final int alice = audit.resolveOrRegisterActor(UUID.randomUUID(), "Alice");
            final int bob = audit.resolveOrRegisterActor(UUID.randomUUID(), "Bob");
            // Alice places state 46 at (1,64,1) and breaks state 1 at (2,64,1); Bob places state 5 at (3,64,1)
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 10L, 1, 64, 1, alice, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 46, 0, 0L
            );
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 11L, 2, 64, 1, alice, LcauArchiveFormat.ACTION_BLOCK_BREAK, 1, 0, 0, 0L
            );
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 12L, 3, 64, 1, bob, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 5, 0, 0L
            );
            audit.recordActionOnRegionThread(
                "minecraft:overworld", 13L, 4, 64, 1, bob, LcauArchiveFormat.ACTION_CONTAINER_REMOVE, 55, 0, -4, 0L
            );
            audit.drainAllRingsNow(0L, 0L);

            final GoldLeafAuditRollbackCoordinator auditCoord = new GoldLeafAuditRollbackCoordinator(
                audit, bulkSvc, id -> "state:" + id
            );
            final GoldLeafHistoryCommand cmd = new GoldLeafHistoryCommand(
                pitr, audit, null, auditCoord, System::currentTimeMillis
            );

            final List<String> out = new ArrayList<>();
            final CommandSender console = fakeSender("CONSOLE", true, Set.of(), out);

            // 1. Console r:<radius> lookup and near fail closed (S-004)
            out.clear();
            cmd.execute(console, new String[]{"lookup", "r:10", "w:minecraft:overworld"});
            assertTrue(out.stream().anyMatch(s -> s.contains("Invalid /goldleaf history syntax")));
            out.clear();
            cmd.execute(console, new String[]{"near"});
            assertTrue(out.stream().anyMatch(s -> s.contains("Invalid /goldleaf history syntax")));

            // 2. Composite a:block + multi-actor u:Alice,Bob + exclude e:<state5> matches only (1,64,1) and (2,64,1)
            final String state5Label = GoldLeafWorldHistoryService.decodeBlockStateSpec(5);
            final String state46Label = GoldLeafWorldHistoryService.decodeBlockStateSpec(46);
            out.clear();
            cmd.execute(console, new String[]{
                "lookup", "u:Alice,Bob", "a:block", "e:" + state5Label, "box:0,60,0,10,70,10", "w:minecraft:overworld"
            });
            assertTrue(out.stream().anyMatch(s -> s.contains("total=2")), "Expected 2 matched lines: " + out);

            // 3. Composite a:container lookup matches Bob's container removal
            out.clear();
            cmd.execute(console, new String[]{"lookup", "a:container", "box:0,60,0,10,70,10", "w:minecraft:overworld"});
            assertTrue(out.stream().anyMatch(s -> s.contains("total=1")), "Expected 1 container line: " + out);

            // 4. Filtered rollback: #preview works, and rollback a:+block b:<state46> reverts ONLY (1,64,1)
            out.clear();
            cmd.execute(console, new String[]{
                "rollback", "u:Alice,Bob", "a:+block", "b:" + state46Label, "box:0,60,0,10,70,10", "w:minecraft:overworld", "#preview"
            });
            final String token = extractToken(out);
            assertTrue(worldBlocks.isEmpty());

            out.clear();
            cmd.execute(console, new String[]{"confirm", token});
            assertEquals(1, worldBlocks.size());
            assertEquals("state:0", worldBlocks.get("1,64,1"));

            // 5. Zero-arg undo reverses the sender's most recent rollback back to state:46
            out.clear();
            cmd.execute(console, new String[]{"undo"});
            assertTrue(out.stream().anyMatch(s -> s.contains("Undo status=0x0")), "Unexpected undo output: " + out);
            assertEquals("state:46", worldBlocks.get("1,64,1"));
        }
    }

    private static String extractToken(final List<String> lines) {
        for (final String line : lines) {
            final int idx = line.indexOf("/goldleaf history confirm ");
            if (idx >= 0) {
                return line.substring(idx + "/goldleaf history confirm ".length()).trim();
            }
        }
        throw new AssertionError("No preview confirm token found in: " + lines);
    }

    private static CommandSender fakeSender(
        final String name,
        final boolean op,
        final Set<String> perms,
        final List<String> out
    ) {
        return (CommandSender) Proxy.newProxyInstance(
            CommandSender.class.getClassLoader(),
            new Class<?>[]{CommandSender.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "isOp" -> op;
                case "hasPermission" -> op || (args != null && args.length == 1 && perms.contains(String.valueOf(args[0])));
                case "sendMessage" -> {
                    if (args != null && args.length >= 1) {
                        out.add(String.valueOf(args[0]));
                    }
                    yield null;
                }
                default -> null;
            }
        );
    }
}
