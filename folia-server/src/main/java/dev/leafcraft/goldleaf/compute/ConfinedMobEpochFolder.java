package dev.leafcraft.goldleaf.compute;

import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Confined-mob epoch folding state machine with strict 4-precondition quiet-window entry and
 * {@code 0}-tick fail-open wakeup on block mutations, nearby entities, damage, player
 * interactions, or scheduled {@code Activity}/restock/gossip/age deadlines.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Defaults to {@code enabled = false} ({@link Config#defaults()}) so epoch folding remains
 *       explicitly opt-in until live soak verification signs off.</li>
 *   <li>Custom plugin {@link Mob} and {@link Goal} subclasses fail closed via
 *       {@link #isVanillaEligibleMobClass(Class)} and {@link #isVanillaEligibleGoalClass(Class)},
 *       verifying both package prefix ({@code net.minecraft.world.entity.}) and defining
 *       {@link ClassLoader} across the entire class hierarchy.</li>
 *   <li>All hot-path state lives in reusable per-mob {@link FoldState} instances with fixed
 *       {@code 3x3x3} ({@value #MAX_WATCHED_SECTIONS}-slot) primitive epoch storage so tick-thread
 *       checks allocate zero heap objects ({@code S-005}, {@code F-001}).</li>
 *   <li>Any {@link net.minecraft.world.level.chunk.LevelChunkSection#paper$getSectionEpoch()}
 *       change, external event, entity entry, damage/impulse, player interaction, or reached
 *       wakeup deadline immediately unfolds on tick {@code 0} ({@code S-001}, {@code S-004}).</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-038, ADR-131
 * @trace S-001, S-004, S-005, F-001
 */
@NullMarked
public final class ConfinedMobEpochFolder {

    /** Maximum number of watched chunk sections in a {@code 3x3x3} neighborhood. */
    public static final int MAX_WATCHED_SECTIONS = 27;

    private static final String VANILLA_ENTITY_PACKAGE_PREFIX = "net.minecraft.world.entity.";
    private static final @Nullable ClassLoader VANILLA_MOB_CLASS_LOADER = Mob.class.getClassLoader();
    private static final @Nullable ClassLoader VANILLA_GOAL_CLASS_LOADER = Goal.class.getClassLoader();

    private static final ClassValue<Boolean> VANILLA_ELIGIBLE_MOB_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return computeVanillaEligibleClass(type, Mob.class, VANILLA_MOB_CLASS_LOADER);
        }
    };

    private static final ClassValue<Boolean> VANILLA_ELIGIBLE_GOAL_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return computeVanillaEligibleClass(type, Goal.class, VANILLA_GOAL_CLASS_LOADER);
        }
    };

    /**
     * Immutable standalone configuration for confined-mob epoch folding.
     *
     * @param enabled whether confined-mob epoch folding is active (defaults to {@code false})
     * @param quietWindowTicks consecutive quiet ticks with unchanged neighborhood epochs before folding ({@code >= 1})
     * @param maxFoldedTicksBeforeAudit maximum ticks a mob may remain folded before a mandatory audit wakeup ({@code >= 1})
     */
    public record Config(boolean enabled, int quietWindowTicks, int maxFoldedTicksBeforeAudit) {
        public static final int DEFAULT_QUIET_WINDOW_TICKS = 40;
        public static final int DEFAULT_MAX_FOLDED_TICKS_BEFORE_AUDIT = 200;

        public Config {
            if (quietWindowTicks < 1) {
                throw new IllegalArgumentException(
                    "quietWindowTicks must be >= 1, got " + quietWindowTicks
                );
            }
            if (maxFoldedTicksBeforeAudit < 1) {
                throw new IllegalArgumentException(
                    "maxFoldedTicksBeforeAudit must be >= 1, got " + maxFoldedTicksBeforeAudit
                );
            }
        }

        public static Config defaults() {
            return new Config(false, DEFAULT_QUIET_WINDOW_TICKS, DEFAULT_MAX_FOLDED_TICKS_BEFORE_AUDIT);
        }
    }

    /**
     * Per-tick eligibility probe input for a candidate confined mob.
     *
     * @param vanillaMobAndGoals {@code true} only when the mob class and all registered goals/behaviors are vanilla with zero plugin overrides
     * @param zeroReachableMovementDegree {@code true} only when confined with zero reachable neighbor walk transitions, grounded/seated, zero velocity, and no mount/passengers
     * @param noHostilePlayerRedstoneOrMinecartTaint {@code true} only when no hostile mob, player, active redstone/piston, or minecart/boat is within watch radius
     * @param noActiveDamageFireOrEffects {@code true} only when not hurt, not on fire, not in fluid/powder snow, no active per-tick status effects, and not trading/in love/panicking
     * @param centerChunkX mob's current chunk X coordinate
     * @param centerChunkZ mob's current chunk Z coordinate
     * @param centerSectionY mob's current section Y index
     * @param watchedSectionEpochs up to {@value #MAX_WATCHED_SECTIONS} section epochs covering the {@code 3x3x3} neighborhood (null or empty fails closed)
     * @param nextScheduledWakeupTick earliest scheduled wakeup tick ({@link Long#MAX_VALUE} if none), clamped by {@code gameTime + maxFoldedTicksBeforeAudit}
     */
    public record MobEligibilityInput(
        boolean vanillaMobAndGoals,
        boolean zeroReachableMovementDegree,
        boolean noHostilePlayerRedstoneOrMinecartTaint,
        boolean noActiveDamageFireOrEffects,
        int centerChunkX,
        int centerChunkZ,
        int centerSectionY,
        int @Nullable [] watchedSectionEpochs,
        long nextScheduledWakeupTick
    ) {
        /** Returns {@code true} iff all 4 strict folding preconditions hold. */
        public boolean allPreconditionsMet() {
            return this.vanillaMobAndGoals
                && this.zeroReachableMovementDegree
                && this.noHostilePlayerRedstoneOrMinecartTaint
                && this.noActiveDamageFireOrEffects;
        }

        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof MobEligibilityInput other
                && this.vanillaMobAndGoals == other.vanillaMobAndGoals
                && this.zeroReachableMovementDegree == other.zeroReachableMovementDegree
                && this.noHostilePlayerRedstoneOrMinecartTaint == other.noHostilePlayerRedstoneOrMinecartTaint
                && this.noActiveDamageFireOrEffects == other.noActiveDamageFireOrEffects
                && this.centerChunkX == other.centerChunkX
                && this.centerChunkZ == other.centerChunkZ
                && this.centerSectionY == other.centerSectionY
                && this.nextScheduledWakeupTick == other.nextScheduledWakeupTick
                && Arrays.equals(this.watchedSectionEpochs, other.watchedSectionEpochs));
        }

        @Override
        public int hashCode() {
            int result = Boolean.hashCode(this.vanillaMobAndGoals);
            result = 31 * result + Boolean.hashCode(this.zeroReachableMovementDegree);
            result = 31 * result + Boolean.hashCode(this.noHostilePlayerRedstoneOrMinecartTaint);
            result = 31 * result + Boolean.hashCode(this.noActiveDamageFireOrEffects);
            result = 31 * result + Integer.hashCode(this.centerChunkX);
            result = 31 * result + Integer.hashCode(this.centerChunkZ);
            result = 31 * result + Integer.hashCode(this.centerSectionY);
            result = 31 * result + Arrays.hashCode(this.watchedSectionEpochs);
            result = 31 * result + Long.hashCode(this.nextScheduledWakeupTick);
            return result;
        }

        @Override
        public String toString() {
            return "MobEligibilityInput[chunk=(" + this.centerChunkX + "," + this.centerChunkZ
                + "), sectionY=" + this.centerSectionY
                + ", watchedSectionEpochs=" + Arrays.toString(this.watchedSectionEpochs)
                + ", nextScheduledWakeupTick=" + this.nextScheduledWakeupTick + "]";
        }
    }

    /**
     * Immutable point-in-time inspection snapshot of a mob's {@link FoldState}.
     *
     * @param centerChunkX captured chunk X coordinate
     * @param centerChunkZ captured chunk Z coordinate
     * @param watchedSectionEpochs defensive copy of the frozen {@code 3x3x3} section epochs
     * @param nextScheduledWakeupTick exact game tick at which the mob must wake
     * @param folded whether the mob was folded when the snapshot was captured
     */
    public record FoldSnapshot(
        int centerChunkX,
        int centerChunkZ,
        int[] watchedSectionEpochs,
        long nextScheduledWakeupTick,
        boolean folded
    ) {
        public FoldSnapshot {
            watchedSectionEpochs = watchedSectionEpochs == null
                ? new int[0]
                : watchedSectionEpochs.clone();
        }

        @Override
        public int[] watchedSectionEpochs() {
            return this.watchedSectionEpochs.clone();
        }

        int watchedEpochCount() {
            return this.watchedSectionEpochs.length;
        }

        boolean matchesWatchedEpochs(final int[] currentSectionEpochs) {
            if (currentSectionEpochs.length != this.watchedSectionEpochs.length) {
                return false;
            }
            for (int i = 0; i < this.watchedSectionEpochs.length; i++) {
                if (currentSectionEpochs[i] != this.watchedSectionEpochs[i]) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof FoldSnapshot other)) {
                return false;
            }
            return this.centerChunkX == other.centerChunkX
                && this.centerChunkZ == other.centerChunkZ
                && this.nextScheduledWakeupTick == other.nextScheduledWakeupTick
                && this.folded == other.folded
                && Arrays.equals(this.watchedSectionEpochs, other.watchedSectionEpochs);
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(this.centerChunkX);
            result = 31 * result + Integer.hashCode(this.centerChunkZ);
            result = 31 * result + Arrays.hashCode(this.watchedSectionEpochs);
            result = 31 * result + Long.hashCode(this.nextScheduledWakeupTick);
            result = 31 * result + Boolean.hashCode(this.folded);
            return result;
        }

        @Override
        public String toString() {
            return "FoldSnapshot[centerChunkX=" + this.centerChunkX
                + ", centerChunkZ=" + this.centerChunkZ
                + ", watchedSectionEpochs=" + Arrays.toString(this.watchedSectionEpochs)
                + ", nextScheduledWakeupTick=" + this.nextScheduledWakeupTick
                + ", folded=" + this.folded + "]";
        }
    }

    /**
     * Reusable per-mob mutable state for zero-allocation hot-path folding and wakeup checks.
     */
    public static final class FoldState {
        private boolean folded;
        private int quietTicks;
        private int centerChunkX;
        private int centerChunkZ;
        private int centerSectionY;
        private final int[] watchedSectionEpochs = new int[MAX_WATCHED_SECTIONS];
        private int watchedSectionCount;
        private long nextScheduledWakeupTick;
        private long foldedAtGameTime;

        public boolean isFolded() {
            return this.folded;
        }

        public int quietTicks() {
            return this.quietTicks;
        }

        public int centerChunkX() {
            return this.centerChunkX;
        }

        public int centerChunkZ() {
            return this.centerChunkZ;
        }

        public int centerSectionY() {
            return this.centerSectionY;
        }

        public int watchedSectionCount() {
            return this.watchedSectionCount;
        }

        public int watchedEpochAt(final int index) {
            if (index < 0 || index >= this.watchedSectionCount) {
                throw new IndexOutOfBoundsException(
                    "Watched section index " + index + " out of bounds for length " + this.watchedSectionCount
                );
            }
            return this.watchedSectionEpochs[index];
        }

        public long nextScheduledWakeupTick() {
            return this.nextScheduledWakeupTick;
        }

        public long foldedAtGameTime() {
            return this.foldedAtGameTime;
        }

        /** Captures an immutable {@link FoldSnapshot} view of this state. */
        public FoldSnapshot snapshot() {
            final int[] copy = Arrays.copyOf(this.watchedSectionEpochs, this.watchedSectionCount);
            return new FoldSnapshot(
                this.centerChunkX,
                this.centerChunkZ,
                copy,
                this.nextScheduledWakeupTick,
                this.folded
            );
        }

        /** Unfolds immediately and clears the quiet-window streak and frozen epoch fingerprint. */
        public void reset() {
            this.folded = false;
            this.quietTicks = 0;
            this.watchedSectionCount = 0;
            this.nextScheduledWakeupTick = 0L;
            this.foldedAtGameTime = 0L;
        }

        void captureBaseline(
            final int chunkX,
            final int chunkZ,
            final int sectionY,
            final int[] epochs,
            final int epochCount
        ) {
            this.centerChunkX = chunkX;
            this.centerChunkZ = chunkZ;
            this.centerSectionY = sectionY;
            this.watchedSectionCount = epochCount;
            System.arraycopy(epochs, 0, this.watchedSectionEpochs, 0, epochCount);
        }

        boolean matchesCenterAndEpochs(
            final int chunkX,
            final int chunkZ,
            final int sectionY,
            final int[] epochs,
            final int epochCount
        ) {
            if (this.centerChunkX != chunkX
                || this.centerChunkZ != chunkZ
                || this.centerSectionY != sectionY) {
                return false;
            }
            return this.matchesWatchedEpochs(epochs, epochCount);
        }

        boolean matchesWatchedEpochs(final int[] currentSectionEpochs) {
            return this.matchesWatchedEpochs(currentSectionEpochs, currentSectionEpochs.length);
        }

        boolean matchesWatchedEpochs(final int[] currentSectionEpochs, final int epochCount) {
            if (epochCount != this.watchedSectionCount) {
                return false;
            }
            for (int i = 0; i < this.watchedSectionCount; i++) {
                if (currentSectionEpochs[i] != this.watchedSectionEpochs[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    private final Config config;
    private final AtomicLong foldedTransitions = new AtomicLong();
    private final AtomicLong scheduledWakeups = new AtomicLong();
    private final AtomicLong immediateEventWakeups = new AtomicLong();
    private final AtomicLong epochMutationWakeups = new AtomicLong();

    public ConfinedMobEpochFolder() {
        this(Config.defaults());
    }

    public ConfinedMobEpochFolder(final Config config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    public Config config() {
        return this.config;
    }

    /**
     * Returns {@code true} iff {@code mobClass} is a concrete vanilla {@link Mob} class under
     * {@code net.minecraft.world.entity.*} loaded by the same {@link ClassLoader} as {@link Mob},
     * with no custom plugin or synthetic/proxy subclasses anywhere in its inheritance chain.
     */
    public static boolean isVanillaEligibleMobClass(final @Nullable Class<?> mobClass) {
        if (mobClass == null) {
            return false;
        }
        return VANILLA_ELIGIBLE_MOB_CACHE.get(mobClass);
    }

    /**
     * Returns {@code true} iff {@code goalClass} is a concrete vanilla {@link Goal} class under
     * {@code net.minecraft.world.entity.*} loaded by the same {@link ClassLoader} as {@link Goal}.
     */
    public static boolean isVanillaEligibleGoalClass(final @Nullable Class<?> goalClass) {
        if (goalClass == null) {
            return false;
        }
        return VANILLA_ELIGIBLE_GOAL_CACHE.get(goalClass);
    }

    private static boolean computeVanillaEligibleClass(
        final Class<?> type,
        final Class<?> requiredBase,
        final @Nullable ClassLoader expectedLoader
    ) {
        if (!requiredBase.isAssignableFrom(type)
            || type == requiredBase
            || type.isInterface()
            || Modifier.isAbstract(type.getModifiers())
            || type.isSynthetic()
            || type.isAnonymousClass()
            || type.isLocalClass()
            || Proxy.isProxyClass(type)) {
            return false;
        }
        Class<?> current = type;
        while (current != null && current != requiredBase) {
            if (current.getClassLoader() != expectedLoader) {
                return false;
            }
            final String name = current.getName();
            if (!name.startsWith(VANILLA_ENTITY_PACKAGE_PREFIX)) {
                return false;
            }
            current = current.getSuperclass();
        }
        return current == requiredBase;
    }

    /**
     * Computes the exact earliest scheduled wakeup tick {@code > gameTime} across Activity
     * schedule, restock, gossip decay, and age/breeding deadlines, clamped to
     * {@code gameTime + maxFoldedTicksBeforeAudit} without signed {@code long} overflow.
     *
     * <p>If any scheduled event tick is {@code <= gameTime} (due now or overdue), returns
     * {@code gameTime} so the mob wakes immediately on tick {@code 0}.</p>
     */
    public static long computeNextScheduledWakeupTick(
        final long gameTime,
        final int maxFoldedTicksBeforeAudit,
        final long nextActivityBoundaryTick,
        final long nextRestockTick,
        final long nextGossipDecayTick,
        final long nextAgeOrBreedTick
    ) {
        if (maxFoldedTicksBeforeAudit < 1) {
            throw new IllegalArgumentException(
                "maxFoldedTicksBeforeAudit must be >= 1, got " + maxFoldedTicksBeforeAudit
            );
        }
        if (nextActivityBoundaryTick <= gameTime
            || nextRestockTick <= gameTime
            || nextGossipDecayTick <= gameTime
            || nextAgeOrBreedTick <= gameTime) {
            return gameTime;
        }
        long earliest = addClamped(gameTime, maxFoldedTicksBeforeAudit);
        if (nextActivityBoundaryTick < earliest) {
            earliest = nextActivityBoundaryTick;
        }
        if (nextRestockTick < earliest) {
            earliest = nextRestockTick;
        }
        if (nextGossipDecayTick < earliest) {
            earliest = nextGossipDecayTick;
        }
        if (nextAgeOrBreedTick < earliest) {
            earliest = nextAgeOrBreedTick;
        }
        return earliest;
    }

    /**
     * Evaluates a mob's 4 strict preconditions and {@code 3x3x3} section-epoch stability for
     * {@code gameTime}, advancing the quiet streak and transitioning {@code state} into the folded
     * regime once {@link Config#quietWindowTicks()} consecutive quiet ticks have elapsed.
     *
     * @return {@code true} iff {@code state} is folded after evaluation
     */
    public boolean evaluateAndMaybeFold(
        final FoldState state,
        final MobEligibilityInput input,
        final long gameTime
    ) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(input, "input");
        final int[] epochs = input.watchedSectionEpochs();
        return this.evaluateAndMaybeFoldZeroAlloc(
            state,
            input.vanillaMobAndGoals(),
            input.zeroReachableMovementDegree(),
            input.noHostilePlayerRedstoneOrMinecartTaint(),
            input.noActiveDamageFireOrEffects(),
            input.centerChunkX(),
            input.centerChunkZ(),
            input.centerSectionY(),
            epochs,
            epochs != null ? epochs.length : 0,
            input.nextScheduledWakeupTick(),
            gameTime
        );
    }

    /**
     * Zero-allocation overload of {@link #evaluateAndMaybeFold(FoldState, MobEligibilityInput, long)}
     * accepting a caller-owned scratch epoch array ({@code goldleaf-ADR-038}, {@code S-005}).
     */
    public boolean evaluateAndMaybeFoldZeroAlloc(
        final FoldState state,
        final boolean vanillaMobAndGoals,
        final boolean zeroReachableMovementDegree,
        final boolean noHostilePlayerRedstoneOrMinecartTaint,
        final boolean noActiveDamageFireOrEffects,
        final int centerChunkX,
        final int centerChunkZ,
        final int centerSectionY,
        final int @Nullable [] epochs,
        final int epochCount,
        final long nextScheduledWakeupTick,
        final long gameTime
    ) {
        Objects.requireNonNull(state, "state");

        if (!this.config.enabled()) {
            state.reset();
            return false;
        }
        if (!(vanillaMobAndGoals
            && zeroReachableMovementDegree
            && noHostilePlayerRedstoneOrMinecartTaint
            && noActiveDamageFireOrEffects)
            || epochs == null
            || epochCount <= 0
            || epochCount > MAX_WATCHED_SECTIONS
            || epochCount > epochs.length) {
            state.reset();
            return false;
        }

        final long maxAuditTick = addClamped(gameTime, this.config.maxFoldedTicksBeforeAudit());
        final long effectiveWakeup = Math.min(nextScheduledWakeupTick, maxAuditTick);
        if (effectiveWakeup <= gameTime) {
            state.reset();
            return false;
        }

        if (state.folded) {
            if (gameTime >= state.nextScheduledWakeupTick) {
                state.reset();
                this.scheduledWakeups.incrementAndGet();
                return false;
            }
            if (!state.matchesCenterAndEpochs(
                centerChunkX,
                centerChunkZ,
                centerSectionY,
                epochs,
                epochCount
            )) {
                state.reset();
                this.epochMutationWakeups.incrementAndGet();
                return false;
            }
            if (effectiveWakeup < state.nextScheduledWakeupTick) {
                state.nextScheduledWakeupTick = effectiveWakeup;
            }
            return true;
        }

        if (state.quietTicks == 0) {
            state.captureBaseline(
                centerChunkX,
                centerChunkZ,
                centerSectionY,
                epochs,
                epochCount
            );
            state.quietTicks = 1;
        } else if (!state.matchesCenterAndEpochs(
            centerChunkX,
            centerChunkZ,
            centerSectionY,
            epochs,
            epochCount
        )) {
            state.reset();
            return false;
        } else if (state.quietTicks < Integer.MAX_VALUE) {
            state.quietTicks++;
        }

        if (state.quietTicks >= this.config.quietWindowTicks()) {
            state.folded = true;
            state.foldedAtGameTime = gameTime;
            state.nextScheduledWakeupTick = effectiveWakeup;
            this.foldedTransitions.incrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * {@code 0}-tick fail-open wakeup guard checked before skipping a folded mob's tick.
     *
     * <p>Clears {@code folded = false} and resets the quiet streak immediately whenever folding is
     * disabled, the mob is not folded, an external event or nearby entity occurred, {@code gameTime}
     * reached the scheduled wakeup tick, or any watched {@code 3x3x3} section epoch changed.</p>
     *
     * @return {@code true} if the mob must wake and execute its full vanilla tick immediately
     */
    public boolean shouldWakeImmediately(
        final FoldState state,
        final int @Nullable [] currentSectionEpochs,
        final boolean externalEventOrEntityNearby,
        final long gameTime
    ) {
        Objects.requireNonNull(state, "state");

        if (!this.config.enabled()) {
            if (state.folded || state.quietTicks > 0) {
                state.reset();
            }
            return true;
        }
        if (!state.folded) {
            return true;
        }
        if (externalEventOrEntityNearby) {
            state.reset();
            this.immediateEventWakeups.incrementAndGet();
            return true;
        }
        if (gameTime >= state.nextScheduledWakeupTick) {
            state.reset();
            this.scheduledWakeups.incrementAndGet();
            return true;
        }
        if (currentSectionEpochs == null || !state.matchesWatchedEpochs(currentSectionEpochs)) {
            state.reset();
            this.epochMutationWakeups.incrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * Pure read-only {@code 0}-tick wakeup check against an immutable {@link FoldSnapshot}.
     */
    public boolean shouldWakeImmediately(
        final @Nullable FoldSnapshot snapshot,
        final int @Nullable [] currentSectionEpochs,
        final boolean externalEventOrEntityNearby,
        final long gameTime
    ) {
        if (!this.config.enabled() || snapshot == null || !snapshot.folded()) {
            return true;
        }
        if (externalEventOrEntityNearby) {
            return true;
        }
        if (gameTime >= snapshot.nextScheduledWakeupTick()) {
            return true;
        }
        if (currentSectionEpochs == null
            || currentSectionEpochs.length != snapshot.watchedEpochCount()) {
            return true;
        }
        return !snapshot.matchesWatchedEpochs(currentSectionEpochs);
    }

    /**
     * Explicit {@code 0}-tick wakeup hook for block/trapdoor/piston mutations. Idempotent, O(1),
     * zero-allocation.
     *
     * @return {@code true} if {@code state} transitioned from folded to awake
     */
    public boolean wakeOnBlockMutation(final FoldState state) {
        Objects.requireNonNull(state, "state");
        final boolean wasFolded = state.folded;
        state.reset();
        if (wasFolded) {
            this.epochMutationWakeups.incrementAndGet();
        }
        return wasFolded;
    }

    /**
     * Explicit {@code 0}-tick wakeup hook for entity/hostile/player/minecart entry into watch
     * radius. Idempotent, O(1), zero-allocation.
     *
     * @return {@code true} if {@code state} transitioned from folded to awake
     */
    public boolean wakeOnEntityEntry(final FoldState state) {
        Objects.requireNonNull(state, "state");
        final boolean wasFolded = state.folded;
        state.reset();
        if (wasFolded) {
            this.immediateEventWakeups.incrementAndGet();
        }
        return wasFolded;
    }

    /**
     * Explicit {@code 0}-tick wakeup hook for damage, knockback, or velocity impulses. Idempotent,
     * O(1), zero-allocation.
     *
     * @return {@code true} if {@code state} transitioned from folded to awake
     */
    public boolean wakeOnDamageOrImpulse(final FoldState state) {
        Objects.requireNonNull(state, "state");
        final boolean wasFolded = state.folded;
        state.reset();
        if (wasFolded) {
            this.immediateEventWakeups.incrementAndGet();
        }
        return wasFolded;
    }

    /**
     * Explicit {@code 0}-tick wakeup hook for player interactions (trading, right-click, naming,
     * leash, etc.). Idempotent, O(1), zero-allocation.
     *
     * @return {@code true} if {@code state} transitioned from folded to awake
     */
    public boolean wakeOnPlayerInteraction(final FoldState state) {
        Objects.requireNonNull(state, "state");
        final boolean wasFolded = state.folded;
        state.reset();
        if (wasFolded) {
            this.immediateEventWakeups.incrementAndGet();
        }
        return wasFolded;
    }

    public long foldedTransitions() {
        return this.foldedTransitions.get();
    }

    public long scheduledWakeups() {
        return this.scheduledWakeups.get();
    }

    public long immediateEventWakeups() {
        return this.immediateEventWakeups.get();
    }

    public long epochMutationWakeups() {
        return this.epochMutationWakeups.get();
    }

    private static long addClamped(final long base, final int delta) {
        if (delta <= 0) {
            return base;
        }
        return (Long.MAX_VALUE - base) <= (long) delta ? Long.MAX_VALUE : base + (long) delta;
    }
}
