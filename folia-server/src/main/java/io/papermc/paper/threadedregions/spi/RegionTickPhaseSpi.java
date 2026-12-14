package io.papermc.paper.threadedregions.spi;

import com.mojang.logging.LogUtils;
import io.papermc.paper.spi.PaperTelemetrySpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Layer 1 ordered 6-phase per-region tick hook bus replacing scattered feature-patch injections in
 * {@code ServerLevel#tick} and {@code TickRegions#tickRegion} ({@code goldleaf-ADR-046},
 * {@code REGION-03}, {@code REGION-07}).
 *
 * <p>Listeners register with explicit {@code (phase, priority, name, critical, listener)} tuples
 * during bootstrap and are compiled into immutable, priority-sorted arrays iterated by indexed
 * {@code for} loop (zero per-tick iterator allocation, zero {@code ConcurrentModificationException}).
 * Exceptions thrown by non-critical telemetry/diagnostic listeners are logged via SLF4J
 * {@code warn} with full stack trace ({@code S-004}) without aborting the tick; critical
 * listeners propagate cleanly while cleanup phases ({@link Phase#ON_POST_ENTITY_TICK},
 * {@link Phase#ON_TICK_END}) execute every remaining listener before rethrowing so no off-heap
 * handles or epochs leak ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-019, ADR-115
 * @trace REGION-03, REGION-07, F-001, S-002, S-004
 */
public final class RegionTickPhaseSpi {

    private static final Logger LOGGER = LogUtils.getClassLogger();

    /**
     * Six explicit, deterministic per-region tick phase boundaries preserving upstream vanilla
     * tick ordering ({@code REGION-03}, {@code goldleaf-ADR-019}).
     */
    public enum Phase {
        /** Before world-border/weather/time advance. */
        ON_TICK_START,
        /** Immediately before {@code ServerChunkCache#tick} (chunk ticking &amp; natural spawning). */
        ON_PRE_SPAWNING,
        /** Immediately before the entity tick loop ({@code forEachTickingEntity}). */
        ON_PRE_ENTITY_TICK,
        /** Immediately after the entity tick loop inside its {@code finally} boundary. */
        ON_POST_ENTITY_TICK,
        /** After chunk/entity/block-entity broadcast work, prior to final region tick teardown. */
        ON_POST_BROADCAST,
        /** Final {@code finally} boundary of {@code ServerLevel#tick}, guaranteed even on fault. */
        ON_TICK_END
    }

    private static final int PHASE_COUNT = Phase.values().length;

    private record Entry(
        Phase phase,
        int priority,
        int sequence,
        String name,
        boolean critical,
        RegionTickPhaseListener listener
    ) {
    }

    private static final class CompiledPhase {
        static final CompiledPhase EMPTY = new CompiledPhase(
            new RegionTickPhaseListener[0],
            new boolean[0],
            new String[0]
        );

        final RegionTickPhaseListener[] listeners;
        final boolean[] critical;
        final String[] names;

        CompiledPhase(
            final RegionTickPhaseListener[] listeners,
            final boolean[] critical,
            final String[] names
        ) {
            this.listeners = listeners;
            this.critical = critical;
            this.names = names;
        }
    }

    /**
     * Instantiable phase-bus backing both {@link #global()} and isolated unit-test buses.
     */
    public static final class Bus {

        private final Object lock = new Object();
        @SuppressWarnings("unchecked")
        private final List<Entry>[] registrations = new List[PHASE_COUNT];
        private final CompiledPhase[] compiled = new CompiledPhase[PHASE_COUNT];
        private int nextSequence;
        private volatile boolean frozen;

        Bus(final boolean installDefaultLayer1Listeners) {
            for (int i = 0; i < PHASE_COUNT; i++) {
                this.registrations[i] = new ArrayList<>();
                this.compiled[i] = CompiledPhase.EMPTY;
            }
            if (installDefaultLayer1Listeners) {
                this.installLayer1Defaults();
            }
        }

        private void installLayer1Defaults() {
            this.register(
                Phase.ON_PRE_ENTITY_TICK,
                100,
                "paper:mid_tick_read_drain_pre",
                true,
                (level, region, worldData, startNanos) -> {
                    final MidTickReadDrain drain = PaperRegionLocals.MID_TICK_READ_DRAIN.get(worldData);
                    if (!drain.isEmpty()) {
                        drain.drain();
                    }
                }
            );
            this.register(
                Phase.ON_POST_ENTITY_TICK,
                500,
                "paper:mid_tick_read_drain_post",
                true,
                (level, region, worldData, startNanos) -> {
                    final MidTickReadDrain drain = PaperRegionLocals.MID_TICK_READ_DRAIN.get(worldData);
                    if (!drain.isEmpty()) {
                        drain.drain();
                    }
                }
            );
            this.register(
                Phase.ON_POST_BROADCAST,
                100,
                "paper:dirty_voxel_halo_flush",
                true,
                (level, region, worldData, startNanos) -> {
                    if (region != null) {
                        worldData.flushDirtyVoxelHalo(region.id);
                    }
                }
            );
            this.register(
                Phase.ON_TICK_END,
                100,
                "paper:residency_tick_end_flush",
                true,
                (level, region, worldData, startNanos) -> worldData.flushResidencyTickEnd()
            );
            this.register(
                Phase.ON_TICK_END,
                900,
                "paper:telemetry_region_tick_end",
                false,
                (level, region, worldData, startNanos) -> {
                    if (region != null) {
                        final long durationNanos = Math.max(0L, System.nanoTime() - startNanos);
                        PaperTelemetrySpi.onRegionTickEnd(
                            region.id,
                            level.dimension().identifier().toString(),
                            durationNanos,
                            worldData.getPlayerCount(),
                            worldData.getChunkCount()
                        );
                    }
                }
            );
        }

        /**
         * Registers a listener for {@code phase} with deterministic ascending {@code priority}.
         *
         * <p>Re-registering an existing {@code name} on the same phase is idempotent (supporting
         * config reload); registering a new listener after {@link #freeze()} fails closed with
         * {@link IllegalStateException} ({@code S-004}).</p>
         *
         * @param phase    tick phase to attach the listener to
         * @param priority ascending deterministic dispatch priority
         * @param name     non-blank unique listener name within {@code phase}
         * @param critical whether exceptions propagate as critical failures
         * @param listener phase listener callback
         * @throws IllegalArgumentException if {@code name} is blank
         * @throws IllegalStateException    if this bus is already frozen for a new listener name
         */
        public void register(
            final Phase phase,
            final int priority,
            final String name,
            final boolean critical,
            final RegionTickPhaseListener listener
        ) {
            Objects.requireNonNull(phase, "phase");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(listener, "listener");
            if (name.isBlank()) {
                throw new IllegalArgumentException("RegionTickPhaseListener name must not be blank");
            }
            synchronized (this.lock) {
                final List<Entry> list = this.registrations[phase.ordinal()];
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).name.equals(name)) {
                        if (this.frozen) {
                            return; // Idempotent on config reload once frozen
                        }
                        list.set(i, new Entry(phase, priority, list.get(i).sequence, name, critical, listener));
                        this.compilePhaseLocked(phase);
                        return;
                    }
                }
                if (this.frozen) {
                    throw new IllegalStateException(
                        "RegionTickPhaseSpi is frozen; cannot register listener '" + name + "' for " + phase
                    );
                }
                list.add(new Entry(phase, priority, this.nextSequence++, name, critical, listener));
                this.compilePhaseLocked(phase);
            }
        }

        public void register(
            final Phase phase,
            final int priority,
            final RegionTickPhaseListener listener
        ) {
            this.register(
                phase,
                priority,
                phase.name() + "#" + priority + "#" + listener.getClass().getName() + "@" + System.identityHashCode(listener),
                true,
                listener
            );
        }

        /**
         * Freezes all six phase arrays into immutable priority-ordered snapshots ({@code REGION-03}).
         */
        public void freeze() {
            synchronized (this.lock) {
                if (this.frozen) {
                    return;
                }
                for (final Phase phase : Phase.values()) {
                    this.compilePhaseLocked(phase);
                }
                this.frozen = true;
            }
        }

        public boolean isFrozen() {
            return this.frozen;
        }

        public int listenerCount(final Phase phase) {
            return this.compiled[phase.ordinal()].listeners.length;
        }

        private void compilePhaseLocked(final Phase phase) {
            final List<Entry> list = this.registrations[phase.ordinal()];
            if (list.isEmpty()) {
                this.compiled[phase.ordinal()] = CompiledPhase.EMPTY;
                return;
            }
            final List<Entry> sorted = new ArrayList<>(list);
            sorted.sort(Comparator.comparingInt(Entry::priority).thenComparingInt(Entry::sequence));
            final int n = sorted.size();
            final RegionTickPhaseListener[] listeners = new RegionTickPhaseListener[n];
            final boolean[] critical = new boolean[n];
            final String[] names = new String[n];
            for (int i = 0; i < n; i++) {
                final Entry e = sorted.get(i);
                listeners[i] = e.listener;
                critical[i] = e.critical;
                names[i] = e.name;
            }
            this.compiled[phase.ordinal()] = new CompiledPhase(listeners, critical, names);
        }

        /**
         * Zero-allocation indexed dispatch of all listeners registered for {@code phase}.
         *
         * @param phase          tick phase being dispatched
         * @param level          owning server level
         * @param region         owning tick region data, or {@code null} in headless tests
         * @param worldData      owning region world data
         * @param tickStartNanos monotonic tick start timestamp in nanoseconds
         */
        public void dispatch(
            final Phase phase,
            final ServerLevel level,
            final TickRegions.@Nullable TickRegionData region,
            final RegionizedWorldData worldData,
            final long tickStartNanos
        ) {
            final CompiledPhase phaseData = this.compiled[phase.ordinal()];
            final RegionTickPhaseListener[] listeners = phaseData.listeners;
            final int len = listeners.length;
            if (len == 0) {
                return;
            }
            final boolean[] critical = phaseData.critical;
            final String[] names = phaseData.names;
            final boolean isCleanupPhase = phase == Phase.ON_POST_ENTITY_TICK || phase == Phase.ON_TICK_END;
            Throwable firstCriticalError = null;
            for (int i = 0; i < len; i++) {
                try {
                    listeners[i].onPhase(level, region, worldData, tickStartNanos);
                } catch (final Throwable t) {
                    if (!critical[i]) {
                        LOGGER.warn("Non-critical RegionTickPhaseListener '{}' failed in {}", names[i], phase, t);
                    } else if (isCleanupPhase) {
                        LOGGER.warn("Critical cleanup RegionTickPhaseListener '{}' failed in {}", names[i], phase, t);
                        if (firstCriticalError == null) {
                            firstCriticalError = t;
                        } else {
                            firstCriticalError.addSuppressed(t);
                        }
                    } else {
                        rethrowUnchecked(t);
                    }
                }
            }
            if (firstCriticalError != null) {
                rethrowUnchecked(firstCriticalError);
            }
        }
    }

    private static final Bus GLOBAL = new Bus(true);

    private RegionTickPhaseSpi() {
    }

    public static Bus global() {
        return GLOBAL;
    }

    public static Bus createIsolatedBusForTest() {
        return new Bus(false);
    }

    public static void register(
        final Phase phase,
        final int priority,
        final String name,
        final boolean critical,
        final RegionTickPhaseListener listener
    ) {
        GLOBAL.register(phase, priority, name, critical, listener);
    }

    public static void register(
        final Phase phase,
        final int priority,
        final RegionTickPhaseListener listener
    ) {
        GLOBAL.register(phase, priority, listener);
    }

    public static void freeze() {
        GLOBAL.freeze();
    }

    public static boolean isFrozen() {
        return GLOBAL.isFrozen();
    }

    public static void dispatch(
        final Phase phase,
        final ServerLevel level,
        final TickRegions.@Nullable TickRegionData region,
        final RegionizedWorldData worldData,
        final long tickStartNanos
    ) {
        GLOBAL.dispatch(phase, level, region, worldData, tickStartNanos);
    }

    private static void rethrowUnchecked(final Throwable t) {
        if (t instanceof RuntimeException rt) {
            throw rt;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new IllegalStateException("RegionTickPhaseSpi critical listener failed", t);
    }
}
