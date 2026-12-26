package dev.leafcraft.goldleaf.bot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Region-owned handle representing a live synthetic player / bot ({@code goldleaf-ADR-015}).
 *
 * <p>Exposes explicit synthetic identity ({@link #isSyntheticPlayer()} == {@code true}),
 * deterministic UUID, chunk-loading flag, queued region-thread actions, Carpet-style repeating
 * action schedules, an optional region-tick {@link SyntheticPlayerController}, and an idempotent
 * lifecycle state so despawn / owner-quit cleanup never leaks chunk tickets or scheduled tasks
 * ({@code S-002}). Holds zero live {@code World} or {@code Chunk} references.</p>
 */
public final class SyntheticPlayerHandle {

    public record PositionSnapshot(
        String worldName,
        double x,
        double y,
        double z,
        float yaw,
        float pitch
    ) {
    }

    private static final class RepeatingState {
        final SyntheticPlayerAction action;
        final int intervalTicks;
        int ticksRemaining;

        RepeatingState(final SyntheticPlayerAction action, final int intervalTicks) {
            this.action = action;
            this.intervalTicks = Math.max(1, intervalTicks);
            this.ticksRemaining = this.intervalTicks;
        }
    }

    private final UUID syntheticUuid;
    private final String name;
    private final UUID ownerUuid;
    private final boolean chunkLoadingAllowed;
    private final AtomicReference<PositionSnapshot> position;
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final AtomicLong executedActions = new AtomicLong();
    private final AtomicLong controllerTicks = new AtomicLong();
    private final AtomicLong actionFailures = new AtomicLong();
    private final AtomicReference<@Nullable SyntheticPlayerController> controller = new AtomicReference<>();
    private final ConcurrentLinkedQueue<SyntheticPlayerAction> pendingActions = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<SyntheticPlayerAction.Kind, RepeatingState> repeatingActions =
        new ConcurrentHashMap<>();

    SyntheticPlayerHandle(
        final UUID syntheticUuid,
        final String name,
        final UUID ownerUuid,
        final boolean chunkLoadingAllowed,
        final PositionSnapshot initialPosition
    ) {
        this.syntheticUuid = Objects.requireNonNull(syntheticUuid, "syntheticUuid");
        this.name = Objects.requireNonNull(name, "name");
        this.ownerUuid = Objects.requireNonNull(ownerUuid, "ownerUuid");
        this.chunkLoadingAllowed = chunkLoadingAllowed;
        this.position = new AtomicReference<>(Objects.requireNonNull(initialPosition, "initialPosition"));
    }

    public UUID uuid() {
        return this.syntheticUuid;
    }

    public String name() {
        return this.name;
    }

    public UUID ownerUuid() {
        return this.ownerUuid;
    }

    public boolean isSyntheticPlayer() {
        return true;
    }

    public boolean isChunkLoadingAllowed() {
        return this.chunkLoadingAllowed;
    }

    public boolean isActive() {
        return this.active.get();
    }

    public PositionSnapshot positionSnapshot() {
        return this.position.get();
    }

    public long executedActionCount() {
        return this.executedActions.get();
    }

    public long controllerTickCount() {
        return this.controllerTicks.get();
    }

    public long actionFailureCount() {
        return this.actionFailures.get();
    }

    public int pendingActionCount() {
        return this.pendingActions.size();
    }

    public int activeRepeatingActionCount() {
        return this.repeatingActions.size();
    }

    public @Nullable SyntheticPlayerController controller() {
        return this.controller.get();
    }

    @Nullable SyntheticPlayerController swapController(final @Nullable SyntheticPlayerController next) {
        return this.controller.getAndSet(next);
    }

    void recordControllerTick() {
        this.controllerTicks.incrementAndGet();
    }

    void recordActionFailure() {
        this.actionFailures.incrementAndGet();
    }

    public Map<SyntheticPlayerAction.Kind, SyntheticPlayerAction> activeRepeatingActions() {
        if (this.repeatingActions.isEmpty()) {
            return Map.of();
        }
        final EnumMap<SyntheticPlayerAction.Kind, SyntheticPlayerAction> snapshot =
            new EnumMap<>(SyntheticPlayerAction.Kind.class);
        for (final Map.Entry<SyntheticPlayerAction.Kind, RepeatingState> entry : this.repeatingActions.entrySet()) {
            snapshot.put(entry.getKey(), entry.getValue().action);
        }
        return Collections.unmodifiableMap(snapshot);
    }

    void setRepeatingAction(final SyntheticPlayerAction action) {
        Objects.requireNonNull(action, "action");
        if (!this.active.get() || !action.isRepeating()) {
            return;
        }
        this.repeatingActions.put(action.kind(), new RepeatingState(action, action.effectiveIntervalTicks()));
    }

    boolean clearRepeatingAction(final SyntheticPlayerAction.Kind kind) {
        return kind != null && this.repeatingActions.remove(kind) != null;
    }

    int clearAllRepeatingActions() {
        final int count = this.repeatingActions.size();
        this.repeatingActions.clear();
        return count;
    }

    void recordRepeatingActionExecution() {
        this.executedActions.incrementAndGet();
    }

    void applyActionDirectly(final SyntheticPlayerAction action) {
        Objects.requireNonNull(action, "action");
        applyAction(action);
        this.executedActions.incrementAndGet();
    }

    /**
     * Advances repeating action counters by one region tick and returns all actions due on this
     * tick ({@code F-001}..{@code F-003}).
     */
    public List<SyntheticPlayerAction> tickRepeatingActionsOnRegionThread() {
        if (!this.active.get()) {
            this.repeatingActions.clear();
            return List.of();
        }
        if (this.repeatingActions.isEmpty()) {
            return List.of();
        }
        final List<SyntheticPlayerAction> fired = new ArrayList<>(this.repeatingActions.size());
        for (final RepeatingState state : this.repeatingActions.values()) {
            if (!this.active.get()) {
                break;
            }
            state.ticksRemaining--;
            if (state.ticksRemaining <= 0) {
                state.ticksRemaining = state.intervalTicks;
                applyAction(state.action);
                this.executedActions.incrementAndGet();
                fired.add(state.action);
            }
        }
        return fired;
    }

    void enqueueAction(final SyntheticPlayerAction action) {
        if (!this.active.get()) {
            throw new IllegalStateException("Synthetic player '" + this.name + "' is no longer active");
        }
        this.pendingActions.offer(Objects.requireNonNull(action, "action"));
    }

    /**
     * Drains and applies queued actions on the synthetic player's owning region thread
     * ({@code F-001}..{@code F-003}).
     */
    public int drainActionsOnRegionThread() {
        if (!this.active.get()) {
            this.pendingActions.clear();
            return 0;
        }
        int processed = 0;
        SyntheticPlayerAction action;
        while (this.active.get() && (action = this.pendingActions.poll()) != null) {
            applyAction(action);
            processed++;
            this.executedActions.incrementAndGet();
        }
        return processed;
    }

    void updatePosition(final PositionSnapshot next) {
        this.position.set(Objects.requireNonNull(next, "next"));
    }

    boolean markDespawned() {
        final boolean transitioned = this.active.compareAndSet(true, false);
        this.pendingActions.clear();
        this.repeatingActions.clear();
        return transitioned;
    }

    private void applyAction(final SyntheticPlayerAction action) {
        final PositionSnapshot cur = this.position.get();
        switch (action.kind()) {
            case LOOK -> this.position.set(new PositionSnapshot(
                cur.worldName(), cur.x(), cur.y(), cur.z(), action.yaw(), action.pitch()
            ));
            case MOVE -> this.position.set(new PositionSnapshot(
                cur.worldName(),
                cur.x() + action.deltaX(),
                cur.y() + action.deltaY(),
                cur.z() + action.deltaZ(),
                cur.yaw(),
                cur.pitch()
            ));
            case ATTACK, USE_ITEM, SNEAK, SPRINT, DROP_STACK, STEER, BREAK_BLOCK,
                USE_ON_BLOCK, INTERACT_ENTITY, SELECT_SLOT, CRAFT, EAT, CHAT -> {
                // Region-thread action hook executed on the owning region tick
            }
        }
    }
}
