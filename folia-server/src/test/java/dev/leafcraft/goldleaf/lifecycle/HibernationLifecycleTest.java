package dev.leafcraft.goldleaf.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.diagnostics.GoldLeafCommands;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

/**
 * Unit tests for {@link HibernationLifecycleSpi} and {@code /goldleaf hibernate}.
 *
 * @governedBy goldleaf-ADR-016
 * @governedBy goldleaf-ADR-037
 * @trace S-004
 * @trace S-005
 */
final class HibernationLifecycleTest {

    @AfterEach
    void cleanupGlobalRegistry() {
        HibernationLifecycleSpi.Registry.global().clearForTests();
    }

    @Test
    void prepareRejectsNonEmptyServerFailClosedWithoutRunningHooksOrGc() {
        final AtomicBoolean hookCalled = new AtomicBoolean(false);
        final AtomicBoolean gcCalled = new AtomicBoolean(false);
        final var registry = new HibernationLifecycleSpi.Registry(
            () -> gcCalled.set(true),
            () -> 128L * 1024L * 1024L,
            () -> false
        );
        registry.register(new SimpleHook("db-pool", () -> hookCalled.set(true), () -> {
        }));

        final var res = registry.prepare(() -> 2, false, true);
        assertFalse(res.allowed());
        assertEquals("players_online=2", res.reason());
        assertFalse(hookCalled.get(), "Hooks must not run when players are online");
        assertFalse(gcCalled.get(), "GC must not run when players are online");
        assertEquals(HibernationLifecycleSpi.State.RUNNING, res.state());
    }

    @Test
    void prepareRunsHooksInOrderOffTickGcAndResumeRunsLifoWithFaultIsolation() {
        final List<String> events = new ArrayList<>();
        final AtomicLong fakeHeap = new AtomicLong(512L * 1024L * 1024L);
        final var registry = new HibernationLifecycleSpi.Registry(
            () -> fakeHeap.set(256L * 1024L * 1024L),
            fakeHeap::get,
            () -> false
        );

        assertTrue(registry.register(new SimpleHook("first", () -> events.add("before:first"), () -> events.add("after:first"))));
        assertFalse(registry.register(new SimpleHook("first", () -> {
        }, () -> {
        })), "Duplicate hook id must be rejected");
        assertTrue(registry.register(new SimpleHook("broken", () -> {
            events.add("before:broken");
            throw new IllegalStateException("pool already closed");
        }, () -> {
            events.add("after:broken");
            throw new IllegalStateException("reconnect failed");
        })));
        assertTrue(registry.register(new SimpleHook("last", () -> events.add("before:last"), () -> events.add("after:last"))));

        final var prep = registry.prepare(() -> 0, false, true);
        assertTrue(prep.allowed());
        assertEquals(3, prep.hooksRun());
        assertEquals(1, prep.hooksFailed());
        assertEquals(List.of("broken"), prep.failedHookIds());
        assertTrue(prep.gcExecuted());
        assertEquals(512L * 1024L * 1024L, prep.usedHeapBeforeBytes());
        assertEquals(256L * 1024L * 1024L, prep.usedHeapAfterBytes());
        assertEquals(HibernationLifecycleSpi.State.PREPARED, prep.state());

        final var resumed = registry.resume();
        assertTrue(resumed.wasPrepared());
        assertEquals(3, resumed.hooksRun());
        assertEquals(1, resumed.hooksFailed());
        assertEquals(List.of("broken"), resumed.failedHookIds());
        assertEquals(HibernationLifecycleSpi.State.RUNNING, resumed.state());

        assertEquals(
            List.of("before:first", "before:broken", "before:last", "after:last", "after:broken", "after:first"),
            events
        );
    }

    @Test
    void prepareSkipsSynchronousGcWhenCalledOnFoliaTickThread() {
        final AtomicBoolean gcCalled = new AtomicBoolean(false);
        final var registry = new HibernationLifecycleSpi.Registry(
            () -> gcCalled.set(true),
            () -> 128L * 1024L * 1024L,
            () -> true
        );
        final var prep = registry.prepare(() -> 0, false, true);
        assertTrue(prep.allowed());
        assertFalse(gcCalled.get(), "Synchronous GC must never run on a Folia tick thread (S-005)");
        assertFalse(prep.gcExecuted());
    }

    @Test
    void concurrentPlayerJoinDuringHooksAbortsPrepareAndResumesHooks() {
        final AtomicInteger players = new AtomicInteger(0);
        final AtomicBoolean gcCalled = new AtomicBoolean(false);
        final AtomicBoolean resumed = new AtomicBoolean(false);
        final var registry = new HibernationLifecycleSpi.Registry(
            () -> gcCalled.set(true),
            () -> 64L * 1024L * 1024L,
            () -> false
        );
        registry.register(new SimpleHook("slow-hook", () -> players.set(1), () -> resumed.set(true)));

        final var res = registry.prepare(players::get, false, true);
        assertFalse(res.allowed(), "Prepare must abort fail-closed when a player joins concurrently");
        assertEquals("players_joined_during_prepare=1", res.reason());
        assertFalse(gcCalled.get(), "GC must be skipped if a player joins concurrently");
        assertFalse(res.gcExecuted());
        assertTrue(resumed.get(), "Hooks must be resumed when prepare aborts");
        assertEquals(HibernationLifecycleSpi.State.RUNNING, res.state());
    }

    @Test
    void blankIdIsRejectedAndUnregisterWorks() {
        final var registry = new HibernationLifecycleSpi.Registry();
        assertThrows(IllegalArgumentException.class, () -> registry.register(new SimpleHook("   ", () -> {
        }, () -> {
        })));
        assertTrue(registry.register(new SimpleHook("voice-bridge", () -> {
        }, () -> {
        })));
        assertEquals(List.of("voice-bridge"), registry.registeredIds());
        assertTrue(registry.unregister("voice-bridge"));
        assertFalse(registry.unregister("voice-bridge"));
    }

    @Test
    void goldLeafHibernateCommandSupportsStatusPrepareAndResume() {
        final List<String> hookCalls = new ArrayList<>();
        HibernationLifecycleSpi.Registry.global().register(
            new SimpleHook("test-plugin", () -> hookCalls.add("prepare"), () -> hookCalls.add("resume"))
        );

        final Command cmd = GoldLeafCommands.createGoldLeafCommand();
        final CommandSender console = Mockito.mock(CommandSender.class);
        Mockito.when(console.hasPermission(GoldLeafCommands.PERM_HUD)).thenReturn(true);
        Mockito.when(console.hasPermission(GoldLeafCommands.PERM_HIBERNATE)).thenReturn(true);

        final List<String> messages = new ArrayList<>();
        Mockito.doAnswer(inv -> {
            messages.add(inv.getArgument(0, String.class));
            return null;
        }).when(console).sendMessage(ArgumentMatchers.anyString());

        assertTrue(cmd.execute(console, "goldleaf", new String[]{"hibernate", "status"}));
        assertTrue(messages.stream().anyMatch(m -> m.contains("state=RUNNING") && m.contains("hooks=1")));

        messages.clear();
        assertTrue(cmd.execute(console, "goldleaf", new String[]{"hibernate", "prepare", "--no-gc"}));
        assertTrue(messages.stream().anyMatch(m -> m.contains("GoldLeaf Hibernate PREPARE ok=true") && m.contains("hooksRun=1")));

        messages.clear();
        assertTrue(cmd.execute(console, "goldleaf", new String[]{"hibernate", "resume"}));
        assertTrue(messages.stream().anyMatch(m -> m.contains("GoldLeaf Hibernate RESUME") && m.contains("wasPrepared=true")));

        assertEquals(List.of("prepare", "resume"), hookCalls);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private record SimpleHook(String id, ThrowingRunnable before, ThrowingRunnable after)
        implements HibernationLifecycleSpi {

        @Override
        public void beforeHibernate() throws Exception {
            this.before.run();
        }

        @Override
        public void afterWake() throws Exception {
            this.after.run();
        }
    }
}
