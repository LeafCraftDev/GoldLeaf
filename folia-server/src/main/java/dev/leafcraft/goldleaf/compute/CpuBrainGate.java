package dev.leafcraft.goldleaf.compute;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.schedule.Activity;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Pure-CPU {@link Brain} bitmask gating, flat {@link MemorySlot} lookup, and zero-allocation
 * running-behavior execution independent of {@link EntitySlabTickCoordinator#isEnabled()}.
 *
 * <p>Guarantees {@code 100%} vanilla and plugin parity:
 * <ul>
 *   <li>Non-{@link Behavior} controls ({@code OneShot}, {@code GateBehavior}, custom plugin
 *       {@link BehaviorControl} implementations) compile to always-pass masks in
 *       {@link BrainBitmaskCompiler}.</li>
 *   <li>Custom plugin subclasses of {@link Behavior} that override
 *       {@code hasRequiredMemories(LivingEntity)} bypass bitmask rejection via a cached
 *       {@link ClassValue} guard so they can never suffer a false negative.</li>
 *   <li>Live memory bitmasks are refreshed whenever a {@link BehaviorControl#tryStart} invocation
 *       executes on a live {@link Brain}, preserving exact intra-tick memory mutation visibility
 *       across subsequent priority slots.</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-008, ADR-131
 * @trace S-001, S-004, S-005, F-001
 */
@NullMarked
public final class CpuBrainGate {

    /**
     * Immutable standalone configuration for pure-CPU Brain acceleration.
     *
     * @param enabled whether pure-CPU Brain bitmask gating and flat memory lookup are active
     */
    public record Config(boolean enabled) {
        public static Config defaults() {
            return new Config(true);
        }
    }

    /**
     * Caches whether a {@link Behavior} subclass overrides {@code hasRequiredMemories(LivingEntity)}.
     * Vanilla behaviors inherit {@link Behavior#hasRequiredMemories}; custom plugin subclasses that
     * override it fail closed and always bypass bitmask rejection.
     */
    private static final ClassValue<Boolean> OVERRIDES_HAS_REQUIRED_MEMORIES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            if (!Behavior.class.isAssignableFrom(type)) {
                return Boolean.FALSE;
            }
            Class<?> current = type;
            while (current != null && current != Behavior.class) {
                for (final Method method : current.getDeclaredMethods()) {
                    if ("hasRequiredMemories".equals(method.getName()) && method.getParameterCount() == 1) {
                        return Boolean.TRUE;
                    }
                }
                current = current.getSuperclass();
            }
            return Boolean.FALSE;
        }
    };

    private CpuBrainGate() {
    }

    /**
     * Returns {@code true} if {@code control} is a {@link Behavior} subclass that overrides
     * {@code hasRequiredMemories}, requiring fail-closed bypass of precondition bitmask skipping.
     */
    public static boolean overridesHasRequiredMemories(final BehaviorControl<?> control) {
        return control instanceof Behavior<?> && OVERRIDES_HAS_REQUIRED_MEMORIES.get(control.getClass());
    }

    /**
     * Evaluates non-running behaviors in exact priority order using precompiled 128-bit memory
     * precondition masks without requiring {@link EntitySlabTickCoordinator#isEnabled()}.
     *
     * <p>When {@code body} carries a live {@link Brain} whose initial masks match
     * {@code (present0, present1)}, live masks are refreshed after each {@code tryStart} call so
     * mid-tick memory mutations made by an earlier behavior remain immediately visible to lower
     * priority slots.</p>
     */
    public static <E extends LivingEntity> void startNonRunning(
        final BrainBitmaskCompiler.CompiledBrainLayout<E> layout,
        final Set<Activity> activeActivities,
        final long present0,
        final long present1,
        final ServerLevel level,
        final E body,
        final long gameTime
    ) {
        final Brain<?> liveBrain = body != null ? body.getBrain() : null;
        final boolean trackLiveBrain = liveBrain != null
            && liveBrain.goldleafPresent0() == present0
            && liveBrain.goldleafPresent1() == present1;

        long p0 = present0;
        long p1 = present1;

        final BehaviorControl<? super E>[] behaviors = layout.behaviors;
        final Activity[] activities = layout.activities;
        for (int i = 0, len = layout.count; i < len; i++) {
            if (!activeActivities.contains(activities[i])) {
                continue;
            }
            final BehaviorControl<? super E> behavior = behaviors[i];
            if (behavior.getStatus() != Behavior.Status.STOPPED) {
                continue;
            }
            if (layout.passesLiveMasks(i, p0, p1) || overridesHasRequiredMemories(behavior)) {
                behavior.tryStart(level, body, gameTime);
                if (trackLiveBrain) {
                    p0 = liveBrain.goldleafPresent0();
                    p1 = liveBrain.goldleafPresent1();
                }
            }
        }

        final List<BehaviorControl<? super E>> overflow = layout.overflowBehaviors;
        final List<Activity> overflowActs = layout.overflowActivities;
        for (int i = 0, len = overflow.size(); i < len; i++) {
            if (!activeActivities.contains(overflowActs.get(i))) {
                continue;
            }
            final BehaviorControl<? super E> behavior = overflow.get(i);
            if (behavior.getStatus() == Behavior.Status.STOPPED) {
                behavior.tryStart(level, body, gameTime);
            }
        }
    }

    /**
     * Live-{@link FlatMemoryTable} overload that reads {@link FlatMemoryTable#present0()} and
     * {@link FlatMemoryTable#present1()} directly on every candidate slot.
     */
    public static <E extends LivingEntity> void startNonRunning(
        final FlatMemoryTable memories,
        final BrainBitmaskCompiler.CompiledBrainLayout<E> layout,
        final Set<Activity> activeActivities,
        final ServerLevel level,
        final E body,
        final long gameTime
    ) {
        final BehaviorControl<? super E>[] behaviors = layout.behaviors;
        final Activity[] activities = layout.activities;
        for (int i = 0, len = layout.count; i < len; i++) {
            if (!activeActivities.contains(activities[i])) {
                continue;
            }
            final BehaviorControl<? super E> behavior = behaviors[i];
            if (behavior.getStatus() != Behavior.Status.STOPPED) {
                continue;
            }
            if (layout.passesLiveMasks(i, memories.present0(), memories.present1())
                || overridesHasRequiredMemories(behavior)) {
                behavior.tryStart(level, body, gameTime);
            }
        }

        final List<BehaviorControl<? super E>> overflow = layout.overflowBehaviors;
        final List<Activity> overflowActs = layout.overflowActivities;
        for (int i = 0, len = overflow.size(); i < len; i++) {
            if (!activeActivities.contains(overflowActs.get(i))) {
                continue;
            }
            final BehaviorControl<? super E> behavior = overflow.get(i);
            if (behavior.getStatus() == Behavior.Status.STOPPED) {
                behavior.tryStart(level, body, gameTime);
            }
        }
    }

    /**
     * Live-{@link Brain} overload that reads {@link Brain#goldleafPresent0()} and
     * {@link Brain#goldleafPresent1()} directly on every candidate slot.
     */
    public static <E extends LivingEntity> void startNonRunning(
        final Brain<E> brain,
        final BrainBitmaskCompiler.CompiledBrainLayout<E> layout,
        final Set<Activity> activeActivities,
        final ServerLevel level,
        final E body,
        final long gameTime
    ) {
        final BehaviorControl<? super E>[] behaviors = layout.behaviors;
        final Activity[] activities = layout.activities;
        for (int i = 0, len = layout.count; i < len; i++) {
            if (!activeActivities.contains(activities[i])) {
                continue;
            }
            final BehaviorControl<? super E> behavior = behaviors[i];
            if (behavior.getStatus() != Behavior.Status.STOPPED) {
                continue;
            }
            if (layout.passesLiveMasks(i, brain.goldleafPresent0(), brain.goldleafPresent1())
                || overridesHasRequiredMemories(behavior)) {
                behavior.tryStart(level, body, gameTime);
            }
        }

        final List<BehaviorControl<? super E>> overflow = layout.overflowBehaviors;
        final List<Activity> overflowActs = layout.overflowActivities;
        for (int i = 0, len = overflow.size(); i < len; i++) {
            if (!activeActivities.contains(overflowActs.get(i))) {
                continue;
            }
            final BehaviorControl<? super E> behavior = overflow.get(i);
            if (behavior.getStatus() == Behavior.Status.STOPPED) {
                behavior.tryStart(level, body, gameTime);
            }
        }
    }

    /**
     * Zero-allocation replacement for {@code Brain#tickEachRunningBehavior} iterating the compiled
     * flat behavior table in exact priority order. Snapshots running status into a 64-bit mask
     * prior to ticking so intra-tick status changes match vanilla {@link Brain#getRunningBehaviors()}
     * snapshot semantics without heap allocation for {@code <= 64} behaviors.
     */
    public static <E extends LivingEntity> void tickRunning(
        final BrainBitmaskCompiler.CompiledBrainLayout<E> layout,
        final ServerLevel level,
        final E body,
        final long gameTime
    ) {
        final BehaviorControl<? super E>[] behaviors = layout.behaviors;
        long runningMask = 0L;
        for (int i = 0, len = layout.count; i < len; i++) {
            if (behaviors[i].getStatus() == Behavior.Status.RUNNING) {
                runningMask |= (1L << i);
            }
        }

        final List<BehaviorControl<? super E>> overflow = layout.overflowBehaviors;
        final int overflowLen = overflow.size();
        BehaviorControl<? super E>[] overflowSnapshot = null;
        int overflowRunningCount = 0;
        if (overflowLen > 0) {
            for (int i = 0; i < overflowLen; i++) {
                final BehaviorControl<? super E> behavior = overflow.get(i);
                if (behavior.getStatus() == Behavior.Status.RUNNING) {
                    if (overflowSnapshot == null) {
                        overflowSnapshot = allocateBehaviorArray(overflowLen - i);
                    }
                    overflowSnapshot[overflowRunningCount++] = behavior;
                }
            }
        }

        while (runningMask != 0L) {
            final int i = Long.numberOfTrailingZeros(runningMask);
            runningMask &= runningMask - 1L;
            behaviors[i].tickOrStop(level, body, gameTime);
        }
        if (overflowSnapshot != null) {
            for (int i = 0; i < overflowRunningCount; i++) {
                overflowSnapshot[i].tickOrStop(level, body, gameTime);
            }
        }
    }

    /**
     * Zero-allocation check whether any behavior in {@code layout} is currently running.
     */
    public static <E extends LivingEntity> boolean hasRunningBehaviors(
        final BrainBitmaskCompiler.CompiledBrainLayout<E> layout
    ) {
        final BehaviorControl<? super E>[] behaviors = layout.behaviors;
        for (int i = 0, len = layout.count; i < len; i++) {
            if (behaviors[i].getStatus() == Behavior.Status.RUNNING) {
                return true;
            }
        }
        final List<BehaviorControl<? super E>> overflow = layout.overflowBehaviors;
        for (int i = 0, len = overflow.size(); i < len; i++) {
            if (overflow.get(i).getStatus() == Behavior.Status.RUNNING) {
                return true;
            }
        }
        return false;
    }

    /**
     * Zero-allocation stop sweep over all currently running behaviors in exact priority order,
     * preserving vanilla {@link Brain#stopAll} snapshot semantics via a 64-bit running mask.
     */
    public static <E extends LivingEntity> void stopAllRunning(
        final BrainBitmaskCompiler.CompiledBrainLayout<E> layout,
        final ServerLevel level,
        final E body,
        final long gameTime
    ) {
        final BehaviorControl<? super E>[] behaviors = layout.behaviors;
        long runningMask = 0L;
        for (int i = 0, len = layout.count; i < len; i++) {
            if (behaviors[i].getStatus() == Behavior.Status.RUNNING) {
                runningMask |= (1L << i);
            }
        }

        final List<BehaviorControl<? super E>> overflow = layout.overflowBehaviors;
        final int overflowLen = overflow.size();
        BehaviorControl<? super E>[] overflowSnapshot = null;
        int overflowRunningCount = 0;
        if (overflowLen > 0) {
            for (int i = 0; i < overflowLen; i++) {
                final BehaviorControl<? super E> behavior = overflow.get(i);
                if (behavior.getStatus() == Behavior.Status.RUNNING) {
                    if (overflowSnapshot == null) {
                        overflowSnapshot = allocateBehaviorArray(overflowLen - i);
                    }
                    overflowSnapshot[overflowRunningCount++] = behavior;
                }
            }
        }

        while (runningMask != 0L) {
            final int i = Long.numberOfTrailingZeros(runningMask);
            runningMask &= runningMask - 1L;
            behaviors[i].doStop(level, body, gameTime);
        }
        if (overflowSnapshot != null) {
            for (int i = 0; i < overflowRunningCount; i++) {
                overflowSnapshot[i].doStop(level, body, gameTime);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends LivingEntity> BehaviorControl<? super E>[] allocateBehaviorArray(final int size) {
        return (BehaviorControl<? super E>[]) new BehaviorControl<?>[size];
    }

    /**
     * Flat array-backed {@link MemorySlot} table indexed by
     * {@link BrainBitmaskCompiler#bitIndexFor(MemoryModuleType)} with an overflow {@link HashMap}
     * for JVMs registering more than {@value BrainBitmaskCompiler#MAX_MEMORY_BITS} distinct memory
     * types.
     *
     * <p>Maintains exact 128-bit presence and dirty bitmasks alongside a compact dense list of
     * registered slots for zero-allocation {@link #tickMemories()} and {@link #clearMemories()}
     * sweeps.</p>
     */
    public static final class FlatMemoryTable {
        private static final int INITIAL_REGISTERED_CAPACITY = 8;

        private final @Nullable MemorySlot<?>[] indexedSlots = new MemorySlot<?>[BrainBitmaskCompiler.MAX_MEMORY_BITS];
        private @Nullable Map<MemoryModuleType<?>, MemorySlot<?>> overflowSlots;

        private MemoryModuleType<?>[] registeredTypes = new MemoryModuleType<?>[INITIAL_REGISTERED_CAPACITY];
        private MemorySlot<?>[] registeredSlots = new MemorySlot<?>[INITIAL_REGISTERED_CAPACITY];
        private int[] registeredBits = new int[INITIAL_REGISTERED_CAPACITY];
        private int registeredCount;

        private long present0;
        private long present1;
        private long dirty0;
        private long dirty1;

        /**
         * Registers {@code type} if not already present and returns its {@link MemorySlot}.
         */
        @SuppressWarnings("unchecked")
        public <T> MemorySlot<T> register(final MemoryModuleType<T> type) {
            final int bit = BrainBitmaskCompiler.bitIndexFor(type);
            if (bit >= 0) {
                final MemorySlot<?> existing = this.indexedSlots[bit];
                if (existing != null) {
                    return (MemorySlot<T>) existing;
                }
                final MemorySlot<T> created = MemorySlot.create();
                this.indexedSlots[bit] = created;
                this.appendRegistered(type, created, bit);
                return created;
            }
            if (this.overflowSlots == null) {
                this.overflowSlots = new HashMap<>(4);
            }
            final MemorySlot<?> existing = this.overflowSlots.get(type);
            if (existing != null) {
                return (MemorySlot<T>) existing;
            }
            final MemorySlot<T> created = MemorySlot.create();
            this.overflowSlots.put(type, created);
            this.appendRegistered(type, created, -1);
            return created;
        }

        private void appendRegistered(
            final MemoryModuleType<?> type,
            final MemorySlot<?> slot,
            final int bit
        ) {
            final int idx = this.registeredCount;
            if (idx == this.registeredSlots.length) {
                final int newCap = idx << 1;
                final MemoryModuleType<?>[] nextTypes = new MemoryModuleType<?>[newCap];
                final MemorySlot<?>[] nextSlots = new MemorySlot<?>[newCap];
                final int[] nextBits = new int[newCap];
                System.arraycopy(this.registeredTypes, 0, nextTypes, 0, idx);
                System.arraycopy(this.registeredSlots, 0, nextSlots, 0, idx);
                System.arraycopy(this.registeredBits, 0, nextBits, 0, idx);
                this.registeredTypes = nextTypes;
                this.registeredSlots = nextSlots;
                this.registeredBits = nextBits;
            }
            this.registeredTypes[idx] = type;
            this.registeredSlots[idx] = slot;
            this.registeredBits[idx] = bit;
            this.registeredCount = idx + 1;
        }

        /**
         * O(1) array lookup for memory types with bit index {@code [0, 127]}; overflow map lookup
         * otherwise.
         */
        @SuppressWarnings("unchecked")
        public <T> @Nullable MemorySlot<T> getSlotIfPresent(final MemoryModuleType<T> type) {
            final int bit = BrainBitmaskCompiler.bitIndexFor(type);
            if (bit >= 0) {
                return (MemorySlot<T>) this.indexedSlots[bit];
            }
            return this.overflowSlots == null ? null : (MemorySlot<T>) this.overflowSlots.get(type);
        }

        /**
         * Returns the registered {@link MemorySlot} for {@code type} or throws
         * {@link IllegalStateException} matching vanilla {@link Brain#getMemory(MemoryModuleType)}.
         */
        public <T> MemorySlot<T> getSlot(final MemoryModuleType<T> type) {
            final MemorySlot<T> slot = this.getSlotIfPresent(type);
            if (slot == null) {
                throw new IllegalStateException("Unregistered memory fetched: " + type);
            }
            return slot;
        }

        /**
         * Checks whether {@code type} satisfies {@code status}, matching vanilla
         * {@link Brain#checkMemory(MemoryModuleType, MemoryStatus)}.
         */
        public boolean checkMemory(final MemoryModuleType<?> type, final MemoryStatus status) {
            final MemorySlot<?> slot = this.getSlotIfPresent(type);
            return slot != null && (
                status == MemoryStatus.REGISTERED
                    || (status == MemoryStatus.VALUE_PRESENT && slot.hasValue())
                    || (status == MemoryStatus.VALUE_ABSENT && !slot.hasValue())
            );
        }

        /**
         * Returns {@code true} if {@code type} is registered and currently holds a non-null value,
         * matching vanilla {@link Brain#hasMemoryValue(MemoryModuleType)}.
         */
        public boolean hasMemoryValue(final MemoryModuleType<?> type) {
            return this.checkMemory(type, MemoryStatus.VALUE_PRESENT);
        }

        /**
         * Returns {@code true} if {@code type} is registered and its current value equals
         * {@code value}, matching vanilla {@link Brain#isMemoryValue(MemoryModuleType, Object)}.
         */
        public <U> boolean isMemoryValue(final MemoryModuleType<U> type, final @Nullable U value) {
            final MemorySlot<U> slot = this.getSlotIfPresent(type);
            return slot != null && Objects.equals(value, slot.value());
        }

        /**
         * Sets or clears a registered memory without expiry, normalizing empty collections to
         * {@code null} identically to vanilla {@link Brain#setMemory(MemoryModuleType, Object)}.
         */
        public <U> void setMemory(final MemoryModuleType<U> type, @Nullable U value) {
            final int bit = BrainBitmaskCompiler.bitIndexFor(type);
            final MemorySlot<U> slot = this.slotForBit(type, bit);
            if (slot == null) {
                return;
            }
            if (value != null && isEmptyCollection(value)) {
                value = null;
            }
            if (value == null) {
                slot.clear();
                this.markBit(bit, false);
            } else {
                slot.set(value);
                this.markBit(bit, true);
            }
        }

        /**
         * Sets or clears a registered memory with expiry TTL, matching vanilla
         * {@link Brain#setMemoryWithExpiry(MemoryModuleType, Object, long)}.
         */
        public <U> void setMemoryWithExpiry(final MemoryModuleType<U> type, @Nullable U value, final long timeToLive) {
            final int bit = BrainBitmaskCompiler.bitIndexFor(type);
            final MemorySlot<U> slot = this.slotForBit(type, bit);
            if (slot == null) {
                return;
            }
            if (value != null && isEmptyCollection(value)) {
                value = null;
            }
            if (value == null) {
                slot.clear();
                this.markBit(bit, false);
            } else {
                slot.set(value, timeToLive);
                this.markBit(bit, true);
            }
        }

        /**
         * Erases a registered memory if present and updates the presence bitmask.
         */
        public <U> void eraseMemory(final MemoryModuleType<U> type) {
            final int bit = BrainBitmaskCompiler.bitIndexFor(type);
            final MemorySlot<U> slot = this.slotForBit(type, bit);
            if (slot != null) {
                slot.clear();
                this.markBit(bit, false);
            }
        }

        /**
         * Clears all registered memories and resets presence bitmasks.
         */
        public void clearMemories() {
            final MemorySlot<?>[] slots = this.registeredSlots;
            for (int i = 0, len = this.registeredCount; i < len; i++) {
                slots[i].clear();
            }
            this.present0 = 0L;
            this.present1 = 0L;
            this.dirty0 = -1L;
            this.dirty1 = -1L;
        }

        /**
         * Zero-allocation replacement for {@code Brain#forgetOutdatedMemories()}.
         */
        public void tickMemories() {
            final MemorySlot<?>[] slots = this.registeredSlots;
            final int[] bits = this.registeredBits;
            for (int i = 0, len = this.registeredCount; i < len; i++) {
                final MemorySlot<?> slot = slots[i];
                final boolean hadValue = slot.hasValue();
                slot.tick();
                if (hadValue && !slot.hasValue()) {
                    this.markBit(bits[i], false);
                }
            }
        }

        /**
         * Visits all registered memories without allocating an entry-set iterator.
         */
        @SuppressWarnings({"rawtypes", "unchecked"})
        public void forEach(final Brain.Visitor visitor) {
            final MemoryModuleType<?>[] types = this.registeredTypes;
            final MemorySlot<?>[] slots = this.registeredSlots;
            for (int i = 0, len = this.registeredCount; i < len; i++) {
                ((MemorySlot) slots[i]).visit((MemoryModuleType) types[i], visitor);
            }
        }

        public long present0() {
            return this.present0;
        }

        public long present1() {
            return this.present1;
        }

        public long dirty0() {
            return this.dirty0;
        }

        public long dirty1() {
            return this.dirty1;
        }

        public void clearDirty() {
            this.dirty0 = 0L;
            this.dirty1 = 0L;
        }

        public boolean isEmpty() {
            return this.registeredCount == 0;
        }

        public int size() {
            return this.registeredCount;
        }

        @SuppressWarnings("unchecked")
        private <U> @Nullable MemorySlot<U> slotForBit(final MemoryModuleType<U> type, final int bit) {
            if (bit >= 0) {
                return (MemorySlot<U>) this.indexedSlots[bit];
            }
            return this.overflowSlots == null ? null : (MemorySlot<U>) this.overflowSlots.get(type);
        }

        private void markBit(final int bit, final boolean present) {
            if (bit < 0) {
                this.dirty0 = -1L;
                return;
            }
            if (bit < 64) {
                final long mask = 1L << bit;
                if (present) {
                    if ((this.present0 & mask) == 0L) {
                        this.present0 |= mask;
                        this.dirty0 |= mask;
                    }
                } else if ((this.present0 & mask) != 0L) {
                    this.present0 &= ~mask;
                    this.dirty0 |= mask;
                }
            } else {
                final long mask = 1L << (bit - 64);
                if (present) {
                    if ((this.present1 & mask) == 0L) {
                        this.present1 |= mask;
                        this.dirty1 |= mask;
                    }
                } else if ((this.present1 & mask) != 0L) {
                    this.present1 &= ~mask;
                    this.dirty1 |= mask;
                }
            }
        }

        private static boolean isEmptyCollection(final Object object) {
            return object instanceof Collection<?> collection && collection.isEmpty();
        }
    }
}
