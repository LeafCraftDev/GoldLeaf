package dev.leafcraft.goldleaf.lifecycle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Plugin and subsystem lifecycle SPI for coordinated zero-idle hibernation and wake cycles.
 *
 * <p>Allows plugins holding external sockets, database pools, or background workers to cleanly
 * quiesce before a CRIU checkpoint or idle {@code /stop}, and reconnect after wake, without
 * requiring a custom CRaC JDK. Enforces zero-player quiesce guards and refuses synchronous GC
 * execution on Folia region tick threads ({@code S-005}).
 *
 * @governedBy goldleaf-ADR-016
 * @governedBy goldleaf-ADR-037
 * @governedBy goldleaf-ADR-011
 * @trace S-004
 * @trace S-005
 */
public interface HibernationLifecycleSpi {

    /**
     * Stable unique identifier for diagnostics and idempotent registration (e.g. plugin name).
     */
    String id();

    /**
     * Quiesces external resources (DB pools, Discord/Redis clients, timers) before hibernation.
     *
     * @throws Exception if quiescing fails; logged and reported fail-closed without hiding faults
     */
    void beforeHibernate() throws Exception;

    /**
     * Restores external resources after the JVM wakes from hibernation.
     *
     * @throws Exception if resuming fails; logged and reported fail-closed without hiding faults
     */
    void afterWake() throws Exception;

    enum State {
        RUNNING,
        PREPARED
    }

    record PrepareResult(
        boolean allowed,
        String reason,
        int hooksRun,
        int hooksFailed,
        List<String> failedHookIds,
        boolean gcExecuted,
        long gcDurationMs,
        long usedHeapBeforeBytes,
        long usedHeapAfterBytes,
        State state
    ) {
        public PrepareResult {
            failedHookIds = List.copyOf(failedHookIds);
        }
    }

    record ResumeResult(
        int hooksRun,
        int hooksFailed,
        List<String> failedHookIds,
        boolean wasPrepared,
        State state
    ) {
        public ResumeResult {
            failedHookIds = List.copyOf(failedHookIds);
        }
    }

    /**
     * Thread-safe coordinator managing registered {@link HibernationLifecycleSpi} hooks and
     * guarded idle heap compaction.
     */
    final class Registry {

        private static final Logger LOGGER = LoggerFactory.getLogger(HibernationLifecycleSpi.class);
        private static final Registry GLOBAL = new Registry();

        // Guarded consistently by synchronized (this.hooks) on every access path.
        private final Map<String, HibernationLifecycleSpi> hooks = new LinkedHashMap<>();
        private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);
        private final Runnable gcRunner;
        private final LongSupplier usedHeapBytesSupplier;
        private final BooleanSupplier isTickThreadSupplier;

        public Registry() {
            this(System::gc, Registry::currentUsedHeapBytes, Registry::isCurrentThreadTickThread);
        }

        Registry(
            final Runnable gcRunner,
            final LongSupplier usedHeapBytesSupplier,
            final BooleanSupplier isTickThreadSupplier
        ) {
            this.gcRunner = Objects.requireNonNull(gcRunner, "gcRunner");
            this.usedHeapBytesSupplier = Objects.requireNonNull(usedHeapBytesSupplier, "usedHeapBytesSupplier");
            this.isTickThreadSupplier = Objects.requireNonNull(isTickThreadSupplier, "isTickThreadSupplier");
        }

        public static Registry global() {
            return GLOBAL;
        }

        public boolean register(final HibernationLifecycleSpi hook) {
            Objects.requireNonNull(hook, "hook");
            final String id = Objects.requireNonNull(hook.id(), "hook.id()").trim();
            if (id.isEmpty()) {
                throw new IllegalArgumentException("HibernationLifecycleSpi id must not be blank");
            }
            synchronized (this.hooks) {
                if (this.hooks.containsKey(id)) {
                    return false;
                }
                this.hooks.put(id, hook);
                return true;
            }
        }

        public boolean unregister(final String id) {
            if (id == null || id.isBlank()) {
                return false;
            }
            synchronized (this.hooks) {
                return this.hooks.remove(id) != null;
            }
        }

        public List<String> registeredIds() {
            synchronized (this.hooks) {
                return List.copyOf(this.hooks.keySet());
            }
        }

        public State state() {
            return this.state.get();
        }

        public void clearForTests() {
            synchronized (this.hooks) {
                this.hooks.clear();
            }
            this.state.set(State.RUNNING);
        }

        private List<HibernationLifecycleSpi> snapshotHooks() {
            synchronized (this.hooks) {
                return new ArrayList<>(this.hooks.values());
            }
        }

        /**
         * Prepares the JVM for hibernation when idle: verifies zero online players (unless forced),
         * runs all registered {@link #beforeHibernate()} hooks in registration order, and
         * optionally runs heap compaction when off-tick ({@code S-005}).
         */
        public PrepareResult prepare(
            final IntSupplier onlinePlayersSupplier,
            final boolean force,
            final boolean runGc
        ) {
            Objects.requireNonNull(onlinePlayersSupplier, "onlinePlayersSupplier");
            final int onlineBefore = onlinePlayersSupplier.getAsInt();
            final long heapBefore = Math.max(0L, this.usedHeapBytesSupplier.getAsLong());
            if (!force && onlineBefore > 0) {
                return new PrepareResult(
                    false,
                    "players_online=" + onlineBefore,
                    0,
                    0,
                    List.of(),
                    false,
                    0L,
                    heapBefore,
                    heapBefore,
                    this.state.get()
                );
            }

            final List<HibernationLifecycleSpi> snapshot = snapshotHooks();
            int run = 0;
            final List<String> failedIds = new ArrayList<>();
            for (final HibernationLifecycleSpi hook : snapshot) {
                run++;
                try {
                    hook.beforeHibernate();
                } catch (final Exception ex) {
                    failedIds.add(hook.id());
                    LOGGER.warn(
                        "[GoldLeaf-Hibernate S-004] beforeHibernate hook '{}' failed: {}",
                        hook.id(),
                        ex.getMessage(),
                        ex
                    );
                }
            }

            final int onlineAfterHooks = onlinePlayersSupplier.getAsInt();
            if (!force && onlineAfterHooks > 0) {
                LOGGER.warn(
                    "[GoldLeaf-Hibernate S-005] Aborting hibernation prepare because {} player(s) joined concurrently; resuming hooks",
                    onlineAfterHooks
                );
                resumeHooksOnly(new ArrayList<>());
                final long heapNow = Math.max(0L, this.usedHeapBytesSupplier.getAsLong());
                return new PrepareResult(
                    false,
                    "players_joined_during_prepare=" + onlineAfterHooks,
                    run,
                    failedIds.size(),
                    failedIds,
                    false,
                    0L,
                    heapBefore,
                    heapNow,
                    this.state.get()
                );
            }

            boolean gcExecuted = false;
            long gcDurationMs = 0L;
            if (runGc) {
                if (this.isTickThreadSupplier.getAsBoolean()) {
                    LOGGER.warn(
                        "[GoldLeaf-Hibernate S-005] Refusing synchronous GC compaction on a Folia tick thread; invoke from console/RCON"
                    );
                } else {
                    final long startNanos = System.nanoTime();
                    try {
                        this.gcRunner.run();
                        gcExecuted = true;
                        gcDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    } catch (final RuntimeException ex) {
                        LOGGER.warn("[GoldLeaf-Hibernate S-004] Idle GC compaction failed: {}", ex.getMessage(), ex);
                    }
                }
            }

            final long heapAfter = Math.max(0L, this.usedHeapBytesSupplier.getAsLong());
            this.state.set(State.PREPARED);
            final String reason = failedIds.isEmpty() ? "ok" : "hook_failures=" + failedIds.size();
            return new PrepareResult(
                true,
                reason,
                run,
                failedIds.size(),
                failedIds,
                gcExecuted,
                gcDurationMs,
                heapBefore,
                heapAfter,
                State.PREPARED
            );
        }

        /**
         * Resumes all registered hooks in LIFO order after waking from hibernation.
         */
        public ResumeResult resume() {
            final boolean wasPrepared = this.state.getAndSet(State.RUNNING) == State.PREPARED;
            final List<String> failedIds = new ArrayList<>();
            final int run = resumeHooksOnly(failedIds);
            return new ResumeResult(run, failedIds.size(), failedIds, wasPrepared, State.RUNNING);
        }

        private int resumeHooksOnly(final List<String> failedIds) {
            final List<HibernationLifecycleSpi> snapshot = snapshotHooks();
            Collections.reverse(snapshot);
            int run = 0;
            for (final HibernationLifecycleSpi hook : snapshot) {
                run++;
                try {
                    hook.afterWake();
                } catch (final Exception ex) {
                    failedIds.add(hook.id());
                    LOGGER.warn(
                        "[GoldLeaf-Hibernate S-004] afterWake hook '{}' failed: {}",
                        hook.id(),
                        ex.getMessage(),
                        ex
                    );
                }
            }
            return run;
        }

        private static long currentUsedHeapBytes() {
            final Runtime rt = Runtime.getRuntime();
            return Math.max(0L, rt.totalMemory() - rt.freeMemory());
        }

        private static boolean isCurrentThreadTickThread() {
            return ca.spottedleaf.moonrise.common.util.TickThread.isTickThread();
        }
    }
}
