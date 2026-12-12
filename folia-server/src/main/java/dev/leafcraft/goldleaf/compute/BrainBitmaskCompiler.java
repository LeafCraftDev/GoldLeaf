package dev.leafcraft.goldleaf.compute;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.schedule.Activity;
import org.jspecify.annotations.NullMarked;

/**
 * Compiles {@link net.minecraft.world.entity.ai.Brain} {@link Behavior} {@code entryCondition}
 * maps into dense 128-bit precondition bitmasks for {@code K1} exact gating
 * ({@code goldleaf-ADR-008}, {@code ADR-131}).
 *
 * <p>Guarantees {@code 100%} vanilla and plugin parity: any {@link BehaviorControl} that does not
 * extend {@link Behavior} (such as {@code OneShot}, {@code GateBehavior}, or custom plugin
 * behaviors), any {@link MemoryModuleType} beyond bit {@code 127}, or any
 * {@link MemoryStatus#REGISTERED} condition compiles to an always-pass mask ({@code 0,0,0,0}) so
 * {@code K1} never produces a false negative.</p>
 *
 * @governedBy goldleaf-ADR-008, ADR-131
 * @trace S-001, S-004
 */
@NullMarked
public final class BrainBitmaskCompiler {

    public static final int MAX_MEMORY_BITS = 128;

    private static final ConcurrentHashMap<MemoryModuleType<?>, Integer> MEMORY_BIT_IDS = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT_MEMORY_BIT = new AtomicInteger(0);

    private BrainBitmaskCompiler() {
    }

    /**
     * Returns the stable bit index {@code [0, 127]} for {@code memoryType}, or {@code -1} if more
     * than 128 distinct {@link MemoryModuleType}s exist in the JVM (in which case callers treat
     * that memory conservatively as always-pass).
     */
    public static int bitIndexFor(final MemoryModuleType<?> memoryType) {
        final Integer existing = MEMORY_BIT_IDS.get(memoryType);
        if (existing != null) {
            return existing;
        }
        return MEMORY_BIT_IDS.computeIfAbsent(memoryType, ignored -> {
            final int id = NEXT_MEMORY_BIT.getAndIncrement();
            return id < MAX_MEMORY_BITS ? id : -1;
        });
    }

    /**
     * Compiled per-Brain flat behavior table (up to 64 bitmask-gated slots plus an optional
     * overflow list for Brains with more than 64 behaviors).
     */
    public static final class CompiledBrainLayout<E extends LivingEntity> {
        public final int count;
        public final BehaviorControl<? super E>[] behaviors;
        public final Activity[] activities;
        public final long[] reqPres0;
        public final long[] reqPres1;
        public final long[] reqAbs0;
        public final long[] reqAbs1;
        public final List<BehaviorControl<? super E>> overflowBehaviors;
        public final List<Activity> overflowActivities;
        public final RuleSignature ruleSignature;

        @SuppressWarnings("unchecked")
        public CompiledBrainLayout(
            final List<BehaviorControl<? super E>> behaviors,
            final List<Activity> activities,
            final long[] reqPres0,
            final long[] reqPres1,
            final long[] reqAbs0,
            final long[] reqAbs1,
            final List<BehaviorControl<? super E>> overflowBehaviors,
            final List<Activity> overflowActivities
        ) {
            this.count = behaviors.size();
            this.behaviors = behaviors.toArray(new BehaviorControl[0]);
            this.activities = activities.toArray(new Activity[0]);
            this.reqPres0 = reqPres0;
            this.reqPres1 = reqPres1;
            this.reqAbs0 = reqAbs0;
            this.reqAbs1 = reqAbs1;
            this.overflowBehaviors = overflowBehaviors;
            this.overflowActivities = overflowActivities;
            this.ruleSignature = new RuleSignature(this.count, reqPres0, reqPres1, reqAbs0, reqAbs1);
        }

        /**
         * Exact live O(1) Region-Thread precondition test for slot {@code idx} used when mid-tick
         * memory mutations ({@code slabDirtyMask != 0}) invalidate the tick-start K1 snapshot.
         */
        public boolean passesLiveMasks(final int idx, final long present0, final long present1) {
            final long rp0 = this.reqPres0[idx];
            final long rp1 = this.reqPres1[idx];
            final long ra0 = this.reqAbs0[idx];
            final long ra1 = this.reqAbs1[idx];
            return ((present0 & rp0) == rp0)
                && ((present1 & rp1) == rp1)
                && ((present0 & ra0) == 0L)
                && ((present1 & ra1) == 0L);
        }
    }

    /**
     * Value-equality key for deduplicating identical compiled Brain rule tables across entities
     * (e.g., separating Farmer vs. Librarian vs. Baby villagers with 100% exactness).
     */
    public static final class RuleSignature {
        private final int count;
        private final long[] rp0;
        private final long[] rp1;
        private final long[] ra0;
        private final long[] ra1;
        private final int hash;

        RuleSignature(final int count, final long[] rp0, final long[] rp1, final long[] ra0, final long[] ra1) {
            this.count = count;
            this.rp0 = rp0;
            this.rp1 = rp1;
            this.ra0 = ra0;
            this.ra1 = ra1;
            int h = count;
            for (int i = 0; i < count; i++) {
                h = 31 * h + Long.hashCode(rp0[i]);
                h = 31 * h + Long.hashCode(rp1[i]);
                h = 31 * h + Long.hashCode(ra0[i]);
                h = 31 * h + Long.hashCode(ra1[i]);
            }
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return this.hash;
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof RuleSignature other) || this.hash != other.hash || this.count != other.count) {
                return false;
            }
            for (int i = 0; i < this.count; i++) {
                if (this.rp0[i] != other.rp0[i] || this.rp1[i] != other.rp1[i]
                    || this.ra0[i] != other.ra0[i] || this.ra1[i] != other.ra1[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Compiles {@code availableBehaviorsByPriority} in exact priority iteration order.
     */
    public static <E extends LivingEntity> CompiledBrainLayout<E> compile(
        final Map<Integer, Map<Activity, Set<BehaviorControl<? super E>>>> availableBehaviorsByPriority,
        final java.util.function.Function<Behavior<?>, Map<MemoryModuleType<?>, MemoryStatus>> entryConditionExtractor
    ) {
        final List<BehaviorControl<? super E>> flatBeh = new ArrayList<>();
        final List<Activity> flatAct = new ArrayList<>();
        final List<BehaviorControl<? super E>> overflowBeh = new ArrayList<>();
        final List<Activity> overflowAct = new ArrayList<>();
        final long[] rp0 = new long[EntityComputeSlab.MAX_BEHAVIORS];
        final long[] rp1 = new long[EntityComputeSlab.MAX_BEHAVIORS];
        final long[] ra0 = new long[EntityComputeSlab.MAX_BEHAVIORS];
        final long[] ra1 = new long[EntityComputeSlab.MAX_BEHAVIORS];

        for (final Map<Activity, Set<BehaviorControl<? super E>>> byActivity : availableBehaviorsByPriority.values()) {
            for (final Map.Entry<Activity, Set<BehaviorControl<? super E>>> entry : byActivity.entrySet()) {
                final Activity activity = entry.getKey();
                for (final BehaviorControl<? super E> control : entry.getValue()) {
                    if (flatBeh.size() >= EntityComputeSlab.MAX_BEHAVIORS) {
                        overflowBeh.add(control);
                        overflowAct.add(activity);
                        continue;
                    }
                    final int idx = flatBeh.size();
                    flatBeh.add(control);
                    flatAct.add(activity);
                    if (control instanceof Behavior<?> behavior) {
                        final Map<MemoryModuleType<?>, MemoryStatus> conds = entryConditionExtractor.apply(behavior);
                        if (conds != null) {
                            long p0 = 0L;
                            long p1 = 0L;
                            long a0 = 0L;
                            long a1 = 0L;
                            for (final Map.Entry<MemoryModuleType<?>, MemoryStatus> ce : conds.entrySet()) {
                                final int bit = bitIndexFor(ce.getKey());
                                if (bit < 0) {
                                    // Overflow > 128 memory types: omit bit so K1 is conservative (never false negative)
                                    continue;
                                }
                                final MemoryStatus st = ce.getValue();
                                if (st == MemoryStatus.VALUE_PRESENT) {
                                    if (bit < 64) {
                                        p0 |= (1L << bit);
                                    } else {
                                        p1 |= (1L << (bit - 64));
                                    }
                                } else if (st == MemoryStatus.VALUE_ABSENT) {
                                    if (bit < 64) {
                                        a0 |= (1L << bit);
                                    } else {
                                        a1 |= (1L << (bit - 64));
                                    }
                                }
                                // MemoryStatus.REGISTERED is invariant after Brain construction and checked in Behavior#tryStart
                            }
                            rp0[idx] = p0;
                            rp1[idx] = p1;
                            ra0[idx] = a0;
                            ra1[idx] = a1;
                        }
                    }
                }
            }
        }
        return new CompiledBrainLayout<>(flatBeh, flatAct, rp0, rp1, ra0, ra1, overflowBeh, overflowAct);
    }
}
