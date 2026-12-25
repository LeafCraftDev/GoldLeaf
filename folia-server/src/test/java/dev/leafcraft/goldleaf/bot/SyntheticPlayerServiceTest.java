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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
}
