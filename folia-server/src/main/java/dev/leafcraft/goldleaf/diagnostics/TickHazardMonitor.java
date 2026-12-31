package dev.leafcraft.goldleaf.diagnostics;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opt-in {@code O(1)} tick-thread runtime hazard monitor ({@code goldleaf-ADR-007} §1.2).
 *
 * <p>Gated by a single {@code volatile boolean hazardHooksActive} flag ({@code false} by default in
 * production for {@code ~0 ns} idle overhead). When enabled via
 * {@code diagnostics.runtime-hazard-hooks: true} (or {@link #setActive(boolean)} in tests/QA),
 * records exact {@code SYNC_CHUNK_LOAD}, {@code TICK_STALL}, and {@code WRONG_REGION_ACCESS}
 * counts and dispatches non-blocking callbacks to registered {@link TickHazardListener}s. On
 * wrong-region fault slow-paths, captures a strictly bounded in-memory stack snapshot and offers it
 * non-blockingly to a single-threaded daemon worker for off-thread plugin blame attribution
 * ({@code S-005}).</p>
 */
public final class TickHazardMonitor {

    /**
     * Lock-free {@code O(1)} resolver mapping JVM class names to owning archive + {@code CompatTier}.
     */
    @FunctionalInterface
    public interface ClassOwnerResolver {
        @Nullable String describeClassOwner(String className);

        default boolean hasTrackedOwners() {
            return true;
        }
    }

    /**
     * Attributed wrong-region blame emitted on the async diagnostic worker thread.
     */
    public record WrongRegionBlame(
        String callerClass,
        String ownerDescription,
        String reason,
        String context,
        String workerThreadName
    ) {
    }

    private record WrongRegionBlameEvent(
        String reason,
        String context,
        List<String> stackFrames
    ) {
    }

    private record DiagnosticLogEvent(
        String message,
        boolean warnLevel
    ) {
    }

    private static final class RateLimitBucket {
        private final AtomicBoolean firstLogged = new AtomicBoolean(false);
        private final AtomicLong lastLoggedNanos = new AtomicLong(Long.MIN_VALUE);
        private final LongAdder suppressedSinceLastLog = new LongAdder();

        long tryAcquirePermit(final long nowNanos) {
            if (this.firstLogged.compareAndSet(false, true)) {
                this.lastLoggedNanos.set(nowNanos);
                return 0L;
            }
            final long prev = this.lastLoggedNanos.get();
            if (nowNanos - prev < RATE_LIMIT_WINDOW_NANOS) {
                this.suppressedSinceLastLog.increment();
                return -1L;
            }
            if (this.lastLoggedNanos.compareAndSet(prev, nowNanos)) {
                return this.suppressedSinceLastLog.sumThenReset();
            }
            this.suppressedSinceLastLog.increment();
            return -1L;
        }

        void reset() {
            this.firstLogged.set(false);
            this.lastLoggedNanos.set(Long.MIN_VALUE);
            this.suppressedSinceLastLog.reset();
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(TickHazardMonitor.class);
    private static final StackWalker CALLER_WALKER = StackWalker.getInstance();
    private static final int MAX_BLAME_STACK_FRAMES = 16;
    private static final int BLAME_QUEUE_CAPACITY = 64;
    private static final int MAX_RATE_LIMIT_KEYS = 128;
    private static final long RATE_LIMIT_WINDOW_NANOS = 60_000_000_000L;
    private static final ArrayBlockingQueue<WrongRegionBlameEvent> BLAME_QUEUE =
        new ArrayBlockingQueue<>(BLAME_QUEUE_CAPACITY);
    private static final AtomicBoolean BLAME_WORKER_STARTED = new AtomicBoolean(false);
    private static final ArrayBlockingQueue<String> HAZARD_LOG_QUEUE =
        new ArrayBlockingQueue<>(BLAME_QUEUE_CAPACITY);
    private static final AtomicBoolean HAZARD_LOG_WORKER_STARTED = new AtomicBoolean(false);
    private static final ArrayBlockingQueue<DiagnosticLogEvent> DIAGNOSTIC_LOG_QUEUE =
        new ArrayBlockingQueue<>(BLAME_QUEUE_CAPACITY);
    private static final AtomicBoolean DIAGNOSTIC_LOG_WORKER_STARTED = new AtomicBoolean(false);
    private static final ConcurrentHashMap<String, RateLimitBucket> RATE_LIMIT_BUCKETS =
        new ConcurrentHashMap<>();
    private static final RateLimitBucket OVERFLOW_RATE_LIMIT_BUCKET = new RateLimitBucket();

    private static final CopyOnWriteArrayList<TickHazardListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final LongAdder SYNC_CHUNK_LOADS = new LongAdder();
    private static final LongAdder TICK_STALLS = new LongAdder();
    private static final LongAdder WRONG_REGION_ACCESSES = new LongAdder();
    private static final LongAdder COMPAT_DEADLOCK_WOUNDS = new LongAdder();
    private static final LongAdder COMPAT_BLOCKING_CALLS = new LongAdder();
    private static final LongAdder LOCALITY_IMPLICIT_READS = new LongAdder();
    private static final LongAdder LOCALITY_AUTO_ROUTED_MUTATIONS = new LongAdder();

    private static volatile boolean hazardHooksActive = false;
    private static volatile @Nullable ClassOwnerResolver classOwnerResolver;
    private static volatile @Nullable Consumer<WrongRegionBlame> blameObserverForTest;
    private static volatile @Nullable Consumer<String> hazardLogObserverForTest;
    private static volatile @Nullable Consumer<String> diagnosticLogObserverForTest;

    private TickHazardMonitor() {
    }

    /**
     * Registers the lock-free owner resolver used by the async wrong-region blame worker.
     */
    public static void setClassOwnerResolver(final @Nullable ClassOwnerResolver resolver) {
        classOwnerResolver = resolver;
    }

    public static @Nullable ClassOwnerResolver classOwnerResolver() {
        return classOwnerResolver;
    }

    static void setBlameObserverForTest(final @Nullable Consumer<WrongRegionBlame> observer) {
        blameObserverForTest = observer;
    }

    static void setHazardLogObserverForTest(final @Nullable Consumer<String> observer) {
        hazardLogObserverForTest = observer;
    }

    static void setDiagnosticLogObserverForTest(final @Nullable Consumer<String> observer) {
        diagnosticLogObserverForTest = observer;
    }

    /**
     * Synchronizes {@code hazardHooksActive} with {@link GoldLeafConfig.Diagnostics#runtimeHazardHooks}.
     */
    public static void refreshFromConfig() {
        hazardHooksActive = GoldLeafConfig.get().diagnostics.runtimeHazardHooks;
    }

    /**
     * Fast-path idle guard (~1 ns predicted branch when idle).
     */
    public static boolean isActive() {
        return hazardHooksActive;
    }

    public static void setActive(final boolean active) {
        hazardHooksActive = active;
    }

    public static void registerListener(final TickHazardListener listener) {
        Objects.requireNonNull(listener, "listener");
        LISTENERS.addIfAbsent(listener);
    }

    public static boolean unregisterListener(final TickHazardListener listener) {
        return listener != null && LISTENERS.remove(listener);
    }

    public static void clearListeners() {
        LISTENERS.clear();
    }

    public static boolean hasActiveListeners() {
        return !LISTENERS.isEmpty();
    }

    public static long syncChunkLoadCount() {
        return SYNC_CHUNK_LOADS.sum();
    }

    public static long tickStallCount() {
        return TICK_STALLS.sum();
    }

    public static long wrongRegionAccessCount() {
        return WRONG_REGION_ACCESSES.sum();
    }

    public static long compatDeadlockWoundCount() {
        return COMPAT_DEADLOCK_WOUNDS.sum();
    }

    public static long compatBlockingCallCount() {
        return COMPAT_BLOCKING_CALLS.sum();
    }

    public static long localityImplicitReadCount() {
        return LOCALITY_IMPLICIT_READS.sum();
    }

    public static long localityAutoRoutedMutationCount() {
        return LOCALITY_AUTO_ROUTED_MUTATIONS.sum();
    }

    public static void resetCounters() {
        SYNC_CHUNK_LOADS.reset();
        TICK_STALLS.reset();
        WRONG_REGION_ACCESSES.reset();
        COMPAT_DEADLOCK_WOUNDS.reset();
        COMPAT_BLOCKING_CALLS.reset();
        LOCALITY_IMPLICIT_READS.reset();
        LOCALITY_AUTO_ROUTED_MUTATIONS.reset();
        RATE_LIMIT_BUCKETS.clear();
        OVERFLOW_RATE_LIMIT_BUCKET.reset();
    }

    /**
     * Formats the exact runtime hazard counter summary for startup/shutdown audit logs.
     */
    public static String formatSummaryLine() {
        return "[GoldLeaf-Hazard-Summary] active=" + hazardHooksActive
            + " syncChunkLoads=" + syncChunkLoadCount()
            + " tickStalls=" + tickStallCount()
            + " wrongRegionAccesses=" + wrongRegionAccessCount()
            + " compatDeadlockWounds=" + compatDeadlockWoundCount()
            + " compatBlockingCalls=" + compatBlockingCallCount()
            + " localityImplicitReads=" + localityImplicitReadCount()
            + " localityAutoRoutedMutations=" + localityAutoRoutedMutationCount();
    }

    /**
     * Emits {@link #formatSummaryLine()} at INFO level when runtime hazard hooks are enabled.
     */
    public static void logSummaryIfActive() {
        if (!hazardHooksActive) {
            return;
        }
        LOGGER.info("{}", formatSummaryLine());
    }

    public static void recordCompatDeadlockWound(
        final long woundedChainId,
        final long winnerChainId,
        final String context
    ) {
        COMPAT_DEADLOCK_WOUNDS.increment();
        if (hazardHooksActive) {
            LOGGER.warn(
                "COMPAT_DEADLOCK_WOUND: chain {} wounded by older chain {} ({})",
                woundedChainId,
                winnerChainId,
                context
            );
        }
    }

    public static void recordCompatBlockingCall(final String apiName, final @Nullable String callerClass) {
        COMPAT_BLOCKING_CALLS.increment();
        if (!hazardHooksActive) {
            return;
        }
        final long suppressed = tryAcquireRateLimitPermit("COMPAT_BLOCKING_CALL", apiName);
        if (suppressed < 0L) {
            return;
        }
        final String resolved = callerClass != null ? callerClass : resolveExternalCallerClass();
        final String suffix = suppressed > 0L ? " (suppressed=" + suppressed + ")" : "";
        enqueueDiagnosticLog(
            "COMPAT_BLOCKING_CALL: " + apiName + " invoked on tick thread by " + resolved + suffix,
            true
        );
    }

    public static void recordLocalityImplicitRead(final String apiName, final @Nullable String callerClass) {
        LOCALITY_IMPLICIT_READS.increment();
        if (!hazardHooksActive) {
            return;
        }
        final long suppressed = tryAcquireRateLimitPermit("LOCALITY_IMPLICIT_READ", apiName);
        if (suppressed < 0L) {
            return;
        }
        final String resolved = callerClass != null ? callerClass : resolveExternalCallerClass();
        final String suffix = suppressed > 0L ? " (suppressed=" + suppressed + ")" : "";
        enqueueDiagnosticLog(
            "LOCALITY_IMPLICIT_READ: " + apiName + " called off-region by " + resolved + suffix,
            false
        );
    }

    public static void recordLocalityAutoRoutedMutation(final String apiName, final @Nullable String callerClass) {
        LOCALITY_AUTO_ROUTED_MUTATIONS.increment();
        if (!hazardHooksActive) {
            return;
        }
        final long suppressed = tryAcquireRateLimitPermit("LOCALITY_AUTO_ROUTED_MUTATION", apiName);
        if (suppressed < 0L) {
            return;
        }
        final String resolved = callerClass != null ? callerClass : resolveExternalCallerClass();
        final String suffix = suppressed > 0L ? " (suppressed=" + suppressed + ")" : "";
        enqueueDiagnosticLog(
            "LOCALITY_AUTO_ROUTED_MUTATION: " + apiName + " called off-region by " + resolved + suffix,
            false
        );
    }

    private static long tryAcquireRateLimitPermit(final String kind, final @Nullable String apiName) {
        final String key = kind + ":" + (apiName != null ? apiName : "unknown");
        RateLimitBucket bucket = RATE_LIMIT_BUCKETS.get(key);
        if (bucket == null) {
            if (RATE_LIMIT_BUCKETS.size() >= MAX_RATE_LIMIT_KEYS) {
                bucket = OVERFLOW_RATE_LIMIT_BUCKET;
            } else {
                final RateLimitBucket candidate = new RateLimitBucket();
                final RateLimitBucket existing = RATE_LIMIT_BUCKETS.putIfAbsent(key, candidate);
                bucket = existing != null ? existing : candidate;
                if (existing == null && RATE_LIMIT_BUCKETS.size() > MAX_RATE_LIMIT_KEYS) {
                    RATE_LIMIT_BUCKETS.remove(key, candidate);
                    bucket = OVERFLOW_RATE_LIMIT_BUCKET;
                }
            }
        }
        return bucket.tryAcquirePermit(System.nanoTime());
    }

    public static void recordSyncChunkLoad(
        final String worldName,
        final int chunkX,
        final int chunkZ,
        final @Nullable String callerClass
    ) {
        if (!hazardHooksActive) {
            return;
        }
        SYNC_CHUNK_LOADS.increment();
        final String resolvedCaller = callerClass != null ? callerClass : resolveExternalCallerClass();
        final String resolvedSite = callerClass == null ? resolveSyncChunkLoadSite() : null;
        enqueueHazardLog(
            "[GoldLeaf-Hazard] SYNC_CHUNK_LOAD world=" + worldName
                + " chunk=(" + chunkX + "," + chunkZ + ")"
                + " caller=" + (resolvedCaller != null ? resolvedCaller : "unknown")
                + (resolvedSite != null ? " site=" + resolvedSite : "")
        );
        if (LISTENERS.isEmpty()) {
            return;
        }
        for (final TickHazardListener listener : LISTENERS) {
            try {
                listener.onSyncChunkLoad(worldName, chunkX, chunkZ, resolvedCaller);
            } catch (final Throwable t) {
                quarantineListener(listener, t);
            }
        }
    }

    static @Nullable String resolveExternalCallerClass() {
        return CALLER_WALKER.walk(frames -> frames
            .map(StackWalker.StackFrame::getClassName)
            .filter(TickHazardMonitor::isExternalCallerFrame)
            .findFirst()
            .orElse(null));
    }

    static @Nullable String resolveSyncChunkLoadSite() {
        return CALLER_WALKER.walk(frames -> frames
            .filter(frame -> isSyncChunkLoadSiteFrame(frame.getClassName()))
            .findFirst()
            .map(frame -> frame.getClassName() + "#" + frame.getMethodName() + ":" + frame.getLineNumber())
            .orElse(null));
    }

    private static boolean isSyncChunkLoadSiteFrame(final String name) {
        return !name.startsWith("dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor")
            && !name.startsWith("dev.leafcraft.goldleaf.diagnostics.DiagnosticsBootstrapRegistrar")
            && !name.startsWith("io.papermc.paper.spi.PaperDiagnosticsSpi")
            && !name.equals("net.minecraft.server.level.ServerChunkCache")
            && !name.equals("net.minecraft.server.level.ServerLevel")
            && !name.equals("net.minecraft.world.level.Level")
            && !name.startsWith("java.");
    }

    static boolean isExternalCallerFrame(final String name) {
        return !name.startsWith("dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor")
            && !name.startsWith("dev.leafcraft.goldleaf.diagnostics.DiagnosticsBootstrapRegistrar")
            && !name.startsWith("dev.leafcraft.goldleaf.compat.EngineManagedLocalityRouter")
            && !name.startsWith("io.papermc.paper.spi.PaperDiagnosticsSpi")
            && !name.startsWith("io.papermc.paper.spi.PaperCompatLocalitySpi")
            && !name.startsWith("net.minecraft.")
            && !name.startsWith("ca.spottedleaf.")
            && !name.startsWith("org.bukkit.craftbukkit.")
            && !name.startsWith("java.");
    }

    public static void recordTickIfStalled(
        final long regionId,
        final long durationNanos,
        final String tickPhase
    ) {
        if (!hazardHooksActive) {
            return;
        }
        final long thresholdNanos = TimeUnit.MILLISECONDS.toNanos(
            GoldLeafConfig.get().diagnostics.runtimeHazardStallThresholdMs
        );
        if (durationNanos < thresholdNanos) {
            return;
        }
        TICK_STALLS.increment();
        enqueueHazardLog(
            "[GoldLeaf-Hazard] TICK_STALL region=" + regionId
                + " durationMs=" + String.format(java.util.Locale.ROOT, "%.2f", durationNanos / 1_000_000.0D)
                + " phase=" + tickPhase
        );
        for (final TickHazardListener listener : LISTENERS) {
            try {
                listener.onTickStall(regionId, durationNanos, tickPhase);
            } catch (final Throwable t) {
                quarantineListener(listener, t);
            }
        }
    }

    public static void recordWrongRegionAccess(final String reason, final String context) {
        enqueueWrongRegionBlame(reason, context);
        if (!hazardHooksActive) {
            return;
        }
        WRONG_REGION_ACCESSES.increment();
        enqueueHazardLog("[GoldLeaf-Hazard] WRONG_REGION_ACCESS reason=" + reason + " context=" + context);
        for (final TickHazardListener listener : LISTENERS) {
            try {
                listener.onWrongRegionAccess(reason, context);
            } catch (final Throwable t) {
                quarantineListener(listener, t);
            }
        }
    }

    private static void enqueueWrongRegionBlame(final String reason, final String context) {
        final ClassOwnerResolver resolver = classOwnerResolver;
        if (resolver == null || !resolver.hasTrackedOwners() || BLAME_QUEUE.remainingCapacity() == 0) {
            return;
        }
        final List<String> snapshot = CALLER_WALKER.walk(frames -> frames
            .limit(MAX_BLAME_STACK_FRAMES)
            .map(StackWalker.StackFrame::getClassName)
            .toList());
        if (BLAME_QUEUE.offer(new WrongRegionBlameEvent(reason, context, snapshot))) {
            ensureBlameWorkerStarted();
        }
    }

    private static void ensureBlameWorkerStarted() {
        if (!BLAME_WORKER_STARTED.compareAndSet(false, true)) {
            return;
        }
        final Thread worker = new Thread(TickHazardMonitor::runBlameWorkerLoop, "GoldLeaf-WrongRegion-BlameWorker");
        worker.setDaemon(true);
        worker.start();
    }

    private static void runBlameWorkerLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            final WrongRegionBlameEvent event;
            try {
                event = BLAME_QUEUE.take();
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                processBlameEvent(event);
            } catch (final Throwable t) {
                LOGGER.warn("GoldLeaf wrong-region blame worker fault while attributing event", t);
            }
        }
    }

    private static void processBlameEvent(final WrongRegionBlameEvent event) {
        final ClassOwnerResolver resolver = classOwnerResolver;
        if (resolver == null) {
            return;
        }
        for (final String frame : event.stackFrames()) {
            if (!isExternalCallerFrame(frame)) {
                continue;
            }
            final String owner = resolver.describeClassOwner(frame);
            if (owner != null) {
                LOGGER.warn(
                    "WRONG_REGION_ACCESS attributed to {} (caller={}, reason={}, context={})",
                    owner,
                    frame,
                    event.reason(),
                    event.context()
                );
                final Consumer<WrongRegionBlame> observer = blameObserverForTest;
                if (observer != null) {
                    observer.accept(new WrongRegionBlame(
                        frame,
                        owner,
                        event.reason(),
                        event.context(),
                        Thread.currentThread().getName()
                    ));
                }
                return;
            }
        }
    }

    private static void enqueueHazardLog(final String message) {
        if (HAZARD_LOG_QUEUE.offer(message)) {
            ensureHazardLogWorkerStarted();
        }
    }

    private static void ensureHazardLogWorkerStarted() {
        if (!HAZARD_LOG_WORKER_STARTED.compareAndSet(false, true)) {
            return;
        }
        final Thread worker = new Thread(TickHazardMonitor::runHazardLogWorkerLoop, "GoldLeaf-TickHazard-LogWorker");
        worker.setDaemon(true);
        worker.start();
    }

    private static void runHazardLogWorkerLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            final String message;
            try {
                message = HAZARD_LOG_QUEUE.take();
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                LOGGER.warn("{}", message);
                final Consumer<String> observer = hazardLogObserverForTest;
                if (observer != null) {
                    observer.accept(message);
                }
            } catch (final Throwable t) {
                LOGGER.warn("GoldLeaf tick-hazard log worker fault while emitting hazard event", t);
            }
        }
    }

    private static void enqueueDiagnosticLog(final String message, final boolean warnLevel) {
        if (DIAGNOSTIC_LOG_QUEUE.offer(new DiagnosticLogEvent(message, warnLevel))) {
            ensureDiagnosticLogWorkerStarted();
        }
    }

    private static void ensureDiagnosticLogWorkerStarted() {
        if (!DIAGNOSTIC_LOG_WORKER_STARTED.compareAndSet(false, true)) {
            return;
        }
        final Thread worker = new Thread(
            TickHazardMonitor::runDiagnosticLogWorkerLoop,
            "GoldLeaf-TickDiagnostic-LogWorker"
        );
        worker.setDaemon(true);
        worker.start();
    }

    private static void runDiagnosticLogWorkerLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            final DiagnosticLogEvent event;
            try {
                event = DIAGNOSTIC_LOG_QUEUE.take();
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                if (event.warnLevel()) {
                    LOGGER.warn("{}", event.message());
                } else {
                    LOGGER.info("{}", event.message());
                }
                final Consumer<String> observer = diagnosticLogObserverForTest;
                if (observer != null) {
                    observer.accept(event.message());
                }
            } catch (final Throwable t) {
                LOGGER.warn("GoldLeaf tick-diagnostic log worker fault while emitting throttled event", t);
            }
        }
    }

    private static void quarantineListener(final TickHazardListener listener, final Throwable t) {
        LOGGER.warn(
            "Quarantining faulty GoldLeaf TickHazardListener {} after exception",
            listener.getClass().getName(),
            t
        );
        LISTENERS.remove(listener);
    }
}
