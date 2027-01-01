package dev.leafcraft.goldleaf.bot;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit, quota, and zero-leak lifecycle tests for {@link SyntheticPlayerService}
 * ({@code goldleaf-ADR-015}).
 */
class SyntheticPlayerServiceTest {

    @AfterEach
    void restoreConfig() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.bots.enabled = false;
        cfg.bots.maxTotal = 16;
        cfg.bots.maxPerPlayer = 2;
        cfg.bots.allowChunkLoading = false;
        SyntheticPlayerService.global().shutdownAll();
    }

    @Test
    void disabledByDefaultRejectsSpawnFailClosed() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        assertFalse(cfg.bots.enabled);
        final SyntheticPlayerService service = new SyntheticPlayerService();
        final SyntheticPlayerHandle.PositionSnapshot pos =
            new SyntheticPlayerHandle.PositionSnapshot("world", 0.5, 64.0, 0.5, 0.0f, 0.0f);

        assertThrows(
            IllegalStateException.class,
            () -> service.spawn("farm_bot", UUID.randomUUID(), pos, false)
        );
    }

    @Test
    void deterministicUuidAndQuotaEnforcementAndRegionDispatch() throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.bots.enabled = true;
        cfg.bots.maxTotal = 3;
        cfg.bots.maxPerPlayer = 2;
        cfg.bots.allowChunkLoading = false;

        final SyntheticPlayerService service = new SyntheticPlayerService();
        final List<String> dispatchedRegions = new ArrayList<>();
        service.setRegionDispatcher((world, cx, cz, task) -> {
            dispatchedRegions.add(world + ":" + cx + "," + cz);
            task.run();
        });

        final UUID ownerA = UUID.randomUUID();
        final UUID ownerB = UUID.randomUUID();
        final SyntheticPlayerHandle.PositionSnapshot pos1 =
            new SyntheticPlayerHandle.PositionSnapshot("world", 16.5, 64.0, 32.5, 0.0f, 0.0f);

        assertEquals(
            SyntheticPlayerService.deterministicUuid("IronFarmBot"),
            SyntheticPlayerService.deterministicUuid("ironfarmbot")
        );
        assertNotEquals(
            SyntheticPlayerService.deterministicUuid("IronFarmBot"),
            SyntheticPlayerService.deterministicUuid("RaidFarmBot")
        );

        final SyntheticPlayerHandle bot1 = service.spawn("IronFarmBot", ownerA, pos1, true).get();
        assertTrue(bot1.isSyntheticPlayer());
        assertFalse(bot1.isChunkLoadingAllowed(), "Config allowChunkLoading=false must override request");
        assertTrue(dispatchedRegions.contains("world:1,2"));

        service.spawn("RaidFarmBot", ownerA, pos1, false).get();
        // Per-owner cap reached (2)
        assertThrows(IllegalStateException.class, () -> service.spawn("ThirdBotA", ownerA, pos1, false));

        // Second owner can spawn up to global cap (3)
        service.spawn("WitchBot", ownerB, pos1, false).get();
        assertThrows(IllegalStateException.class, () -> service.spawn("FourthGlobal", ownerB, pos1, false));

        // Action dispatch & cross-region teleport
        assertEquals(1, service.dispatchAction(bot1.uuid(), SyntheticPlayerAction.move(4.0, 0.0, -2.0)).get());
        assertEquals(20.5, bot1.positionSnapshot().x(), 0.001);

        final SyntheticPlayerHandle.PositionSnapshot netherPos =
            new SyntheticPlayerHandle.PositionSnapshot("world_nether", 64.0, 128.0, 64.0, 90.0f, 0.0f);
        service.teleport(bot1.uuid(), netherPos).get();
        assertEquals("world_nether", bot1.positionSnapshot().worldName());
        assertTrue(dispatchedRegions.contains("world_nether:4,4"));

        // Owner quit cleans up only ownerA's bots
        assertEquals(2, service.onOwnerQuit(ownerA));
        assertEquals(1, service.activeCount());
        assertEquals(1, service.shutdownAll());
        assertEquals(0, service.activeCount());
    }

    @Test
    void repeatedSpawnDespawnZeroLeakGate() throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.bots.enabled = true;
        cfg.bots.maxTotal = 16;
        cfg.bots.maxPerPlayer = 8;

        final SyntheticPlayerService service = new SyntheticPlayerService();
        final AtomicInteger attached = new AtomicInteger();
        final AtomicInteger detached = new AtomicInteger();
        service.setLifecycleBridge(new SyntheticPlayerService.LifecycleBridge() {
            @Override
            public void onAttach(final SyntheticPlayerHandle handle) {
                attached.incrementAndGet();
            }

            @Override
            public void onTeleport(
                final SyntheticPlayerHandle handle,
                final SyntheticPlayerHandle.PositionSnapshot target
            ) {
            }

            @Override
            public void onDetach(final SyntheticPlayerHandle handle) {
                detached.incrementAndGet();
            }
        });

        final UUID owner = UUID.randomUUID();
        final SyntheticPlayerHandle.PositionSnapshot pos =
            new SyntheticPlayerHandle.PositionSnapshot("world", 0.0, 64.0, 0.0, 0.0f, 0.0f);

        for (int i = 0; i < 150; i++) {
            final SyntheticPlayerHandle h = service.spawn("bot_" + i, owner, pos, false).get();
            assertTrue(service.despawn(h.uuid()));
            assertFalse(service.despawn(h.uuid()), "Second despawn must be idempotent");
        }

        assertEquals(150, attached.get());
        assertEquals(150, detached.get());
        assertEquals(0, service.activeCount());
    }

    @Test
    void invalidBotConfigBoundsFailClosed() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.bots.maxTotal = 2;
        cfg.bots.maxPerPlayer = 4;
        assertThrows(ConfigurateException.class, cfg::validate);
    }

    @Test
    void foliaBridgeTracksAttachTeleportDetachAndRejectsNullTask() {
        final FoliaSyntheticPlayerBridge bridge = new FoliaSyntheticPlayerBridge();
        assertThrows(NullPointerException.class, () -> bridge.executeOnRegion("world", 0, 0, null));

        final AtomicInteger ran = new AtomicInteger();
        bridge.executeOnRegion("world", 1, 2, ran::incrementAndGet);
        assertEquals(1, ran.get(), "Headless test mode executes region task directly");

        final SyntheticPlayerHandle.PositionSnapshot start =
            new SyntheticPlayerHandle.PositionSnapshot("world", 8.0, 64.0, 8.0, 0.0f, 0.0f);
        final SyntheticPlayerHandle.PositionSnapshot dest =
            new SyntheticPlayerHandle.PositionSnapshot("world", 64.0, 64.0, 64.0, 0.0f, 0.0f);
        final SyntheticPlayerHandle handle = new SyntheticPlayerHandle(
            SyntheticPlayerService.deterministicUuid("bridge_test_bot"),
            "bridge_test_bot",
            UUID.randomUUID(),
            false,
            start
        );

        bridge.onAttach(handle);
        assertEquals(1, bridge.attachedCount());
        bridge.onTeleport(handle, dest);
        assertEquals(1, bridge.attachedCount());
        bridge.onDetach(handle);
        assertEquals(0, bridge.attachedCount());
    }

    @Test
    void dispatchActionAndTeleportFailFutureOnSchedulingErrorWithoutLeakingAction() throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.bots.enabled = true;
        final SyntheticPlayerService service = new SyntheticPlayerService();
        final SyntheticPlayerHandle.PositionSnapshot pos =
            new SyntheticPlayerHandle.PositionSnapshot("world", 0.5, 64.0, 0.5, 0.0f, 0.0f);

        final SyntheticPlayerHandle bot = service.spawn("fail_sched_bot", UUID.randomUUID(), pos, false).get();

        // Install a failing region dispatcher after spawn
        service.setRegionDispatcher((world, cx, cz, task) -> {
            throw new IllegalStateException("simulated region schedule failure");
        });

        final var actionFuture = service.dispatchAction(bot.uuid(), SyntheticPlayerAction.move(1.0, 0.0, 0.0));
        assertTrue(actionFuture.isCompletedExceptionally(), "dispatchAction must fail the future on scheduling error");
        assertEquals(0, bot.drainActionsOnRegionThread(), "Failed schedule must not leave an orphaned queued action");

        final var tpFuture = service.teleport(
            bot.uuid(),
            new SyntheticPlayerHandle.PositionSnapshot("unknown_world", 10.0, 64.0, 10.0, 0.0f, 0.0f)
        );
        assertTrue(tpFuture.isCompletedExceptionally(), "teleport must fail the future on scheduling error");
    }

    @Test
    void dispatchActionNotifiesLifecycleBridgeOnRegionThread() throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.bots.enabled = true;
        final SyntheticPlayerService service = new SyntheticPlayerService();
        final List<SyntheticPlayerAction.Kind> bridgeActions = new ArrayList<>();
        service.setLifecycleBridge(new SyntheticPlayerService.LifecycleBridge() {
            @Override
            public void onAttach(final SyntheticPlayerHandle handle) {
            }

            @Override
            public void onTeleport(
                final SyntheticPlayerHandle handle,
                final SyntheticPlayerHandle.PositionSnapshot target
            ) {
            }

            @Override
            public void onDetach(final SyntheticPlayerHandle handle) {
            }

            @Override
            public void onAction(final SyntheticPlayerHandle handle, final SyntheticPlayerAction action) {
                bridgeActions.add(action.kind());
            }
        });

        final SyntheticPlayerHandle bot = service.spawn(
            "action_bot",
            UUID.randomUUID(),
            new SyntheticPlayerHandle.PositionSnapshot("world", 0.5, 64.0, 0.5, 0.0f, 0.0f),
            false
        ).get();

        assertEquals(1, service.dispatchAction(bot.uuid(), SyntheticPlayerAction.look(90.0f, 15.0f)).get());
        assertEquals(1, service.dispatchAction(bot.uuid(), SyntheticPlayerAction.sneak(true)).get());
        assertEquals(1, service.dispatchAction(bot.uuid(), SyntheticPlayerAction.attack(0, false)).get());
        assertEquals(
            List.of(SyntheticPlayerAction.Kind.LOOK, SyntheticPlayerAction.Kind.SNEAK, SyntheticPlayerAction.Kind.ATTACK),
            bridgeActions
        );
        assertTrue(service.despawn(bot.uuid()));
    }

    @Test
    void repeatingActionsFollowExactIntervalCadenceAndCancelCleanlyOnStopAndDespawn() throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.bots.enabled = true;
        final SyntheticPlayerService service = new SyntheticPlayerService();
        final List<SyntheticPlayerAction.Kind> fired = new ArrayList<>();
        final AtomicInteger repeatingChanged = new AtomicInteger();
        final AtomicInteger stoppedAll = new AtomicInteger();
        service.setLifecycleBridge(new SyntheticPlayerService.LifecycleBridge() {
            @Override
            public void onAttach(final SyntheticPlayerHandle handle) {
            }

            @Override
            public void onTeleport(
                final SyntheticPlayerHandle handle,
                final SyntheticPlayerHandle.PositionSnapshot target
            ) {
            }

            @Override
            public void onDetach(final SyntheticPlayerHandle handle) {
            }

            @Override
            public void onAction(final SyntheticPlayerHandle handle, final SyntheticPlayerAction action) {
                fired.add(action.kind());
            }

            @Override
            public void onRepeatingActionChanged(
                final SyntheticPlayerHandle handle,
                final SyntheticPlayerAction.Kind kind,
                final SyntheticPlayerAction action
            ) {
                repeatingChanged.incrementAndGet();
            }

            @Override
            public void onStopAllRepeatingActions(final SyntheticPlayerHandle handle) {
                stoppedAll.incrementAndGet();
            }
        });

        // Bounds check fail-closed (S-004)
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.attack(-1, false));
        assertThrows(
            IllegalArgumentException.class,
            () -> SyntheticPlayerAction.useItem(SyntheticPlayerAction.MAX_INTERVAL_TICKS + 1, false)
        );

        final SyntheticPlayerHandle bot = service.spawn(
            "repeat_bot",
            UUID.randomUUID(),
            new SyntheticPlayerHandle.PositionSnapshot("world", 0.5, 64.0, 0.5, 0.0f, 0.0f),
            false
        ).get();

        // Schedule attack every 3 ticks and continuous use (every 1 tick)
        assertEquals(1, service.dispatchAction(bot.uuid(), SyntheticPlayerAction.attack(3, false)).get());
        assertEquals(1, service.dispatchAction(bot.uuid(), SyntheticPlayerAction.useItem(0, true)).get());
        assertEquals(2, bot.activeRepeatingActionCount());
        assertEquals(2, fired.size(), "Initial dispatch fires immediately once per repeating action");

        // Advance 6 ticks: USE_ITEM fires every tick (6x), ATTACK fires on ticks 3 and 6 (2x)
        int attackTicks = 0;
        int useTicks = 0;
        fired.clear();
        for (int t = 1; t <= 6; t++) {
            service.tickRepeatingActionsOnRegionThread(bot.uuid());
        }
        for (final SyntheticPlayerAction.Kind k : fired) {
            if (k == SyntheticPlayerAction.Kind.ATTACK) {
                attackTicks++;
            } else if (k == SyntheticPlayerAction.Kind.USE_ITEM) {
                useTicks++;
            }
        }
        assertEquals(2, attackTicks, "interval=3 attack must fire exactly twice across 6 ticks");
        assertEquals(6, useTicks, "continuous use must fire every tick across 6 ticks");

        // Stop single kind
        assertEquals(1, service.stopAction(bot.uuid(), SyntheticPlayerAction.Kind.USE_ITEM).get());
        assertEquals(1, bot.activeRepeatingActionCount());

        // One-shot attack replaces repeating attack
        assertEquals(1, service.dispatchAction(bot.uuid(), SyntheticPlayerAction.attack(0, false)).get());
        assertEquals(0, bot.activeRepeatingActionCount());

        // Schedule drop repeating and stop all
        assertEquals(1, service.dispatchAction(bot.uuid(), SyntheticPlayerAction.dropStack(5, false)).get());
        assertEquals(1, bot.activeRepeatingActionCount());
        assertEquals(1, service.stopAction(bot.uuid(), null).get());
        assertEquals(0, bot.activeRepeatingActionCount());
        assertEquals(1, stoppedAll.get());

        // Despawn clears any active repeating actions (S-002)
        assertEquals(1, service.dispatchAction(bot.uuid(), SyntheticPlayerAction.attack(2, false)).get());
        assertEquals(1, bot.activeRepeatingActionCount());
        assertTrue(service.despawn(bot.uuid()));
        assertEquals(0, bot.activeRepeatingActionCount());
        assertEquals(0, service.tickRepeatingActionsOnRegionThread(bot.uuid()));
        assertTrue(repeatingChanged.get() >= 5);
    }

    @Test
    void extendedSurvivalActionsValidateBoundsAndPreserveLegacyConstructor() {
        // Legacy 8-arg constructor must remain binary/source compatible
        final SyntheticPlayerAction legacy = new SyntheticPlayerAction(
            SyntheticPlayerAction.Kind.LOOK, 45.0f, -10.0f, 0.0, 0.0, 0.0, 0, false
        );
        assertEquals(SyntheticPlayerAction.Kind.LOOK, legacy.kind());
        assertEquals(45.0f, legacy.yaw(), 0.001f);

        // New physics & survival primitives
        final SyntheticPlayerAction steer = SyntheticPlayerAction.steer(1.0f, -0.5f, true, true, false);
        assertEquals(SyntheticPlayerAction.Kind.STEER, steer.kind());
        assertEquals(1.0f, steer.forward(), 0.001f);
        assertEquals(-0.5f, steer.strafe(), 0.001f);
        assertTrue(steer.jump());
        assertTrue(steer.sprint());
        assertFalse(steer.sneak());

        final SyntheticPlayerAction dig = SyntheticPlayerAction.breakBlock(10, 64, -5);
        assertEquals(SyntheticPlayerAction.Kind.BREAK_BLOCK, dig.kind());
        assertEquals(10, dig.blockX());
        assertEquals(64, dig.blockY());
        assertEquals(-5, dig.blockZ());

        final SyntheticPlayerAction useBlock = SyntheticPlayerAction.useOnBlock(10, 64, -5, 1);
        assertEquals(SyntheticPlayerAction.Kind.USE_ON_BLOCK, useBlock.kind());
        assertEquals(1, useBlock.faceOrdinal());

        final SyntheticPlayerAction interact = SyntheticPlayerAction.interactEntity(42);
        assertEquals(SyntheticPlayerAction.Kind.INTERACT_ENTITY, interact.kind());
        assertEquals(42, interact.targetEntityId());

        final SyntheticPlayerAction slot = SyntheticPlayerAction.selectSlot(3);
        assertEquals(SyntheticPlayerAction.Kind.SELECT_SLOT, slot.kind());
        assertEquals(3, slot.hotbarSlot());

        final SyntheticPlayerAction itemSelect = SyntheticPlayerAction.selectItem("minecraft:stone_pickaxe");
        assertEquals(SyntheticPlayerAction.Kind.SELECT_SLOT, itemSelect.kind());
        assertEquals("minecraft:stone_pickaxe", itemSelect.textArg());

        final SyntheticPlayerAction craft = SyntheticPlayerAction.craft("minecraft:crafting_table");
        assertEquals(SyntheticPlayerAction.Kind.CRAFT, craft.kind());
        assertEquals("minecraft:crafting_table", craft.textArg());

        assertEquals(SyntheticPlayerAction.Kind.EAT, SyntheticPlayerAction.eat().kind());
        assertEquals("offer iron_ingot", SyntheticPlayerAction.chat("offer iron_ingot").textArg());

        // Fail-closed bounds checks (S-004)
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.steer(Float.NaN, 0.0f, false, false, false));
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.steer(0.0f, Float.POSITIVE_INFINITY, false, false, false));
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.selectSlot(-1));
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.selectSlot(9));
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.useOnBlock(0, 64, 0, -1));
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.useOnBlock(0, 64, 0, 6));
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.craft("   "));
        assertThrows(IllegalArgumentException.class, () -> SyntheticPlayerAction.chat("x".repeat(257)));
    }

    @Test
    void controllerReceivesRegionTicksExecutesDirectActionsAndDetachesCleanly() throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.bots.enabled = true;
        final SyntheticPlayerService service = new SyntheticPlayerService();
        final List<SyntheticPlayerAction.Kind> executedKinds = new ArrayList<>();
        final AtomicInteger controllerAttachEvents = new AtomicInteger();
        final AtomicInteger controllerDetachCallbacks = new AtomicInteger();

        service.setLifecycleBridge(new SyntheticPlayerService.LifecycleBridge() {
            @Override
            public void onAttach(final SyntheticPlayerHandle handle) {
            }

            @Override
            public void onTeleport(
                final SyntheticPlayerHandle handle,
                final SyntheticPlayerHandle.PositionSnapshot target
            ) {
            }

            @Override
            public void onDetach(final SyntheticPlayerHandle handle) {
            }

            @Override
            public void onAction(final SyntheticPlayerHandle handle, final SyntheticPlayerAction action) {
                executedKinds.add(action.kind());
            }

            @Override
            public void onControllerChanged(
                final SyntheticPlayerHandle handle,
                final SyntheticPlayerController controller
            ) {
                if (controller != null) {
                    controllerAttachEvents.incrementAndGet();
                }
            }
        });

        final SyntheticPlayerHandle bot = service.spawn(
            "ai_bot_1",
            UUID.randomUUID(),
            new SyntheticPlayerHandle.PositionSnapshot("world", 10.5, 64.0, -4.5, 0.0f, 0.0f),
            false
        ).get();
        assertTrue(service.isSyntheticPlayer(bot.uuid()));
        assertFalse(service.isSyntheticPlayer(UUID.randomUUID()));

        final SyntheticPlayerController controller = new SyntheticPlayerController() {
            @Override
            public void onRegionTick(
                final SyntheticPlayerHandle handle,
                final SyntheticPlayerObservation obs,
                final SyntheticPlayerActionSink actions
            ) {
                actions.execute(SyntheticPlayerAction.steer(1.0f, 0.0f, false, true, false));
                actions.execute(SyntheticPlayerAction.look(90.0f, 5.0f));
            }

            @Override
            public void onDetach(final SyntheticPlayerHandle handle) {
                controllerDetachCallbacks.incrementAndGet();
            }
        };

        service.setController(bot.uuid(), controller).get();
        assertEquals(1, controllerAttachEvents.get());
        assertEquals(controller, bot.controller());

        final SyntheticPlayerObservation obs = SyntheticPlayerObservation.minimal(
            100L, "world", 10.5, 64.0, -4.5, 0.0f, 0.0f
        );
        assertEquals(2, service.tickControllerOnRegionThread(bot.uuid(), obs));
        assertEquals(1L, bot.controllerTickCount());
        assertEquals(
            List.of(SyntheticPlayerAction.Kind.STEER, SyntheticPlayerAction.Kind.LOOK),
            executedKinds
        );

        // Despawn must detach controller idempotently (S-002)
        assertTrue(service.despawn(bot.uuid()));
        assertEquals(1, controllerDetachCallbacks.get());
        assertEquals(0, service.tickControllerOnRegionThread(bot.uuid(), obs));
        assertFalse(service.isSyntheticPlayer(bot.uuid()));
    }

    @Test
    void visibleVoxelPatchEnforcesZeroXrayOcclusionRule() {
        // 5x9x9 grid: center is (dy=2, dx=4, dz=4).
        // Put a solid stone wall at dx=5 (all y, z) and diamond ore buried behind it at dx=6.
        final int sy = 5;
        final int sx = 9;
        final int sz = 9;
        final byte[] rawBlocks = new byte[sy * sx * sz];
        final byte[] rawLight = new byte[sy * sx * sz];
        final byte[] rawSky = new byte[sy * sx * sz];
        final boolean[] rawTransparent = new boolean[sy * sx * sz];

        // Fill everything as transparent air first
        for (int i = 0; i < rawBlocks.length; i++) {
            rawBlocks[i] = SyntheticPlayerObservation.VOXEL_AIR;
            rawLight[i] = 15;
            rawSky[i] = 1;
            rawTransparent[i] = true;
        }
        // Solid stone wall completely separating dx >= 5 from dx <= 4
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                final int wallIdx = (y * sx + 5) * sz + z;
                rawBlocks[wallIdx] = SyntheticPlayerObservation.VOXEL_STONE;
                rawTransparent[wallIdx] = false;

                final int behindIdx = (y * sx + 6) * sz + z;
                rawBlocks[behindIdx] = SyntheticPlayerObservation.VOXEL_DIAMOND_ORE;
                rawTransparent[behindIdx] = false;
            }
        }

        final SyntheticPlayerObservation.VisibleVoxelPatch patch =
            SyntheticPlayerObservation.VisibleVoxelPatch.fromRawWindow(
                sy, sx, sz, rawBlocks, rawLight, rawSky, rawTransparent
            );

        // Wall at dx=5 is directly adjacent to reachable air at dx=4 -> MUST be visible
        final int centerWallIdx = (2 * sx + 5) * sz + 4;
        assertEquals(SyntheticPlayerObservation.VOXEL_STONE, patch.blockIds()[centerWallIdx]);

        // Diamond ore at dx=6 is behind solid wall -> MUST be occluded (ZERO X-ray!)
        final int hiddenDiamondIdx = (2 * sx + 6) * sz + 4;
        assertEquals(SyntheticPlayerObservation.VOXEL_OCCLUDED, patch.blockIds()[hiddenDiamondIdx]);
    }

    @Test
    void chunkLoaderRetentionMatchesAllowChunkLoadingFlag() {
        final SyntheticPlayerHandle.PositionSnapshot pos =
            new SyntheticPlayerHandle.PositionSnapshot("world", 0.5, 64.0, 0.5, 0.0f, 0.0f);
        final SyntheticPlayerHandle noLoad = new SyntheticPlayerHandle(
            SyntheticPlayerService.deterministicUuid("no_load_bot"), "no_load_bot", UUID.randomUUID(), false, pos
        );
        final SyntheticPlayerHandle yesLoad = new SyntheticPlayerHandle(
            SyntheticPlayerService.deterministicUuid("yes_load_bot"), "yes_load_bot", UUID.randomUUID(), true, pos
        );
        assertFalse(FoliaSyntheticPlayerBridge.shouldRetainNativeChunkLoader(noLoad));
        assertTrue(FoliaSyntheticPlayerBridge.shouldRetainNativeChunkLoader(yesLoad));
    }

    @Test
    void survivalRecipesEnforceRealIngredientsWithoutFreeItems() {
        final var recipe = SyntheticSurvivalRecipes.lookup("minecraft:crafting_table");
        assertTrue(recipe != null, "crafting_table recipe must exist");
        assertEquals(1, recipe.outputCount());
        assertTrue(SyntheticSurvivalRecipes.lookup("minecraft:bedrock") == null, "Unobtainable items must not be craftable");
        assertTrue(SyntheticSurvivalRecipes.lookup("minecraft:stone_pickaxe") != null);
        assertTrue(SyntheticSurvivalRecipes.lookup("minecraft:bookshelf") != null);
        assertTrue(SyntheticSurvivalRecipes.lookup("minecraft:enchanting_table") != null);
        assertTrue(SyntheticSurvivalRecipes.lookup("minecraft:hopper") != null);
        assertTrue(SyntheticSurvivalRecipes.lookup("minecraft:piston") != null);

        final var flintAndSteel = SyntheticSurvivalRecipes.lookup("minecraft:flint_and_steel");
        assertTrue(flintAndSteel != null, "flint_and_steel recipe must exist");
        assertEquals(1, flintAndSteel.outputCount());
        assertEquals(
            List.of(
                new SyntheticSurvivalRecipes.Ingredient("minecraft:iron_ingot", 1),
                new SyntheticSurvivalRecipes.Ingredient("minecraft:flint", 1)
            ),
            flintAndSteel.ingredients()
        );

        final var blazePowder = SyntheticSurvivalRecipes.lookup("minecraft:blaze_powder");
        assertTrue(blazePowder != null, "blaze_powder recipe must exist");
        assertEquals(2, blazePowder.outputCount());
        assertEquals(
            List.of(new SyntheticSurvivalRecipes.Ingredient("minecraft:blaze_rod", 1)),
            blazePowder.ingredients()
        );

        final var enderEye = SyntheticSurvivalRecipes.lookup("minecraft:ender_eye");
        assertTrue(enderEye != null, "ender_eye recipe must exist");
        assertEquals(1, enderEye.outputCount());
        assertEquals(
            List.of(
                new SyntheticSurvivalRecipes.Ingredient("minecraft:ender_pearl", 1),
                new SyntheticSurvivalRecipes.Ingredient("minecraft:blaze_powder", 1)
            ),
            enderEye.ingredients()
        );
    }

    @Test
    void loopbackOutboundSinkInterceptsKeepAlivePacketsWithoutTimeout() {
        final List<Long> echoedIds = new ArrayList<>();
        final io.netty.channel.embedded.EmbeddedChannel ch = new io.netty.channel.embedded.EmbeddedChannel(
            new FoliaSyntheticPlayerBridge.LoopbackOutboundSink(null, echoedIds::add)
        );
        try {
            ch.writeOutbound(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(987654321L));
            ch.writeOutbound("arbitrary_non_keepalive");
            assertEquals(List.of(987654321L), echoedIds);
            assertEquals(0, ch.outboundMessages().size(), "Outbound sink must consume and release all packets");
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void multiTickMiningAccumulatesVanillaProgressByToolResetsOnSwitchOrGapAndCleansState() {
        final int tickBudget = 4;
        final net.minecraft.core.BlockPos stonePos = new net.minecraft.core.BlockPos(10, 64, -5);
        final net.minecraft.core.BlockPos otherPos = new net.minecraft.core.BlockPos(11, 64, -5);
        final net.minecraft.server.level.ServerLevel fakeLevel = null;

        // 1. Bare-hand stone (hardness=1.5, incorrect tool -> 1 / (1.5 * 100) = 1/150 per tick)
        //    With 4-tick cadence, requires ceil(150 / 4) = 38 swings (152 ticks), never instant-breaking!
        final FoliaSyntheticPlayerBridge.LoopbackBotSession session =
            new FoliaSyntheticPlayerBridge.LoopbackBotSession(null, null, null);
        final float bareHandStonePerTick = 1.0f / 150.0f;
        int bareSwings = 0;
        long tick = 100L;
        int maxStageSeen = -1;
        while (bareSwings < 100) {
            bareSwings++;
            final boolean broke = FoliaSyntheticPlayerBridge.stepMiningSession(
                session, null, fakeLevel, stonePos, bareHandStonePerTick, tick, tickBudget
            );
            if (broke) {
                break;
            }
            final int stage = FoliaSyntheticPlayerBridge.miningCrackStage(session.miningProgress);
            assertTrue(stage >= 0 && stage <= 9, "Crack stage must stay within [0, 9], got " + stage);
            assertTrue(stage >= maxStageSeen, "Crack stage must advance monotonically");
            maxStageSeen = stage;
            tick += tickBudget;
        }
        assertEquals(38, bareSwings, "Bare-hand stone must require 38 swings at 4-tick cadence");
        assertEquals(38, session.lastCompletedBreakSwings);
        assertEquals(9, maxStageSeen, "Slow multi-tick break must traverse up to crack stage 9 before completing");
        assertNull(session.miningPos, "Completed break must clear active miningPos (S-002)");
        assertEquals(0.0f, session.miningProgress);
        assertEquals(-1, session.lastCrackStage);
        assertEquals(0, session.miningSwingCount);

        // 2. Iron pickaxe on stone (speed=6.0, correct tool -> 6 / (1.5 * 30) = 2/15 per tick) -> 2 swings at 4-tick cadence
        final float ironPickStonePerTick = 6.0f / 45.0f;
        assertFalse(FoliaSyntheticPlayerBridge.stepMiningSession(
            session, null, fakeLevel, stonePos, ironPickStonePerTick, 300L, tickBudget
        ));
        assertEquals(5, FoliaSyntheticPlayerBridge.miningCrackStage(session.miningProgress));
        assertTrue(FoliaSyntheticPlayerBridge.stepMiningSession(
            session, null, fakeLevel, stonePos, ironPickStonePerTick, 304L, tickBudget
        ));
        assertEquals(2, session.lastCompletedBreakSwings);

        // 3. Efficiency V diamond pickaxe on stone (speed=8 + 26 = 34 -> 34 / 45 per tick) -> breaks in 1 swing at 4-tick cadence
        final float eff5DiamondStonePerTick = 34.0f / 45.0f;
        assertTrue(FoliaSyntheticPlayerBridge.stepMiningSession(
            session, null, fakeLevel, stonePos, eff5DiamondStonePerTick, 400L, tickBudget
        ));
        assertEquals(1, session.lastCompletedBreakSwings);

        // 4. Target switch resets accumulated progress and swing counter cleanly
        assertFalse(FoliaSyntheticPlayerBridge.stepMiningSession(
            session, null, fakeLevel, stonePos, 0.1f, 500L, tickBudget
        ));
        assertEquals(0.4f, session.miningProgress, 1.0e-5f);
        assertEquals(1, session.miningSwingCount);
        assertFalse(FoliaSyntheticPlayerBridge.stepMiningSession(
            session, null, fakeLevel, otherPos, 0.1f, 504L, tickBudget
        ));
        assertEquals(otherPos, session.miningPos);
        assertEquals(0.4f, session.miningProgress, 1.0e-5f, "Switching target must reset prior block progress");
        assertEquals(1, session.miningSwingCount);

        // 5. Exceeding maxGap (max(12, 4 * 3) = 12 ticks) resets stale progress
        assertEquals(12L, FoliaSyntheticPlayerBridge.miningMaxGapTicks(tickBudget));
        assertFalse(FoliaSyntheticPlayerBridge.stepMiningSession(
            session, null, fakeLevel, otherPos, 0.1f, 504L + 13L, tickBudget
        ));
        assertEquals(0.4f, session.miningProgress, 1.0e-5f, "Stale gap > maxGap must reset progress");
        assertEquals(1, session.miningSwingCount);

        // 6. Explicit clearMiningProgress leaves zero leaked state and bridge read-only helpers fail safe
        session.clearMiningProgress(null, false);
        assertNull(session.miningLevel);
        assertNull(session.miningPos);
        assertEquals(0.0f, session.miningProgress);
        assertEquals(Long.MIN_VALUE, session.lastMineGameTick);
        assertEquals(-1, session.lastCrackStage);
        assertEquals(0, session.miningSwingCount);

        final FoliaSyntheticPlayerBridge bridge = new FoliaSyntheticPlayerBridge();
        final UUID unknown = UUID.randomUUID();
        assertNull(bridge.activeMiningTarget(unknown));
        assertFalse(bridge.isActivelyMining(unknown));
        assertEquals(0, bridge.lastBreakSwingCount(unknown));
    }

    @Test
    void shutdownContextWithoutRegionWorldDataSkipsOverlayAndHandleDisconnectionWithoutNpe() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        if (io.papermc.paper.configuration.GlobalConfiguration.get() == null) {
            io.papermc.paper.configuration.GlobalConfigTestingBase.setupGlobalConfigForTest(
                net.minecraft.core.RegistryAccess.EMPTY
            );
        }

        final net.minecraft.server.level.ServerLevel overworld = mock(net.minecraft.server.level.ServerLevel.class);
        when(overworld.getCurrentWorldData()).thenThrow(
            new IllegalStateException("World mismatch: expected world but got world_nether")
        );
        final net.minecraft.server.level.ServerLevel nether = mock(net.minecraft.server.level.ServerLevel.class);
        when(nether.getCurrentWorldData()).thenReturn(null);

        // canRunWorldDataMutation must inspect TickRegionScheduler without calling Level#getCurrentWorldData
        assertFalse(FoliaSyntheticPlayerBridge.canRunWorldDataMutation(null));
        assertFalse(FoliaSyntheticPlayerBridge.canRunWorldDataMutation(overworld));
        assertFalse(FoliaSyntheticPlayerBridge.canRunWorldDataMutation(nether));

        final net.minecraft.server.level.ServerPlayer player = mock(net.minecraft.server.level.ServerPlayer.class);
        when(player.level()).thenReturn(nether);
        when(player.getId()).thenReturn(42);
        when(player.getScoreboardName()).thenReturn("shutdown_bot");
        final AtomicInteger disconnectCalls = new AtomicInteger();
        final AtomicInteger handleDisconnectionCalls = new AtomicInteger();
        final net.minecraft.network.Connection connection =
            new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND) {
                @Override
                public void disconnect(final net.minecraft.network.chat.Component reason) {
                    disconnectCalls.incrementAndGet();
                }

                @Override
                public void handleDisconnection() {
                    handleDisconnectionCalls.incrementAndGet();
                }
            };
        final io.netty.channel.embedded.EmbeddedChannel channel = new io.netty.channel.embedded.EmbeddedChannel();
        final net.minecraft.server.MinecraftServer stoppedServer = mock(net.minecraft.server.MinecraftServer.class);
        when(stoppedServer.isRunning()).thenReturn(false);
        when(stoppedServer.isStopped()).thenReturn(true);

        final FoliaSyntheticPlayerBridge.LoopbackBotSession session =
            new FoliaSyntheticPlayerBridge.LoopbackBotSession(player, connection, channel);
        session.miningLevel = overworld;
        session.miningPos = new net.minecraft.core.BlockPos(16, 64, -8);
        session.miningProgress = 0.55f;
        session.lastMineGameTick = 1234L;
        session.lastCrackStage = 5;
        session.miningSwingCount = 3;

        // 1. Cross-dimension mining reset (bot portaled world -> world_nether and died) must NEVER throw World mismatch
        session.clearMiningProgress(player, true);
        assertNull(session.miningLevel);
        assertNull(session.miningPos);
        assertEquals(0.0f, session.miningProgress);
        assertEquals(Long.MIN_VALUE, session.lastMineGameTick);
        assertEquals(-1, session.lastCrackStage);
        assertEquals(0, session.miningSwingCount);
        verify(overworld, never()).destroyBlockProgress(anyInt(), any(), anyInt());
        verify(nether, never()).destroyBlockProgress(anyInt(), any(), anyInt());

        // 2. Shutdown disconnect with null region worldData skips both destroyBlockProgress and handleDisconnection
        session.miningLevel = nether;
        session.miningPos = new net.minecraft.core.BlockPos(-96, 64, -160);
        session.miningProgress = 0.75f;
        session.lastCrackStage = 7;
        session.disconnect(stoppedServer);

        assertTrue(session.detached.get());
        assertNull(session.miningLevel);
        assertNull(session.miningPos);
        verify(nether, never()).destroyBlockProgress(anyInt(), any(), anyInt());
        assertEquals(1, disconnectCalls.get(), "shutdown disconnect must still close loopback Connection");
        assertEquals(
            0,
            handleDisconnectionCalls.get(),
            "shutdown disconnect must skip handleDisconnection when region worldData is null"
        );
    }
}
