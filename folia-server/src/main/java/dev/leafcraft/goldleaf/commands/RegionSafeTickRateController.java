package dev.leafcraft.goldleaf.commands;

import io.papermc.paper.spi.PaperCommandContinuationSpi.TickRateSnapshot;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lock-free multi-region {@code /tick} rate, freeze, step, and sprint controller
 * ({@code goldleaf-ADR-060}, {@code REQ-GL-COMPAT-010}, {@code S-005}, {@code F-001}).
 *
 * <p>Mutating {@code /tick} commands publish an immutable {@link TickRateSnapshot} exclusively on
 * the Global Region Thread. Individual Folia regions observe the volatile snapshot with zero
 * cross-region locks and maintain local {@code (stepEpoch, remainingStepTicks)} and
 * {@code (sprintEpoch, remainingSprintTicks)} counters so every region executes the exact requested
 * step or sprint count without stop-the-world barriers.</p>
 *
 * @governedBy goldleaf-ADR-060
 * @trace REQ-GL-COMPAT-010
 */
public final class RegionSafeTickRateController {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private static final class RegionLocalEpochState {
        long lastStepEpoch;
        int remainingStepTicks;
        long lastSprintEpoch;
        int remainingSprintTicks;
    }

    private final AtomicReference<TickRateSnapshot> current = new AtomicReference<>(TickRateSnapshot.DEFAULT);
    private final AtomicLong stepEpochCounter = new AtomicLong(0L);
    private final AtomicLong sprintEpochCounter = new AtomicLong(0L);
    private final ConcurrentHashMap<Long, RegionLocalEpochState> regionStates = new ConcurrentHashMap<>();

    public TickRateSnapshot snapshot() {
        return this.current.get();
    }

    public void publish(final TickRateSnapshot snapshot) {
        this.current.set(Objects.requireNonNull(snapshot, "snapshot"));
    }

    public TickRateSnapshot setTickRate(final float rate) {
        final float clamped = Math.max(1.0F, Math.min(10_000.0F, rate));
        final long nanosPerTick = Math.max(1L, (long) ((double) NANOS_PER_SECOND / (double) clamped));
        final TickRateSnapshot prev = this.current.get();
        final TickRateSnapshot next = new TickRateSnapshot(
            clamped,
            nanosPerTick,
            prev.frozen(),
            prev.stepEpoch(),
            prev.stepTicks(),
            prev.sprinting(),
            prev.sprintEpoch(),
            prev.sprintTicks()
        );
        this.current.set(next);
        return next;
    }

    public TickRateSnapshot setFrozen(final boolean frozen) {
        final TickRateSnapshot prev = this.current.get();
        final TickRateSnapshot next = new TickRateSnapshot(
            prev.rate(),
            prev.nanosPerTick(),
            frozen,
            frozen ? this.stepEpochCounter.incrementAndGet() : prev.stepEpoch(),
            0,
            frozen ? false : prev.sprinting(),
            frozen ? this.sprintEpochCounter.incrementAndGet() : prev.sprintEpoch(),
            frozen ? 0 : prev.sprintTicks()
        );
        this.current.set(next);
        return next;
    }

    public boolean requestStep(final int ticks) {
        if (ticks <= 0) {
            return false;
        }
        final TickRateSnapshot prev = this.current.get();
        if (!prev.frozen()) {
            return false;
        }
        final long newStepEpoch = this.stepEpochCounter.incrementAndGet();
        final TickRateSnapshot next = new TickRateSnapshot(
            prev.rate(),
            prev.nanosPerTick(),
            true,
            newStepEpoch,
            ticks,
            false,
            prev.sprintEpoch(),
            0
        );
        this.current.set(next);
        return true;
    }

    public boolean stopStepping() {
        final TickRateSnapshot prev = this.current.get();
        if (!prev.frozen() || prev.stepTicks() <= 0) {
            return false;
        }
        final long newStepEpoch = this.stepEpochCounter.incrementAndGet();
        final TickRateSnapshot next = new TickRateSnapshot(
            prev.rate(),
            prev.nanosPerTick(),
            true,
            newStepEpoch,
            0,
            false,
            prev.sprintEpoch(),
            0
        );
        this.current.set(next);
        return true;
    }

    public boolean requestSprint(final int ticks) {
        if (ticks <= 0) {
            return false;
        }
        final TickRateSnapshot prev = this.current.get();
        final boolean interrupted = prev.sprinting() && prev.sprintTicks() > 0;
        final long newSprintEpoch = this.sprintEpochCounter.incrementAndGet();
        final TickRateSnapshot next = new TickRateSnapshot(
            prev.rate(),
            prev.nanosPerTick(),
            false,
            prev.stepEpoch(),
            0,
            true,
            newSprintEpoch,
            ticks
        );
        this.current.set(next);
        return interrupted;
    }

    public boolean stopSprinting() {
        final TickRateSnapshot prev = this.current.get();
        if (!prev.sprinting()) {
            return false;
        }
        final long newSprintEpoch = this.sprintEpochCounter.incrementAndGet();
        final TickRateSnapshot next = new TickRateSnapshot(
            prev.rate(),
            prev.nanosPerTick(),
            prev.frozen(),
            prev.stepEpoch(),
            prev.stepTicks(),
            false,
            newSprintEpoch,
            0
        );
        this.current.set(next);
        return true;
    }

    /**
     * Evaluates whether {@code regionId} should run simulation ticks on this tick, consuming one
     * stepped tick if frozen with an active step budget. Invoked exclusively by {@code regionId}'s
     * owning tick thread (zero cross-region lock contention).
     */
    public boolean shouldRegionRunSimulationTick(final long regionId, final TickRateSnapshot snapshot) {
        if (!snapshot.frozen()) {
            return true;
        }
        final RegionLocalEpochState state = this.regionStates.computeIfAbsent(regionId, ignored -> new RegionLocalEpochState());
        if (state.lastStepEpoch != snapshot.stepEpoch()) {
            state.lastStepEpoch = snapshot.stepEpoch();
            state.remainingStepTicks = snapshot.stepTicks();
        }
        if (state.remainingStepTicks > 0) {
            state.remainingStepTicks--;
            return true;
        }
        return false;
    }

    /**
     * Evaluates whether {@code regionId} should advance immediately to its next tick under an
     * active {@code /tick sprint} window.
     */
    public boolean shouldRegionSprint(final long regionId, final TickRateSnapshot snapshot) {
        if (!snapshot.sprinting() || snapshot.sprintTicks() <= 0) {
            return false;
        }
        final RegionLocalEpochState state = this.regionStates.computeIfAbsent(regionId, ignored -> new RegionLocalEpochState());
        if (state.lastSprintEpoch != snapshot.sprintEpoch()) {
            state.lastSprintEpoch = snapshot.sprintEpoch();
            state.remainingSprintTicks = snapshot.sprintTicks();
        }
        if (state.remainingSprintTicks > 0) {
            state.remainingSprintTicks--;
            return true;
        }
        return false;
    }

    /**
     * Releases region-local step/sprint tracking state when a region retires or merges ({@code S-002}).
     */
    public void clearRegionState(final long regionId) {
        this.regionStates.remove(regionId);
    }

    public int trackedRegionCount() {
        return this.regionStates.size();
    }

    public void resetForTest() {
        this.current.set(TickRateSnapshot.DEFAULT);
        this.stepEpochCounter.set(0L);
        this.sprintEpochCounter.set(0L);
        this.regionStates.clear();
    }
}
