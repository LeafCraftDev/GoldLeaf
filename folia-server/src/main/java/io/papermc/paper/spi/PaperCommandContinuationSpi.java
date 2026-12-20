package io.papermc.paper.spi;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate SPI for region-safe vanilla command continuations, multi-region
 * tick-rate control, and off-tick debug trace flushing ({@code goldleaf-ADR-060},
 * {@code REQ-GL-COMPAT-009..012}, {@code S-002}, {@code S-004}, {@code S-005}, {@code F-001..F-003}).
 *
 * <p>Keeps Layer 1 Minecraft patches free of {@code dev.leafcraft.goldleaf.*} imports
 * ({@code REQ-GL-ARCH-002}). All cross-region command continuations execute strictly without
 * blocking tick threads or acquiring cross-region locks.</p>
 *
 * @governedBy goldleaf-ADR-060, goldleaf-ADR-044, goldleaf-ADR-002
 * @trace REQ-GL-COMPAT-009, REQ-GL-COMPAT-010, REQ-GL-COMPAT-011, REQ-GL-COMPAT-012
 */
public final class PaperCommandContinuationSpi {

    /** Hard cap on cross-region hops per top-level command/function chain (prevents ping-pong loops). */
    public static final int MAX_CROSS_REGION_HOPS = 64;

    /** Fixed causal holdback timeout (5 ticks, aligned with {@code CausalTicketOrderingQueue}). */
    public static final long CONTINUATION_HOLDBACK_MS = 250L;

    /** Per-tick continuation drain budget per region/global thread ({@code F-002}, {@code REQ-GL-SCHED-001}). */
    public static final long CONTINUATION_DRAIN_BUDGET_NANOS = 500_000L;

    /** Max concurrent async chunk probes during {@code /spreadplayers} ({@code S-005}). */
    public static final int MAX_CONCURRENT_SPREAD_PROBES = 16;

    /** Hard cap on total async terrain probes per {@code /spreadplayers} invocation. */
    public static final int MAX_SPREAD_PROBES = 256;

    /** Bounded line count for off-tick {@code /debug function} trace capture ({@code S-002}, {@code S-005}). */
    public static final int MAX_TRACE_LINES = 250_000;

    /** Default 20 TPS tick interval in nanoseconds. */
    public static final long DEFAULT_NANOS_PER_TICK = 50_000_000L;

    /**
     * Canonical deterministic Folia region coordinate key used for cross-region grouping and
     * deterministic selector ordering ({@code COMPAT-06}).
     *
     * @param worldName world identifier name
     * @param sectionX  regionizer section X coordinate
     * @param sectionZ  regionizer section Z coordinate
     */
    public record RegionKey(String worldName, int sectionX, int sectionZ) implements Comparable<RegionKey> {
        public RegionKey {
            Objects.requireNonNull(worldName, "worldName");
        }

        @Override
        public int compareTo(final RegionKey other) {
            final int worldCmp = this.worldName.compareTo(other.worldName);
            if (worldCmp != 0) {
                return worldCmp;
            }
            final int xCmp = Integer.compare(this.sectionX, other.sectionX);
            if (xCmp != 0) {
                return xCmp;
            }
            return Integer.compare(this.sectionZ, other.sectionZ);
        }
    }

    /**
     * Immutable volatile snapshot published exclusively by the Global Region Thread for lock-free
     * multi-region {@code /tick} rate, freeze, step, and sprint coordination.
     *
     * @param rate         target ticks per second in {@code [1.0, 10000.0]}
     * @param nanosPerTick target nanoseconds per tick
     * @param frozen       whether simulation ticking is currently frozen
     * @param stepEpoch    monotonic step request epoch
     * @param stepTicks    number of stepped ticks authorized for {@code stepEpoch}
     * @param sprinting    whether sprint mode is currently active
     * @param sprintEpoch  monotonic sprint request epoch
     * @param sprintTicks  number of sprint ticks authorized for {@code sprintEpoch}
     */
    public record TickRateSnapshot(
        float rate,
        long nanosPerTick,
        boolean frozen,
        long stepEpoch,
        int stepTicks,
        boolean sprinting,
        long sprintEpoch,
        int sprintTicks
    ) {
        public static final TickRateSnapshot DEFAULT = new TickRateSnapshot(
            20.0f,
            DEFAULT_NANOS_PER_TICK,
            false,
            0L,
            0,
            false,
            0L,
            0
        );

        public TickRateSnapshot {
            if (!Float.isFinite(rate) || rate < 1.0f || rate > 10_000.0f) {
                throw new IllegalArgumentException("Tick rate out of range [1.0, 10000.0]: " + rate);
            }
            if (nanosPerTick <= 0L) {
                throw new IllegalArgumentException("nanosPerTick must be > 0: " + nanosPerTick);
            }
            if (stepTicks < 0 || sprintTicks < 0) {
                throw new IllegalArgumentException("stepTicks and sprintTicks must be >= 0");
            }
        }
    }

    /**
     * Immutable lock-free waypoint snapshot published on the waypoint transmitter's owning region
     * so locator-bar reconciliation never reads foreign-region {@code Entity} fields ({@code F-001}).
     *
     * @param entityId     unique entity identifier of the transmitter
     * @param x            world X coordinate
     * @param y            world Y coordinate
     * @param z            world Z coordinate
     * @param transmitting whether the entity is actively transmitting
     * @param teamName     optional scoreboard team name
     * @param icon         optional waypoint icon metadata
     */
    public record WaypointSnapshot(
        UUID entityId,
        double x,
        double y,
        double z,
        boolean transmitting,
        @Nullable String teamName,
        @Nullable Object icon
    ) {
        public WaypointSnapshot {
            Objects.requireNonNull(entityId, "entityId");
        }
    }

    /**
     * Outcome returned by a command-block or function invocation indicating whether it finished
     * inline on the calling region or suspended on an async cross-region continuation.
     *
     * @param suspended   whether execution suspended onto an async continuation
     * @param succeeded   whether inline execution succeeded
     * @param returnValue integer command return value when completed inline
     */
    public record ContinuationResult(boolean suspended, boolean succeeded, int returnValue) {
        public static ContinuationResult completed(final boolean succeeded, final int returnValue) {
            return new ContinuationResult(false, succeeded, returnValue);
        }

        public static ContinuationResult suspendedResult() {
            return new ContinuationResult(true, false, 0);
        }
    }

    public interface Provider {
        long nextChainId();

        boolean tryAcquireTickFunctionRoot(String functionId);

        void releaseTickFunctionRoot(String functionId);

        boolean recordCrossRegionHop(long chainId, int hopNumber);

        void clearChainHopCounter(long chainId);

        void enqueueCausalContinuation(
            long chainId,
            long chainSeq,
            long causalParentSeq,
            String affinityKey,
            Runnable resumeAction,
            @Nullable Runnable onFailClosed
        );

        void markCausalContinuationCompleted(long chainId, long chainSeq);

        void failCausalChain(long chainId);

        int drainContinuations(long budgetNanos);

        int sweepExpiredContinuations();

        TickRateSnapshot currentTickRateSnapshot();

        void publishTickRateSnapshot(TickRateSnapshot snapshot);

        boolean shouldRegionRunSimulationTick(long regionId, TickRateSnapshot snapshot);

        boolean shouldRegionSprint(long regionId, TickRateSnapshot snapshot);

        void clearRegionTickRateState(long regionId);

        void flushDebugTraceAsync(
            Path outputFile,
            List<String> lines,
            Runnable onComplete,
            Consumer<Throwable> onError
        );
    }

    private static volatile @Nullable Provider provider;

    private PaperCommandContinuationSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
    }

    public static long nextChainId() {
        final Provider p = provider;
        return p != null ? p.nextChainId() : 0L;
    }

    public static boolean tryAcquireTickFunctionRoot(final String functionId) {
        final Provider p = provider;
        return p == null || p.tryAcquireTickFunctionRoot(functionId);
    }

    public static void releaseTickFunctionRoot(final String functionId) {
        final Provider p = provider;
        if (p != null) {
            p.releaseTickFunctionRoot(functionId);
        }
    }

    public static boolean recordCrossRegionHop(final long chainId, final int hopNumber) {
        final Provider p = provider;
        if (p != null) {
            return p.recordCrossRegionHop(chainId, hopNumber);
        }
        return hopNumber >= 0 && hopNumber <= MAX_CROSS_REGION_HOPS;
    }

    public static void clearChainHopCounter(final long chainId) {
        final Provider p = provider;
        if (p != null) {
            p.clearChainHopCounter(chainId);
        }
    }

    public static void enqueueCausalContinuation(
        final long chainId,
        final long chainSeq,
        final long causalParentSeq,
        final String affinityKey,
        final Runnable resumeAction,
        final @Nullable Runnable onFailClosed
    ) {
        final Provider p = provider;
        if (p != null) {
            p.enqueueCausalContinuation(chainId, chainSeq, causalParentSeq, affinityKey, resumeAction, onFailClosed);
        } else {
            resumeAction.run();
        }
    }

    public static void markCausalContinuationCompleted(final long chainId, final long chainSeq) {
        final Provider p = provider;
        if (p != null) {
            p.markCausalContinuationCompleted(chainId, chainSeq);
        }
    }

    public static void failCausalChain(final long chainId) {
        final Provider p = provider;
        if (p != null) {
            p.failCausalChain(chainId);
        }
    }

    public static int drainContinuations(final long budgetNanos) {
        final Provider p = provider;
        return p != null ? p.drainContinuations(budgetNanos) : 0;
    }

    public static int sweepExpiredContinuations() {
        final Provider p = provider;
        return p != null ? p.sweepExpiredContinuations() : 0;
    }

    public static TickRateSnapshot currentTickRateSnapshot() {
        final Provider p = provider;
        return p != null ? p.currentTickRateSnapshot() : TickRateSnapshot.DEFAULT;
    }

    public static long currentNanosPerTick() {
        final Provider p = provider;
        return p != null ? p.currentTickRateSnapshot().nanosPerTick() : DEFAULT_NANOS_PER_TICK;
    }

    public static void publishTickRateSnapshot(final TickRateSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        final Provider p = provider;
        if (p != null) {
            p.publishTickRateSnapshot(snapshot);
        }
    }

    public static boolean shouldRegionRunSimulationTick(final long regionId) {
        final Provider p = provider;
        if (p == null) {
            return true;
        }
        final TickRateSnapshot snapshot = p.currentTickRateSnapshot();
        if (!snapshot.frozen()) {
            return true;
        }
        return p.shouldRegionRunSimulationTick(regionId, snapshot);
    }

    public static boolean shouldRegionSprint(final long regionId) {
        final Provider p = provider;
        if (p == null) {
            return false;
        }
        final TickRateSnapshot snapshot = p.currentTickRateSnapshot();
        if (!snapshot.sprinting()) {
            return false;
        }
        return p.shouldRegionSprint(regionId, snapshot);
    }

    public static void clearRegionTickRateState(final long regionId) {
        final Provider p = provider;
        if (p != null) {
            p.clearRegionTickRateState(regionId);
        }
    }

    public static void flushDebugTraceAsync(
        final Path outputFile,
        final List<String> lines,
        final Runnable onComplete,
        final Consumer<Throwable> onError
    ) {
        final Provider p = provider;
        if (p != null) {
            p.flushDebugTraceAsync(outputFile, lines, onComplete, onError);
        } else {
            onError.accept(new IllegalStateException("PaperCommandContinuationSpi provider not registered"));
        }
    }
}
