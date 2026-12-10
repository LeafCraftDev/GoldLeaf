package dev.leafcraft.goldleaf.compute;

import java.util.Collection;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.ai.goal.ClimbOnTopOfPowderSnowGoal;
import net.minecraft.world.entity.ai.goal.FleeSunGoal;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.goal.FollowParentGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.LeapAtTargetGoal;
import net.minecraft.world.entity.ai.goal.LookAtTradingPlayerGoal;
import net.minecraft.world.entity.ai.goal.MoveTowardsTargetGoal;
import net.minecraft.world.entity.ai.goal.OcelotAttackGoal;
import net.minecraft.world.entity.ai.goal.PanicGoal;
import net.minecraft.world.entity.ai.goal.RangedAttackGoal;
import net.minecraft.world.entity.ai.goal.RangedBowAttackGoal;
import net.minecraft.world.entity.ai.goal.RangedCrossbowAttackGoal;
import net.minecraft.world.entity.ai.goal.TradeWithPlayerGoal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.ai.goal.target.HurtByTargetGoal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Pure-CPU {@link net.minecraft.world.entity.ai.goal.GoalSelector} fast path replacing per-tick
 * {@link java.util.EnumMap} sweeps and iterator allocations with a 4-slot {@link WrappedGoal}
 * locked-flag array, a flat {@link WrappedGoal} array cache, a 64-bit {@code runningMask}, and
 * conservative pure-guard bitmask pre-filtering for exact vanilla {@link Goal} classes.
 *
 * <p>Parity invariants:
 * <ul>
 *   <li>Only exact vanilla {@link Goal} classes ({@code goal.getClass() == X.class}) whose
 *       {@link Goal#canUse()} early-return guards have zero side effects are pre-filtered.</li>
 *   <li>Goals with side effects on {@code canUse() == false} (such as {@code MeleeAttackGoal}'s
 *       {@code lastCanUseCheck} cooldown update) and ALL subclasses or custom plugin goals
 *       conservatively return {@code true} from {@link #passesPreFilter(Goal, long)}.</li>
 *   <li>Locked-flag replacement, multi-flag displacement within a single update pass, and
 *       ascending insertion-order iteration match vanilla {@code GoalSelector} bit-for-bit.</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-038, ADR-131
 * @trace S-001, S-004, S-005, F-001
 */
@NullMarked
public final class GoalSelectorBitmaskGate {

    /**
     * Immutable standalone configuration for pure-CPU GoalSelector bitmask gating.
     *
     * @param enabled whether flat-array GoalSelector execution and pure-guard pre-filtering are active
     */
    public record Config(boolean enabled) {
        public static Config defaults() {
            return new Config(true);
        }
    }

    /**
     * Compact mob-state bitmask snapshot evaluated once per mob tick for conservative pure-guard
     * {@link Goal#canUse()} pre-filtering.
     */
    public record MobStateBits(long bits) {
        public static final MobStateBits UNKNOWN = new MobStateBits(BIT_PREFILTER_DISABLED);

        public boolean has(final long mask) {
            return (this.bits & mask) != 0L;
        }
    }

    public static final long BIT_IN_WATER_OR_LAVA = 1L << 0;
    public static final long BIT_HAS_TARGET = 1L << 1;
    public static final long BIT_IN_LOVE = 1L << 2;
    public static final long BIT_HAS_LAST_DAMAGE = 1L << 3;
    public static final long BIT_PANIC = BIT_HAS_LAST_DAMAGE;
    public static final long BIT_IS_BABY = 1L << 4;
    public static final long BIT_ON_FIRE = 1L << 5;
    public static final long BIT_IN_POWDER_SNOW = 1L << 6;
    public static final long BIT_HAS_LAST_HURT_BY_MOB = 1L << 7;
    public static final long BIT_HAS_TRADING_PLAYER = 1L << 8;
    public static final long BIT_ON_GROUND = 1L << 9;
    /** Disables all pure-guard pre-filtering when mob state is unavailable. */
    public static final long BIT_PREFILTER_DISABLED = 1L << 63;

    private static final int FLAG_COUNT = Goal.Flag.values().length;
    private static final WrappedGoal[] EMPTY_GOALS = new WrappedGoal[0];

    /**
     * Exact vanilla {@code NO_GOAL} sentinel (priority {@link Integer#MAX_VALUE}, interruptible,
     * never running) preserving vanilla behavior even if a goal registers priority
     * {@link Integer#MAX_VALUE}.
     */
    private static final WrappedGoal NO_GOAL = new WrappedGoal(Integer.MAX_VALUE, new Goal() {
        @Override
        public boolean canUse() {
            return false;
        }
    }) {
        @Override
        public boolean isRunning() {
            return false;
        }
    };

    private final WrappedGoal[] lockedFlags = new WrappedGoal[FLAG_COUNT];
    private final int[] lockedSlots = new int[FLAG_COUNT];
    private WrappedGoal[] flatGoals = EMPTY_GOALS;
    private int goalCount;
    private long runningMask;
    private boolean dirty = true;

    public GoalSelectorBitmaskGate() {
        for (int i = 0; i < FLAG_COUNT; i++) {
            this.lockedFlags[i] = NO_GOAL;
            this.lockedSlots[i] = -1;
        }
    }

    /**
     * Captures the live mob-state bitmask for conservative pure-guard pre-filtering. Returns
     * {@link MobStateBits#UNKNOWN} when {@code mob} is {@code null}.
     */
    public static MobStateBits captureMobState(final @Nullable Mob mob) {
        if (mob == null) {
            return MobStateBits.UNKNOWN;
        }
        long bits = 0L;
        if (mob.isInWater()
            || mob.isInFloatableFluid()
            || mob.getFluidHeight(FluidTags.WATER) > 0.0
            || mob.isInLava()
            || mob.getFluidHeight(FluidTags.LAVA) > 0.0) {
            bits |= BIT_IN_WATER_OR_LAVA;
        }
        if (mob.getTarget() != null) {
            bits |= BIT_HAS_TARGET;
        }
        if (mob instanceof Animal animal) {
            if (animal.isInLove()) {
                bits |= BIT_IN_LOVE;
            }
            if (animal.getAge() < 0) {
                bits |= BIT_IS_BABY;
            }
        }
        if (mob.getLastDamageSource() != null) {
            bits |= BIT_HAS_LAST_DAMAGE;
        }
        if (mob.isOnFire()) {
            bits |= BIT_ON_FIRE;
        }
        if (mob.wasInPowderSnow || mob.isInPowderSnow) {
            bits |= BIT_IN_POWDER_SNOW;
        }
        if (mob.getLastHurtByMob() != null) {
            bits |= BIT_HAS_LAST_HURT_BY_MOB;
        }
        if (mob instanceof AbstractVillager villager
            && (villager.isTrading() || villager.getTradingPlayer() != null)) {
            bits |= BIT_HAS_TRADING_PLAYER;
        }
        if (mob.onGround()) {
            bits |= BIT_ON_GROUND;
        }
        return new MobStateBits(bits);
    }

    /**
     * Conservative pure-guard pre-filter for {@link Goal#canUse()}.
     *
     * <p>Returns {@code false} only when {@code goal} is an exact vanilla class whose
     * {@code canUse()} method is proven to return {@code false} with zero side effects under the
     * given {@code mobStateBits}. Always returns {@code true} for unknown, stateful, subclassed, or
     * custom plugin goals.</p>
     */
    public static boolean passesPreFilter(final @Nullable Goal goal, final long mobStateBits) {
        if (goal == null || (mobStateBits & BIT_PREFILTER_DISABLED) != 0L) {
            return true;
        }
        final Class<?> cls = goal.getClass();
        if (cls == FloatGoal.class) {
            return (mobStateBits & BIT_IN_WATER_OR_LAVA) != 0L;
        }
        if (cls == PanicGoal.class) {
            return (mobStateBits & BIT_HAS_LAST_DAMAGE) != 0L;
        }
        if (cls == BreedGoal.class) {
            return (mobStateBits & BIT_IN_LOVE) != 0L;
        }
        if (cls == FollowParentGoal.class) {
            return (mobStateBits & BIT_IS_BABY) != 0L;
        }
        if (cls == FleeSunGoal.class) {
            return (mobStateBits & BIT_ON_FIRE) != 0L && (mobStateBits & BIT_HAS_TARGET) == 0L;
        }
        if (cls == ClimbOnTopOfPowderSnowGoal.class) {
            return (mobStateBits & BIT_IN_POWDER_SNOW) != 0L;
        }
        if (cls == HurtByTargetGoal.class) {
            return (mobStateBits & BIT_HAS_LAST_HURT_BY_MOB) != 0L;
        }
        if (cls == MoveTowardsTargetGoal.class
            || cls == RangedAttackGoal.class
            || cls == RangedBowAttackGoal.class
            || cls == RangedCrossbowAttackGoal.class
            || cls == OcelotAttackGoal.class) {
            return (mobStateBits & BIT_HAS_TARGET) != 0L;
        }
        if (cls == LeapAtTargetGoal.class) {
            return (mobStateBits & BIT_HAS_TARGET) != 0L && (mobStateBits & BIT_ON_GROUND) != 0L;
        }
        if (cls == TradeWithPlayerGoal.class) {
            return (mobStateBits & BIT_HAS_TRADING_PLAYER) != 0L && (mobStateBits & BIT_ON_GROUND) != 0L;
        }
        if (cls == LookAtTradingPlayerGoal.class) {
            return (mobStateBits & BIT_HAS_TRADING_PLAYER) != 0L;
        }
        // MeleeAttackGoal (mutates lastCanUseCheck), SwellGoal (can run when swellDir > 0 without target),
        // all other vanilla goals, and all plugin/subclassed goals conservatively pass.
        return true;
    }

    /**
     * Marks the flat goal snapshot dirty after {@code addGoal} or {@code removeAllGoals}.
     */
    public void markDirty() {
        this.dirty = true;
    }

    /**
     * Synchronizes the flat {@link WrappedGoal} snapshot and {@code runningMask} from
     * {@code availableGoals} when dirty or when the collection size changed.
     */
    public void syncGoals(final Collection<WrappedGoal> availableGoals) {
        final int size = availableGoals.size();
        if (!this.dirty && size == this.goalCount) {
            return;
        }
        if (size == 0) {
            this.flatGoals = EMPTY_GOALS;
            this.goalCount = 0;
            this.runningMask = 0L;
            for (int f = 0; f < FLAG_COUNT; f++) {
                this.lockedFlags[f] = NO_GOAL;
                this.lockedSlots[f] = -1;
            }
            this.dirty = false;
            return;
        }
        WrappedGoal[] arr = this.flatGoals;
        if (arr.length < size) {
            arr = new WrappedGoal[size];
            this.flatGoals = arr;
        }
        int idx = 0;
        long mask = 0L;
        for (final WrappedGoal goal : availableGoals) {
            arr[idx] = goal;
            if (idx < 64 && goal.isRunning()) {
                mask |= (1L << idx);
            }
            idx++;
        }
        for (int clear = idx; clear < arr.length; clear++) {
            arr[clear] = null;
        }
        this.goalCount = idx;
        this.runningMask = mask;

        // Reconcile locked flag slots against rebuilt flatGoals indices
        for (int f = 0; f < FLAG_COUNT; f++) {
            final WrappedGoal locked = this.lockedFlags[f];
            if (locked == NO_GOAL || !locked.isRunning()) {
                this.lockedFlags[f] = NO_GOAL;
                this.lockedSlots[f] = -1;
                continue;
            }
            int foundSlot = -1;
            for (int i = 0; i < idx; i++) {
                if (arr[i] == locked) {
                    foundSlot = i;
                    break;
                }
            }
            if (foundSlot < 0) {
                this.lockedFlags[f] = NO_GOAL;
                this.lockedSlots[f] = -1;
            } else {
                this.lockedSlots[f] = foundSlot;
            }
        }
        this.dirty = false;
    }

    /**
     * Executes a full vanilla-equivalent {@code GoalSelector#tick()} cycle using the 4-slot
     * locked-flag array, flat {@link WrappedGoal} snapshot, {@code runningMask}, and conservative
     * pure-guard pre-filtering.
     */
    public void tick(
        final Collection<WrappedGoal> availableGoals,
        final long disabledFlagsMask,
        final long mobStateBits
    ) {
        this.syncGoals(availableGoals);
        final WrappedGoal[] goals = this.flatGoals;
        final int count = this.goalCount;
        long activeMobStateBits = mobStateBits;

        // Cleanup running goals that are disabled or cannot continue
        long cleanupMask = this.runningMask;
        while (cleanupMask != 0L) {
            final int i = Long.numberOfTrailingZeros(cleanupMask);
            final long bit = 1L << i;
            cleanupMask ^= bit;
            if (i >= count) {
                this.runningMask &= ~bit;
                continue;
            }
            final WrappedGoal goal = goals[i];
            if (!goal.isRunning()) {
                this.runningMask &= ~bit;
                continue;
            }
            final long goalFlags = goal.getFlags().getBackingSet();
            if ((goalFlags & disabledFlagsMask) != 0L || !goal.canContinueToUse()) {
                goal.stop();
                this.runningMask &= ~bit;
                activeMobStateBits |= BIT_PREFILTER_DISABLED;
            }
        }
        for (int i = 64; i < count; i++) {
            final WrappedGoal goal = goals[i];
            if (goal.isRunning()) {
                final long goalFlags = goal.getFlags().getBackingSet();
                if ((goalFlags & disabledFlagsMask) != 0L || !goal.canContinueToUse()) {
                    goal.stop();
                    activeMobStateBits |= BIT_PREFILTER_DISABLED;
                }
            }
        }

        // Release stopped goals from the 4-slot locked-flag array without iterator allocation
        for (int f = 0; f < FLAG_COUNT; f++) {
            if (!this.lockedFlags[f].isRunning()) {
                this.lockedFlags[f] = NO_GOAL;
                this.lockedSlots[f] = -1;
            }
        }

        // Update: start eligible non-running goals in exact insertion order
        for (int i = 0; i < count; i++) {
            final WrappedGoal goal = goals[i];
            if (goal.isRunning()) {
                continue;
            }
            final long goalFlags = goal.getFlags().getBackingSet();
            if ((goalFlags & disabledFlagsMask) != 0L) {
                continue;
            }
            if (!this.canBeReplacedForAllFlags(goal, goalFlags)) {
                continue;
            }
            if (!passesPreFilter(goal.getGoal(), activeMobStateBits)) {
                continue;
            }
            if (goal.canUse()) {
                long flagIter = goal.getFlags().getBackingSet();
                while (flagIter != 0L) {
                    final int flagIdx = Long.numberOfTrailingZeros(flagIter);
                    flagIter &= flagIter - 1L;
                    final WrappedGoal current = this.lockedFlags[flagIdx];
                    current.stop();
                    final int prevSlot = this.lockedSlots[flagIdx];
                    if (prevSlot >= 0 && prevSlot < 64) {
                        this.runningMask &= ~(1L << prevSlot);
                    }
                    this.lockedFlags[flagIdx] = goal;
                    this.lockedSlots[flagIdx] = i;
                }
                goal.start();
                if (i < 64 && goal.isRunning()) {
                    this.runningMask |= (1L << i);
                }
                // A goal start/displacement may mutate mob state (target, trading player, etc.)
                activeMobStateBits |= BIT_PREFILTER_DISABLED;
            }
        }

        this.tickRunningGoalsSynced(true);
    }

    /**
     * Zero-allocation replacement for {@code GoalSelector#tickRunningGoals(boolean)} iterating
     * only active bits of {@code runningMask} in ascending insertion order.
     */
    public void tickRunningGoals(
        final Collection<WrappedGoal> availableGoals,
        final boolean forceTickAllRunningGoals
    ) {
        this.syncGoals(availableGoals);
        this.tickRunningGoalsSynced(forceTickAllRunningGoals);
    }

    private void tickRunningGoalsSynced(final boolean forceTickAllRunningGoals) {
        final WrappedGoal[] goals = this.flatGoals;
        final int count = this.goalCount;
        long mask = this.runningMask;
        while (mask != 0L) {
            final int i = Long.numberOfTrailingZeros(mask);
            final long bit = 1L << i;
            mask ^= bit;
            if (i >= count) {
                this.runningMask &= ~bit;
                continue;
            }
            final WrappedGoal goal = goals[i];
            if (!goal.isRunning()) {
                this.runningMask &= ~bit;
                continue;
            }
            if (forceTickAllRunningGoals || goal.requiresUpdateEveryTick()) {
                goal.tick();
            }
        }
        for (int i = 64; i < count; i++) {
            final WrappedGoal goal = goals[i];
            if (goal.isRunning() && (forceTickAllRunningGoals || goal.requiresUpdateEveryTick())) {
                goal.tick();
            }
        }
    }

    /**
     * O(1) check whether any goal is currently running (matches {@code GoalSelector#hasTasks()}).
     */
    public boolean hasRunningGoals(final Collection<WrappedGoal> availableGoals) {
        this.syncGoals(availableGoals);
        long mask = this.runningMask;
        final WrappedGoal[] goals = this.flatGoals;
        final int count = this.goalCount;
        while (mask != 0L) {
            final int i = Long.numberOfTrailingZeros(mask);
            final long bit = 1L << i;
            mask ^= bit;
            if (i < count && goals[i].isRunning()) {
                return true;
            }
            this.runningMask &= ~bit;
        }
        for (int i = 64; i < count; i++) {
            if (goals[i].isRunning()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the current 64-bit running-goal mask for diagnostics and parity testing.
     */
    public long runningMask() {
        return this.runningMask;
    }

    /**
     * Returns the currently locked {@link WrappedGoal} for {@code flag}, or {@code null} if
     * unlocked.
     */
    public @Nullable WrappedGoal lockedGoalFor(final Goal.Flag flag) {
        final WrappedGoal locked = this.lockedFlags[flag.ordinal()];
        return locked == NO_GOAL ? null : locked;
    }

    private boolean canBeReplacedForAllFlags(final WrappedGoal candidate, final long goalFlags) {
        long flagIter = goalFlags;
        while (flagIter != 0L) {
            final int flagIdx = Long.numberOfTrailingZeros(flagIter);
            flagIter &= flagIter - 1L;
            if (!this.lockedFlags[flagIdx].canBeReplacedBy(candidate)) {
                return false;
            }
        }
        return true;
    }
}
