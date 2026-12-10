package dev.leafcraft.goldleaf.compute;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import io.papermc.paper.configuration.WorldConfiguration;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.control.LookControl;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.ai.goal.ClimbOnTopOfPowderSnowGoal;
import net.minecraft.world.entity.ai.goal.FleeSunGoal;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.goal.FollowParentGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.LeapAtTargetGoal;
import net.minecraft.world.entity.ai.goal.LookAtTradingPlayerGoal;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import net.minecraft.world.entity.ai.goal.MoveTowardsTargetGoal;
import net.minecraft.world.entity.ai.goal.OcelotAttackGoal;
import net.minecraft.world.entity.ai.goal.PanicGoal;
import net.minecraft.world.entity.ai.goal.RangedAttackGoal;
import net.minecraft.world.entity.ai.goal.RangedBowAttackGoal;
import net.minecraft.world.entity.ai.goal.RangedCrossbowAttackGoal;
import net.minecraft.world.entity.ai.goal.SwellGoal;
import net.minecraft.world.entity.ai.goal.TradeWithPlayerGoal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.ai.goal.target.HurtByTargetGoal;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.sensing.Sensing;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.monster.illager.Pillager;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.schedule.Activity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Parity tests verifying pure-CPU {@link CpuBrainGate} and {@link GoalSelectorBitmaskGate}
 * against vanilla {@link Brain} and {@link GoalSelector} across standard, stateful, and custom
 * plugin {@link BehaviorControl}/{@link Goal} subclasses ({@code goldleaf-ADR-038},
 * {@code ADR-131}).
 */
class CpuBrainAndGoalGateParityTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // -------------------------------------------------------------------------
    // CpuBrainGate parity tests
    // -------------------------------------------------------------------------

    private static final class RecordingBehavior extends Behavior<LivingEntity> {
        private final String id;
        private final List<String> trace;
        private final boolean stayRunning;
        private final int maxTicks;
        private int ticks;

        RecordingBehavior(
            final String id,
            final Map<MemoryModuleType<?>, MemoryStatus> entryCondition,
            final List<String> trace,
            final boolean stayRunning,
            final int maxTicks
        ) {
            super(entryCondition, 200, 200);
            this.id = id;
            this.trace = trace;
            this.stayRunning = stayRunning;
            this.maxTicks = maxTicks;
        }

        @Override
        protected void start(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            this.ticks = 0;
            this.trace.add("start:" + this.id + "@" + gameTime);
        }

        @Override
        protected boolean canStillUse(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            return this.stayRunning && this.ticks < this.maxTicks;
        }

        @Override
        protected void tick(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            this.ticks++;
            this.trace.add("tick:" + this.id + "@" + gameTime);
        }

        @Override
        protected void stop(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            this.trace.add("stop:" + this.id + "@" + gameTime);
        }
    }

    /**
     * Simulates a priority-0 OneShot that mutates Brain memories mid-tick (both setting and erasing
     * memories), verifying CpuBrainGate refreshes live bitmasks before lower-priority slots.
     */
    private static final class MemoryMutatingOneShot extends OneShot<LivingEntity> {
        private final String id;
        private final List<String> trace;
        private final MemoryModuleType<Object> memoryToSet;
        private final MemoryModuleType<Object> memoryToErase;

        MemoryMutatingOneShot(
            final String id,
            final List<String> trace,
            final MemoryModuleType<Object> memoryToSet,
            final MemoryModuleType<Object> memoryToErase
        ) {
            this.id = id;
            this.trace = trace;
            this.memoryToSet = memoryToSet;
            this.memoryToErase = memoryToErase;
        }

        @Override
        public boolean trigger(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            if (gameTime % 3L == 0L) {
                entity.getBrain().setMemory(this.memoryToSet, "set@" + gameTime);
                entity.getBrain().eraseMemory(this.memoryToErase);
                this.trace.add("oneshot:" + this.id + "@" + gameTime);
                return true;
            }
            return false;
        }

        @Override
        public Set<MemoryModuleType<?>> getRequiredMemories() {
            return Set.of(this.memoryToSet, this.memoryToErase);
        }
    }

    /**
     * Custom plugin Behavior subclass that overrides {@code hasRequiredMemories} to return
     * {@code true} even when declared {@code entryCondition} memories are absent.
     */
    private static final class PluginCustomMemoryOverrideBehavior extends Behavior<LivingEntity> {
        private final String id;
        private final List<String> trace;

        PluginCustomMemoryOverrideBehavior(
            final String id,
            final Map<MemoryModuleType<?>, MemoryStatus> declaredCondition,
            final List<String> trace
        ) {
            super(declaredCondition, 200, 200);
            this.id = id;
            this.trace = trace;
        }

        @Override
        protected boolean hasRequiredMemories(final LivingEntity body) {
            return true;
        }

        @Override
        protected void start(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            this.trace.add("plugin-override-start:" + this.id + "@" + gameTime);
        }

        @Override
        protected void stop(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            this.trace.add("plugin-override-stop:" + this.id + "@" + gameTime);
        }
    }

    /**
     * Custom plugin BehaviorControl that does not extend {@link Behavior}.
     */
    private static final class PluginRawBehaviorControl implements BehaviorControl<LivingEntity> {
        private final String id;
        private final List<String> trace;
        private Behavior.Status status = Behavior.Status.STOPPED;

        PluginRawBehaviorControl(final String id, final List<String> trace) {
            this.id = id;
            this.trace = trace;
        }

        @Override
        public Behavior.Status getStatus() {
            return this.status;
        }

        @Override
        public boolean tryStart(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            if (gameTime % 4L == 1L) {
                this.status = Behavior.Status.RUNNING;
                this.trace.add("plugin-raw-start:" + this.id + "@" + gameTime);
                return true;
            }
            return false;
        }

        @Override
        public void tickOrStop(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            this.trace.add("plugin-raw-tick:" + this.id + "@" + gameTime);
            this.doStop(level, entity, gameTime);
        }

        @Override
        public void doStop(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            this.status = Behavior.Status.STOPPED;
            this.trace.add("plugin-raw-stop:" + this.id + "@" + gameTime);
        }

        @Override
        public String debugString() {
            return this.id;
        }

        @Override
        public Set<MemoryModuleType<?>> getRequiredMemories() {
            return Set.of();
        }
    }

    private static ServerLevel mockServerLevel() {
        final ServerLevel level = mock(ServerLevel.class);
        final WorldConfiguration worldConfig = mock(WorldConfiguration.class);
        worldConfig.tickRates = worldConfig.new TickRates();
        worldConfig.entities = worldConfig.new Entities();
        worldConfig.entities.behavior = worldConfig.entities.new Behavior();
        when(level.paperConfig()).thenReturn(worldConfig);
        when(level.getRandom()).thenReturn(RandomSource.create(12345L));
        return level;
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void cpuBrainGateMatchesReferenceBrainLockstepAcrossMemoriesActivitiesOverflowAndPlugins() {
        assertFalse(
            EntitySlabTickCoordinator.isEnabled(),
            "CpuBrainGate parity test must run with GPU/EntitySlabTickCoordinator disabled"
        );
        assertTrue(CpuBrainGate.Config.defaults().enabled(), "CpuBrainGate must default enabled on CPU");

        // Ensure memories span both low (<64) and high (64..127) bit words regardless of prior JVM test order
        final List<MemoryModuleType<Object>> pool = new ArrayList<>();
        MemoryModuleType<Object> memPresentLow = null;
        MemoryModuleType<Object> memAbsentLow = null;
        MemoryModuleType<Object> memRegistered = null;
        MemoryModuleType<Object> memHighPresent = null;
        for (final MemoryModuleType<?> existing : net.minecraft.core.registries.BuiltInRegistries.MEMORY_MODULE_TYPE) {
            final int bit = BrainBitmaskCompiler.bitIndexFor(existing);
            final MemoryModuleType<Object> m = (MemoryModuleType<Object>) existing;
            if (bit >= 0 && bit < 64) {
                if (memPresentLow == null) {
                    memPresentLow = m;
                } else if (memAbsentLow == null) {
                    memAbsentLow = m;
                } else if (memRegistered == null) {
                    memRegistered = m;
                }
            } else if (bit >= 64 && memHighPresent == null) {
                memHighPresent = m;
            }
        }
        for (int i = 0; i < 128 && (memPresentLow == null || memAbsentLow == null || memRegistered == null || memHighPresent == null); i++) {
            final MemoryModuleType<Object> m = new MemoryModuleType<>(Optional.empty());
            pool.add(m);
            final int bit = BrainBitmaskCompiler.bitIndexFor(m);
            if (bit >= 0 && bit < 64) {
                if (memPresentLow == null) {
                    memPresentLow = m;
                } else if (memAbsentLow == null) {
                    memAbsentLow = m;
                } else if (memRegistered == null) {
                    memRegistered = m;
                }
            } else if (bit >= 64 && memHighPresent == null) {
                memHighPresent = m;
            }
        }
        assertTrue(memHighPresent != null, "Expected a high-word [64..127] MemoryModuleType");
        if (memPresentLow == null) {
            memPresentLow = pool.isEmpty() ? new MemoryModuleType<>(Optional.empty()) : pool.get(0);
        }
        if (memAbsentLow == null) {
            memAbsentLow = pool.size() > 1 ? pool.get(1) : new MemoryModuleType<>(Optional.empty());
        }
        if (memRegistered == null) {
            memRegistered = pool.size() > 2 ? pool.get(2) : new MemoryModuleType<>(Optional.empty());
        }

        final ServerLevel mockLevel = mockServerLevel();

        final List<String> refTrace = new ArrayList<>();
        final List<String> cpuTrace = new ArrayList<>();

        final Brain<LivingEntity> refBrain = new Brain<>();
        final Brain<LivingEntity> cpuBrain = new Brain<>();

        final LivingEntity refBody = mock(LivingEntity.class);
        final LivingEntity cpuBody = mock(LivingEntity.class);
        when(refBody.getBrain()).thenReturn((Brain) refBrain);
        when(cpuBody.getBrain()).thenReturn((Brain) cpuBrain);

        final Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> refTable =
            populateBehaviorTable(refBrain, refTrace, memPresentLow, memAbsentLow, memRegistered, memHighPresent);
        final Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> cpuTable =
            populateBehaviorTable(cpuBrain, cpuTrace, memPresentLow, memAbsentLow, memRegistered, memHighPresent);

        // Register all memories on both Brains via setActiveActivity / addActivity
        final BrainBitmaskCompiler.CompiledBrainLayout<LivingEntity> cpuLayout =
            BrainBitmaskCompiler.compile(cpuTable, Behavior::goldleafEntryCondition);
        assertTrue(cpuLayout.count == EntityComputeSlab.MAX_BEHAVIORS && !cpuLayout.overflowBehaviors.isEmpty(),
            "Layout must exercise both compiled [0..63] slots and >64 overflow behaviors");

        final Set<Activity> activeActivities = new LinkedHashSet<>(Set.of(Activity.CORE, Activity.IDLE));
        final Random rng = new Random(0xC0FFEE1337L);

        for (long tick = 0; tick < 30; tick++) {
            // Mutate memories identically on both Brains before each tick
            if (rng.nextBoolean()) {
                refBrain.setMemory(memAbsentLow, "block-" + tick);
                cpuBrain.setMemory(memAbsentLow, "block-" + tick);
            } else {
                refBrain.eraseMemory(memAbsentLow);
                cpuBrain.eraseMemory(memAbsentLow);
            }
            if (tick % 2 == 0) {
                refBrain.setMemory(memHighPresent, "high-" + tick);
                cpuBrain.setMemory(memHighPresent, "high-" + tick);
            } else {
                refBrain.eraseMemory(memHighPresent);
                cpuBrain.eraseMemory(memHighPresent);
            }
            refBrain.eraseMemory(memPresentLow);
            cpuBrain.eraseMemory(memPresentLow);

            // Switch non-core activity periodically
            if (tick == 12) {
                activeActivities.remove(Activity.IDLE);
                activeActivities.add(Activity.WORK);
            } else if (tick == 22) {
                activeActivities.remove(Activity.WORK);
                activeActivities.add(Activity.IDLE);
            }

            // Reference vanilla startEachNonRunningBehavior + tickEachRunningBehavior
            for (final Map<Activity, Set<BehaviorControl<? super LivingEntity>>> byActivity : refTable.values()) {
                for (final Map.Entry<Activity, Set<BehaviorControl<? super LivingEntity>>> entry : byActivity.entrySet()) {
                    if (activeActivities.contains(entry.getKey())) {
                        for (final BehaviorControl<? super LivingEntity> behavior : entry.getValue()) {
                            if (behavior.getStatus() == Behavior.Status.STOPPED) {
                                behavior.tryStart(mockLevel, refBody, tick);
                            }
                        }
                    }
                }
            }
            final List<BehaviorControl<? super LivingEntity>> refRunning = new ArrayList<>();
            for (final Map<Activity, Set<BehaviorControl<? super LivingEntity>>> byActivity : refTable.values()) {
                for (final Set<BehaviorControl<? super LivingEntity>> set : byActivity.values()) {
                    for (final BehaviorControl<? super LivingEntity> behavior : set) {
                        if (behavior.getStatus() == Behavior.Status.RUNNING) {
                            refRunning.add(behavior);
                        }
                    }
                }
            }
            for (final BehaviorControl<? super LivingEntity> behavior : refRunning) {
                behavior.tickOrStop(mockLevel, refBody, tick);
            }

            // Pure-CPU CpuBrainGate path: alternate snapshot and live-Brain overloads across ticks
            if ((tick & 1L) == 0L) {
                CpuBrainGate.startNonRunning(
                    cpuLayout,
                    activeActivities,
                    cpuBrain.goldleafPresent0(),
                    cpuBrain.goldleafPresent1(),
                    mockLevel,
                    cpuBody,
                    tick
                );
            } else {
                CpuBrainGate.startNonRunning(
                    cpuBrain,
                    cpuLayout,
                    activeActivities,
                    mockLevel,
                    cpuBody,
                    tick
                );
            }
            assertEquals(
                !refRunning.isEmpty(),
                CpuBrainGate.hasRunningBehaviors(cpuLayout),
                "hasRunningBehaviors parity mismatch at tick " + tick
            );
            CpuBrainGate.tickRunning(cpuLayout, mockLevel, cpuBody, tick);

            assertEquals(refTrace, cpuTrace, "CpuBrainGate diverged from vanilla Brain at tick " + tick);
            assertEquals(refBrain.goldleafPresent0(), cpuBrain.goldleafPresent0(), "present0 mismatch at tick " + tick);
            assertEquals(refBrain.goldleafPresent1(), cpuBrain.goldleafPresent1(), "present1 mismatch at tick " + tick);
        }

        // Verify stopAllRunning parity
        for (final Map<Activity, Set<BehaviorControl<? super LivingEntity>>> byActivity : refTable.values()) {
            for (final Set<BehaviorControl<? super LivingEntity>> set : byActivity.values()) {
                for (final BehaviorControl<? super LivingEntity> behavior : set) {
                    if (behavior.getStatus() == Behavior.Status.RUNNING) {
                        behavior.doStop(mockLevel, refBody, 99L);
                    }
                }
            }
        }
        CpuBrainGate.stopAllRunning(cpuLayout, mockLevel, cpuBody, 99L);
        assertEquals(refTrace, cpuTrace, "stopAllRunning trace must match vanilla");
        assertFalse(CpuBrainGate.hasRunningBehaviors(cpuLayout));

        // Explicitly confirm the plugin Behavior overriding hasRequiredMemories DID start despite absent memory
        assertTrue(
            cpuTrace.stream().anyMatch(e -> e.startsWith("plugin-override-start:")),
            "Custom Behavior overriding hasRequiredMemories must bypass bitmask rejection"
        );
        assertTrue(
            cpuTrace.stream().anyMatch(e -> e.startsWith("plugin-raw-start:")),
            "Custom non-Behavior BehaviorControl must always execute"
        );
        assertTrue(
            cpuTrace.stream().anyMatch(e -> e.startsWith("start:needs-mutated-present@")),
            "Mid-tick memory mutation by priority-0 OneShot must immediately unlock priority-1 Behavior"
        );
    }

    private static Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> populateBehaviorTable(
        final Brain<LivingEntity> brain,
        final List<String> trace,
        final MemoryModuleType<Object> memPresentLow,
        final MemoryModuleType<Object> memAbsentLow,
        final MemoryModuleType<Object> memRegistered,
        final MemoryModuleType<Object> memHighPresent
    ) {
        final Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> table = new LinkedHashMap<>();

        final List<Pair<Integer, BehaviorControl<? super LivingEntity>>> corePairs = new ArrayList<>();
        // Priority 0: mutates memories mid-tick
        corePairs.add(Pair.of(0, new MemoryMutatingOneShot("mutator", trace, memPresentLow, memAbsentLow)));
        // Priority 1: depends on memory SET by priority-0 OneShot in the same tick
        corePairs.add(Pair.of(1, new RecordingBehavior(
            "needs-mutated-present",
            Map.of(memPresentLow, MemoryStatus.VALUE_PRESENT, memAbsentLow, MemoryStatus.VALUE_ABSENT),
            trace,
            true,
            2
        )));
        // Priority 1: depends on high-word memory [64..127] and REGISTERED check
        corePairs.add(Pair.of(1, new RecordingBehavior(
            "needs-high-word",
            Map.of(memHighPresent, MemoryStatus.VALUE_PRESENT, memRegistered, MemoryStatus.REGISTERED),
            trace,
            false,
            0
        )));
        // Priority 2: custom plugin Behavior overriding hasRequiredMemories despite unsatisfied entryCondition
        corePairs.add(Pair.of(2, new PluginCustomMemoryOverrideBehavior(
            "override-plugin",
            Map.of(memRegistered, MemoryStatus.VALUE_PRESENT),
            trace
        )));
        // Priority 2: custom raw BehaviorControl
        corePairs.add(Pair.of(2, new PluginRawBehaviorControl("raw-plugin", trace)));

        final List<Pair<Integer, BehaviorControl<? super LivingEntity>>> idlePairs = new ArrayList<>();
        // Pad past 64 behaviors to verify overflow path in CpuBrainGate
        for (int i = 0; i < 62; i++) {
            final Map<MemoryModuleType<?>, MemoryStatus> cond = (i % 2 == 0)
                ? Map.of(memHighPresent, MemoryStatus.VALUE_PRESENT)
                : Map.of(memAbsentLow, MemoryStatus.VALUE_ABSENT);
            idlePairs.add(Pair.of(3, new RecordingBehavior("idle-" + i, cond, trace, i == 61, 1)));
        }

        final List<Pair<Integer, BehaviorControl<? super LivingEntity>>> workPairs = List.of(
            Pair.of(1, new RecordingBehavior("work-only", Map.of(memRegistered, MemoryStatus.REGISTERED), trace, true, 1))
        );

        brain.addActivity(Activity.CORE, ImmutableList.copyOf(corePairs), ImmutableSet.of(), ImmutableSet.of());
        brain.addActivity(Activity.IDLE, ImmutableList.copyOf(idlePairs), ImmutableSet.of(), ImmutableSet.of());
        brain.addActivity(Activity.WORK, ImmutableList.copyOf(workPairs), ImmutableSet.of(), ImmutableSet.of());

        registerInTable(table, Activity.CORE, corePairs);
        registerInTable(table, Activity.IDLE, idlePairs);
        registerInTable(table, Activity.WORK, workPairs);
        return table;
    }

    private static void registerInTable(
        final Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> table,
        final Activity activity,
        final List<Pair<Integer, BehaviorControl<? super LivingEntity>>> pairs
    ) {
        for (final Pair<Integer, BehaviorControl<? super LivingEntity>> pair : pairs) {
            table.computeIfAbsent(pair.getFirst(), k -> new LinkedHashMap<>())
                .computeIfAbsent(activity, k -> new LinkedHashSet<>())
                .add(pair.getSecond());
        }
    }

    @Test
    void flatMemoryTableMatchesVanillaBrainMemorySemanticsIncludingOverflowAndExpiry() {
        final CpuBrainGate.FlatMemoryTable table = new CpuBrainGate.FlatMemoryTable();
        assertTrue(table.isEmpty());

        // Ensure we have low-word, high-word, and >128 overflow slots regardless of prior JVM test order
        MemoryModuleType<Object> lowMem = null;
        MemoryModuleType<Object> highMem = null;
        MemoryModuleType<Object> overflowMem = null;
        MemoryModuleType<Object> unregisteredMem = new MemoryModuleType<>(Optional.empty());
        for (final MemoryModuleType<?> existing : net.minecraft.core.registries.BuiltInRegistries.MEMORY_MODULE_TYPE) {
            final int bit = BrainBitmaskCompiler.bitIndexFor(existing);
            @SuppressWarnings("unchecked")
            final MemoryModuleType<Object> m = (MemoryModuleType<Object>) existing;
            if (bit >= 0 && bit < 64 && lowMem == null) {
                lowMem = m;
            } else if (bit >= 64 && highMem == null) {
                highMem = m;
            } else if (bit < 0 && overflowMem == null) {
                overflowMem = m;
            }
        }
        for (int i = 0; i < 140 && (highMem == null || overflowMem == null); i++) {
            final MemoryModuleType<Object> m = new MemoryModuleType<>(Optional.empty());
            final int bit = BrainBitmaskCompiler.bitIndexFor(m);
            if (bit >= 0 && bit < 64 && lowMem == null) {
                lowMem = m;
            } else if (bit >= 64 && highMem == null) {
                highMem = m;
            } else if (bit < 0 && overflowMem == null) {
                overflowMem = m;
            }
        }
        assertTrue(highMem != null && overflowMem != null);

        if (lowMem != null) {
            final var slotA = table.register(lowMem);
            assertSame(slotA, table.register(lowMem), "register must be idempotent");
        }
        table.register(highMem);
        table.register(overflowMem);

        assertThrows(IllegalStateException.class, () -> table.getSlot(unregisteredMem));
        assertNull(table.getSlotIfPresent(unregisteredMem));
        assertFalse(table.checkMemory(unregisteredMem, MemoryStatus.REGISTERED));

        assertTrue(table.checkMemory(highMem, MemoryStatus.REGISTERED));
        assertTrue(table.checkMemory(highMem, MemoryStatus.VALUE_ABSENT));
        assertFalse(table.checkMemory(highMem, MemoryStatus.VALUE_PRESENT));

        // Empty collection must normalize to null (vanilla Brain parity)
        table.setMemory(highMem, List.of());
        assertTrue(table.checkMemory(highMem, MemoryStatus.VALUE_ABSENT));
        assertEquals(0L, table.present1());

        // Expirable memory in high word + overflow slot
        table.setMemoryWithExpiry(highMem, "temp-high", 2L);
        table.setMemoryWithExpiry(overflowMem, "temp-overflow", 1L);
        assertTrue(table.checkMemory(highMem, MemoryStatus.VALUE_PRESENT));
        assertTrue(table.checkMemory(overflowMem, MemoryStatus.VALUE_PRESENT));
        final long highBitMask = 1L << (BrainBitmaskCompiler.bitIndexFor(highMem) - 64);
        assertEquals(highBitMask, table.present1() & highBitMask);

        // Tick 1: TTL decrements 2->1 and 1->0 (not yet expired until next tick, matching MemorySlot#tick)
        table.tickMemories();
        assertTrue(table.checkMemory(highMem, MemoryStatus.VALUE_PRESENT));
        assertTrue(table.checkMemory(overflowMem, MemoryStatus.VALUE_PRESENT));

        // Tick 2: overflowMem expires (ttl==0 -> clear), highMem decrements 1->0
        table.tickMemories();
        assertTrue(table.checkMemory(highMem, MemoryStatus.VALUE_PRESENT));
        assertTrue(table.checkMemory(overflowMem, MemoryStatus.VALUE_ABSENT));

        // Tick 3: highMem expires and clears its presence bit in present1
        table.clearDirty();
        table.tickMemories();
        assertTrue(table.checkMemory(highMem, MemoryStatus.VALUE_ABSENT));
        assertEquals(0L, table.present1() & highBitMask);
        assertEquals(highBitMask, table.dirty1() & highBitMask);

        // Verify hasMemoryValue, isMemoryValue, visitor, and clearMemories
        table.setMemory(highMem, "kept");
        assertTrue(table.hasMemoryValue(highMem));
        assertFalse(table.hasMemoryValue(overflowMem));
        assertFalse(table.hasMemoryValue(unregisteredMem));
        assertTrue(table.isMemoryValue(highMem, "kept"));
        assertFalse(table.isMemoryValue(highMem, "other"));
        assertTrue(table.isMemoryValue(overflowMem, null));
        assertFalse(table.isMemoryValue(unregisteredMem, null));
        final Map<MemoryModuleType<?>, Object> visited = new HashMap<>();
        table.forEach(new Brain.Visitor() {
            @Override
            public <U> void acceptEmpty(final MemoryModuleType<U> type) {
                visited.put(type, "<empty>");
            }

            @Override
            public <U> void accept(final MemoryModuleType<U> type, final U value) {
                visited.put(type, value);
            }

            @Override
            public <U> void accept(final MemoryModuleType<U> type, final U value, final long timeToLive) {
                visited.put(type, value);
            }
        });
        assertEquals("kept", visited.get(highMem));
        assertEquals("<empty>", visited.get(overflowMem));

        table.clearMemories();
        assertEquals(0L, table.present0());
        assertEquals(0L, table.present1());
        assertTrue(table.checkMemory(highMem, MemoryStatus.VALUE_ABSENT));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void cpuBrainGateFlatMemoryTableOverloadAndRunningSnapshotMatchVanillaSemantics() {
        final ServerLevel mockLevel = mockServerLevel();
        final MemoryModuleType<String> gateMem = new MemoryModuleType<>(Optional.empty());
        final CpuBrainGate.FlatMemoryTable flatMemories = new CpuBrainGate.FlatMemoryTable();
        flatMemories.register(gateMem);

        final List<String> trace = new ArrayList<>();
        final Brain<LivingEntity> backingBrain = new Brain<>();
        final LivingEntity body = mock(LivingEntity.class);
        when(body.getBrain()).thenReturn((Brain) backingBrain);

        final RecordingBehavior gatedBehavior = new RecordingBehavior(
            "flat-gated",
            Map.of(gateMem, MemoryStatus.VALUE_PRESENT),
            trace,
            true,
            5
        );
        // Behavior that starts a sibling behavior during tickOrStop to verify snapshot semantics
        final PluginRawBehaviorControl lateStarter = new PluginRawBehaviorControl("late-sibling", trace);
        final BehaviorControl<LivingEntity> tickMutator = new BehaviorControl<>() {
            private Behavior.Status status = Behavior.Status.STOPPED;

            @Override
            public Behavior.Status getStatus() {
                return this.status;
            }

            @Override
            public boolean tryStart(final ServerLevel level, final LivingEntity entity, final long gameTime) {
                this.status = Behavior.Status.RUNNING;
                trace.add("mutator-start@" + gameTime);
                return true;
            }

            @Override
            public void tickOrStop(final ServerLevel level, final LivingEntity entity, final long gameTime) {
                trace.add("mutator-tick@" + gameTime);
                // Start lateStarter mid-tick: vanilla getRunningBehaviors() snapshot must NOT tick it on this tick
                lateStarter.tryStart(level, entity, 1L);
            }

            @Override
            public void doStop(final ServerLevel level, final LivingEntity entity, final long gameTime) {
                this.status = Behavior.Status.STOPPED;
                trace.add("mutator-stop@" + gameTime);
            }

            @Override
            public String debugString() {
                return "tick-mutator";
            }

            @Override
            public Set<MemoryModuleType<?>> getRequiredMemories() {
                return Set.of();
            }
        };

        final Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> table = new LinkedHashMap<>();
        final Set<BehaviorControl<? super LivingEntity>> coreSet = new LinkedHashSet<>();
        coreSet.add(gatedBehavior);
        coreSet.add(tickMutator);
        coreSet.add(lateStarter);
        table.put(0, Map.of(Activity.CORE, coreSet));
        final BrainBitmaskCompiler.CompiledBrainLayout<LivingEntity> layout =
            BrainBitmaskCompiler.compile(table, Behavior::goldleafEntryCondition);
        final Set<Activity> active = Set.of(Activity.CORE);

        // Register memory on backingBrain so Behavior#hasRequiredMemories agrees with flatMemories
        backingBrain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, gatedBehavior)), ImmutableSet.of(), ImmutableSet.of());

        // Memory absent -> gatedBehavior skipped by FlatMemoryTable bitmask, tickMutator starts
        CpuBrainGate.startNonRunning(flatMemories, layout, active, mockLevel, body, 0L);
        assertEquals(Behavior.Status.STOPPED, gatedBehavior.getStatus());
        assertEquals(Behavior.Status.RUNNING, tickMutator.getStatus());

        // Tick running: tickMutator starts lateStarter mid-tick, but lateStarter MUST NOT be ticked on tick 0
        CpuBrainGate.tickRunning(layout, mockLevel, body, 0L);
        assertFalse(trace.contains("plugin-raw-tick:late-sibling@0"),
            "Behavior started mid-tick must not be ticked during the same tickRunning snapshot");
        assertEquals(Behavior.Status.RUNNING, lateStarter.getStatus());

        // Set memory in both flatMemories and backingBrain -> gatedBehavior now passes FlatMemoryTable mask
        flatMemories.setMemory(gateMem, "ready");
        backingBrain.setMemory(gateMem, "ready");
        CpuBrainGate.startNonRunning(flatMemories, layout, active, mockLevel, body, 2L);
        assertEquals(Behavior.Status.RUNNING, gatedBehavior.getStatus());

        CpuBrainGate.stopAllRunning(layout, mockLevel, body, 3L);
        assertFalse(CpuBrainGate.hasRunningBehaviors(layout));
    }

    // -------------------------------------------------------------------------
    // GoalSelectorBitmaskGate parity tests
    // -------------------------------------------------------------------------

    private static final class ScriptedGoal extends Goal {
        private final String id;
        private final List<String> trace;
        private final boolean interruptable;
        private final boolean updateEveryTick;
        boolean canUseNow;
        boolean canContinueNow;

        ScriptedGoal(
            final String id,
            final EnumSet<Flag> flags,
            final boolean interruptable,
            final boolean updateEveryTick,
            final List<String> trace
        ) {
            this.id = id;
            this.trace = trace;
            this.interruptable = interruptable;
            this.updateEveryTick = updateEveryTick;
            if (!flags.isEmpty()) {
                this.setFlags(flags);
            }
        }

        @Override
        public boolean canUse() {
            this.trace.add("canUse:" + this.id + "=" + this.canUseNow);
            return this.canUseNow;
        }

        @Override
        public boolean canContinueToUse() {
            this.trace.add("canContinue:" + this.id + "=" + this.canContinueNow);
            return this.canContinueNow;
        }

        @Override
        public boolean isInterruptable() {
            return this.interruptable;
        }

        @Override
        public boolean requiresUpdateEveryTick() {
            return this.updateEveryTick;
        }

        @Override
        public void start() {
            this.trace.add("start:" + this.id);
        }

        @Override
        public void stop() {
            this.trace.add("stop:" + this.id);
        }

        @Override
        public void tick() {
            this.trace.add("tick:" + this.id);
        }
    }

    @Test
    void goalSelectorBitmaskGateMatchesVanillaGoalSelectorLockstepAcrossComplexSchedulesAndOverflow() {
        assertTrue(GoalSelectorBitmaskGate.Config.defaults().enabled(), "GoalSelectorBitmaskGate must default enabled");

        final GoalSelector vanilla = new GoalSelector();
        final GoalSelector gateSelector = new GoalSelector();
        final GoalSelectorBitmaskGate gate = new GoalSelectorBitmaskGate();

        final List<String> vanillaTrace = new ArrayList<>();
        final List<String> gateTrace = new ArrayList<>();
        final List<ScriptedGoal> vanillaGoals = new ArrayList<>();
        final List<ScriptedGoal> gateGoals = new ArrayList<>();

        // Mix multi-flag, single-flag, flagless, non-interruptible, Integer.MAX_VALUE priority, and >64 overflow
        final List<EnumSet<Goal.Flag>> flagPatterns = List.of(
            EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK),
            EnumSet.of(Goal.Flag.MOVE),
            EnumSet.of(Goal.Flag.LOOK),
            EnumSet.of(Goal.Flag.JUMP, Goal.Flag.MOVE),
            EnumSet.of(Goal.Flag.TARGET),
            EnumSet.noneOf(Goal.Flag.class),
            EnumSet.of(Goal.Flag.JUMP)
        );
        final int[] priorities = {4, 1, 3, 2, 0, 5, Integer.MAX_VALUE};

        for (int i = 0; i < 68; i++) {
            final EnumSet<Goal.Flag> flags = flagPatterns.get(i % flagPatterns.size());
            final int prio = (i < priorities.length) ? priorities[i] : (i % 8);
            final boolean interruptable = (i % 5) != 0;
            final boolean everyTick = (i % 3) == 0;

            final ScriptedGoal vg = new ScriptedGoal("g" + i, flags, interruptable, everyTick, vanillaTrace);
            final ScriptedGoal gg = new ScriptedGoal("g" + i, flags, interruptable, everyTick, gateTrace);
            vanillaGoals.add(vg);
            gateGoals.add(gg);
            vanilla.addGoal(prio, vg);
            gateSelector.addGoal(prio, gg);
        }
        gate.markDirty();

        final Random rng = new Random(0xBEEF2026L);
        long disabledFlagsMask = 0L;

        for (int tick = 0; tick < 150; tick++) {
            // Randomly toggle goal eligibility identically on both selectors
            for (int i = 0; i < vanillaGoals.size(); i++) {
                final boolean canUse = rng.nextInt(10) == 0;
                final boolean canCont = rng.nextInt(3) != 0;
                vanillaGoals.get(i).canUseNow = canUse;
                vanillaGoals.get(i).canContinueNow = canCont;
                gateGoals.get(i).canUseNow = canUse;
                gateGoals.get(i).canContinueNow = canCont;
            }

            // Toggle control flags periodically
            if (tick % 17 == 5) {
                final Goal.Flag f = Goal.Flag.values()[rng.nextInt(Goal.Flag.values().length)];
                final boolean enable = (disabledFlagsMask & (1L << f.ordinal())) != 0L;
                vanilla.setControlFlag(f, enable);
                if (enable) {
                    disabledFlagsMask &= ~(1L << f.ordinal());
                } else {
                    disabledFlagsMask |= (1L << f.ordinal());
                }
            }

            // Mid-run goal removal & addition
            if (tick == 75) {
                final ScriptedGoal removeV = vanillaGoals.remove(3);
                final ScriptedGoal removeG = gateGoals.remove(3);
                vanilla.removeGoal(removeV);
                gateSelector.removeGoal(removeG);
                gate.markDirty();
            }

            vanillaTrace.clear();
            gateTrace.clear();

            final boolean prevGoalGateCfg = dev.leafcraft.goldleaf.config.GoldLeafConfig.get().entities.cpuGoalSelectorBitmaskGate;
            final boolean vanillaHasTasks;
            try {
                dev.leafcraft.goldleaf.config.GoldLeafConfig.get().entities.cpuGoalSelectorBitmaskGate = false;
                if (tick % 4 == 3) {
                    // Exercise inactiveTick path (tickRunningGoals(false))
                    vanilla.tickRunningGoals(false);
                } else {
                    vanilla.tick();
                }
                vanillaHasTasks = vanilla.hasTasks();
            } finally {
                dev.leafcraft.goldleaf.config.GoldLeafConfig.get().entities.cpuGoalSelectorBitmaskGate = prevGoalGateCfg;
            }
            if (tick % 4 == 3) {
                gate.tickRunningGoals(gateSelector.getAvailableGoals(), false);
            } else {
                gate.tick(gateSelector.getAvailableGoals(), disabledFlagsMask, GoalSelectorBitmaskGate.BIT_PREFILTER_DISABLED);
            }

            assertEquals(vanillaTrace, gateTrace, "GoalSelectorBitmaskGate diverged from vanilla GoalSelector at tick " + tick);
            assertEquals(vanillaHasTasks, gate.hasRunningGoals(gateSelector.getAvailableGoals()),
                "hasRunningGoals mismatch at tick " + tick);
            for (final Goal.Flag flag : Goal.Flag.values()) {
                final WrappedGoal locked = gate.lockedGoalFor(flag);
                if (locked != null && locked.isRunning()) {
                    assertTrue(locked.getFlags().hasElement(flag), "Locked goal must declare flag " + flag);
                }
            }
        }
    }

    private static final class PluginFloatGoalSubclass extends FloatGoal {
        PluginFloatGoalSubclass(final Mob mob) {
            super(mob);
        }

        @Override
        public boolean canUse() {
            return true;
        }
    }

    private static final class PluginPanicGoalSubclass extends PanicGoal {
        PluginPanicGoalSubclass(final PathfinderMob mob) {
            super(mob, 1.2);
        }

        @Override
        public boolean canUse() {
            return true;
        }
    }

    private static final class PluginBreedGoalSubclass extends BreedGoal {
        PluginBreedGoalSubclass(final Animal animal) {
            super(animal, 1.0);
        }

        @Override
        public boolean canUse() {
            return true;
        }
    }

    private static final class CustomPluginGoal extends Goal {
        @Override
        public boolean canUse() {
            return true;
        }
    }

    @Test
    void goalSelectorPreFilterEnforcesStrictVanillaParityAndFailsClosedForStatefulAndPluginGoals() {
        final ServerLevel serverLevel = mockServerLevel();

        final PathfinderMob pathMob = mock(PathfinderMob.class);
        when(pathMob.level()).thenReturn(serverLevel);
        when(pathMob.getNavigation()).thenReturn(mock(PathNavigation.class));

        final Animal animal = mock(Animal.class);
        when(animal.level()).thenReturn(serverLevel);
        when(animal.getNavigation()).thenReturn(mock(PathNavigation.class));

        final Skeleton skeleton = mock(Skeleton.class);
        when(skeleton.level()).thenReturn(serverLevel);
        when(skeleton.getNavigation()).thenReturn(mock(PathNavigation.class));

        final Pillager pillager = mock(Pillager.class);
        when(pillager.level()).thenReturn(serverLevel);
        when(pillager.getNavigation()).thenReturn(mock(PathNavigation.class));

        final Creeper creeper = mock(Creeper.class);
        when(creeper.level()).thenReturn(serverLevel);
        when(creeper.getNavigation()).thenReturn(mock(PathNavigation.class));

        final AbstractVillager villager = mock(AbstractVillager.class);
        when(villager.level()).thenReturn(serverLevel);
        when(villager.getNavigation()).thenReturn(mock(PathNavigation.class));

        // Construct actual vanilla Goal instances
        final FloatGoal floatGoal = new FloatGoal(pathMob);
        final PanicGoal panicGoal = new PanicGoal(pathMob, 1.25);
        final BreedGoal breedGoal = new BreedGoal(animal, 1.0);
        final FollowParentGoal followParentGoal = new FollowParentGoal(animal, 1.1);
        final FleeSunGoal fleeSunGoal = new FleeSunGoal(pathMob, 1.0);
        final ClimbOnTopOfPowderSnowGoal powderSnowGoal = new ClimbOnTopOfPowderSnowGoal(pathMob, serverLevel);
        final HurtByTargetGoal hurtByTargetGoal = new HurtByTargetGoal(pathMob);
        final MoveTowardsTargetGoal moveTowardsTargetGoal = new MoveTowardsTargetGoal(pathMob, 1.0, 16.0F);
        final LeapAtTargetGoal leapAtTargetGoal = new LeapAtTargetGoal(pathMob, 0.4F);
        final RangedAttackGoal rangedAttackGoal = new RangedAttackGoal(skeleton, 1.0, 20, 15.0F);
        final RangedBowAttackGoal<Skeleton> bowAttackGoal = new RangedBowAttackGoal<>(skeleton, 1.0, 20, 15.0F);
        final RangedCrossbowAttackGoal<Pillager> crossbowGoal = new RangedCrossbowAttackGoal<>(pillager, 1.0, 8.0F);
        final OcelotAttackGoal ocelotAttackGoal = new OcelotAttackGoal(pathMob);
        final TradeWithPlayerGoal tradeGoal = new TradeWithPlayerGoal(villager);
        final LookAtTradingPlayerGoal lookTradeGoal = new LookAtTradingPlayerGoal(villager);

        // Stateful / non-pure vanilla goals that MUST NOT be pre-filtered
        final MeleeAttackGoal meleeAttackGoal = new MeleeAttackGoal(pathMob, 1.0, false);
        final SwellGoal swellGoal = new SwellGoal(creeper);

        // Plugin subclasses and custom Goal that MUST fail closed (always pass)
        final Goal pluginFloat = new PluginFloatGoalSubclass(pathMob);
        final Goal pluginPanic = new PluginPanicGoalSubclass(pathMob);
        final Goal pluginBreed = new PluginBreedGoalSubclass(animal);
        final Goal customGoal = new CustomPluginGoal();

        // With empty mob state (0L): pure-guard vanilla goals are safely skipped AND vanilla canUse() is false
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(floatGoal, 0L));
        assertFalse(floatGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(panicGoal, 0L));
        assertFalse(panicGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(breedGoal, 0L));
        assertFalse(breedGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(followParentGoal, 0L));
        assertFalse(followParentGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(fleeSunGoal, 0L));
        assertFalse(fleeSunGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(powderSnowGoal, 0L));
        assertFalse(powderSnowGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(hurtByTargetGoal, 0L));
        assertFalse(hurtByTargetGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(moveTowardsTargetGoal, 0L));
        assertFalse(moveTowardsTargetGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(leapAtTargetGoal, 0L));
        assertFalse(leapAtTargetGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(rangedAttackGoal, 0L));
        assertFalse(rangedAttackGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(bowAttackGoal, 0L));
        assertFalse(bowAttackGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(crossbowGoal, 0L));
        assertFalse(crossbowGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(ocelotAttackGoal, 0L));
        assertFalse(ocelotAttackGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(tradeGoal, 0L));
        assertFalse(tradeGoal.canUse());
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(lookTradeGoal, 0L));
        assertFalse(lookTradeGoal.canUse());

        // Stateful vanilla goals and ALL plugin subclasses MUST pass even when mobStateBits == 0L
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(meleeAttackGoal, 0L),
            "MeleeAttackGoal mutates lastCanUseCheck on target==null and must never be pre-filtered");
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(swellGoal, 0L),
            "SwellGoal can activate when swellDir > 0 without target and must never be pre-filtered");
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(pluginFloat, 0L));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(pluginPanic, 0L));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(pluginBreed, 0L));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(customGoal, 0L));

        // Enabling each state bit passes the corresponding exact vanilla goal
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(floatGoal, GoalSelectorBitmaskGate.BIT_IN_WATER_OR_LAVA));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(panicGoal, GoalSelectorBitmaskGate.BIT_HAS_LAST_DAMAGE));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(breedGoal, GoalSelectorBitmaskGate.BIT_IN_LOVE));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(followParentGoal, GoalSelectorBitmaskGate.BIT_IS_BABY));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(fleeSunGoal, GoalSelectorBitmaskGate.BIT_ON_FIRE));
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(
            fleeSunGoal,
            GoalSelectorBitmaskGate.BIT_ON_FIRE | GoalSelectorBitmaskGate.BIT_HAS_TARGET
        ));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(powderSnowGoal, GoalSelectorBitmaskGate.BIT_IN_POWDER_SNOW));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(hurtByTargetGoal, GoalSelectorBitmaskGate.BIT_HAS_LAST_HURT_BY_MOB));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(moveTowardsTargetGoal, GoalSelectorBitmaskGate.BIT_HAS_TARGET));
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(leapAtTargetGoal, GoalSelectorBitmaskGate.BIT_HAS_TARGET));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(
            leapAtTargetGoal,
            GoalSelectorBitmaskGate.BIT_HAS_TARGET | GoalSelectorBitmaskGate.BIT_ON_GROUND
        ));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(rangedAttackGoal, GoalSelectorBitmaskGate.BIT_HAS_TARGET));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(bowAttackGoal, GoalSelectorBitmaskGate.BIT_HAS_TARGET));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(crossbowGoal, GoalSelectorBitmaskGate.BIT_HAS_TARGET));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(ocelotAttackGoal, GoalSelectorBitmaskGate.BIT_HAS_TARGET));
        assertFalse(GoalSelectorBitmaskGate.passesPreFilter(tradeGoal, GoalSelectorBitmaskGate.BIT_HAS_TRADING_PLAYER));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(
            tradeGoal,
            GoalSelectorBitmaskGate.BIT_HAS_TRADING_PLAYER | GoalSelectorBitmaskGate.BIT_ON_GROUND
        ));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(lookTradeGoal, GoalSelectorBitmaskGate.BIT_HAS_TRADING_PLAYER));

        // Verify captureMobState populates live bits faithfully
        when(animal.isInLove()).thenReturn(true);
        when(animal.getAge()).thenReturn(-100);
        when(animal.getFluidHeight(FluidTags.LAVA)).thenReturn(0.5);
        when(animal.getLastDamageSource()).thenReturn(mock(DamageSource.class));
        when(animal.isOnFire()).thenReturn(true);
        when(animal.onGround()).thenReturn(true);
        final GoalSelectorBitmaskGate.MobStateBits captured = GoalSelectorBitmaskGate.captureMobState(animal);
        assertTrue(captured.has(GoalSelectorBitmaskGate.BIT_IN_WATER_OR_LAVA));
        assertTrue(captured.has(GoalSelectorBitmaskGate.BIT_IN_LOVE));
        assertTrue(captured.has(GoalSelectorBitmaskGate.BIT_IS_BABY));
        assertTrue(captured.has(GoalSelectorBitmaskGate.BIT_HAS_LAST_DAMAGE));
        assertTrue(captured.has(GoalSelectorBitmaskGate.BIT_ON_FIRE));
        assertTrue(captured.has(GoalSelectorBitmaskGate.BIT_ON_GROUND));
        assertFalse(captured.has(GoalSelectorBitmaskGate.BIT_HAS_TARGET));

        when(villager.getTradingPlayer()).thenReturn(mock(Player.class));
        assertTrue(GoalSelectorBitmaskGate.captureMobState(villager).has(GoalSelectorBitmaskGate.BIT_HAS_TRADING_PLAYER));

        // UNKNOWN disables all pre-filtering
        assertEquals(GoalSelectorBitmaskGate.MobStateBits.UNKNOWN, GoalSelectorBitmaskGate.captureMobState(null));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(floatGoal, GoalSelectorBitmaskGate.MobStateBits.UNKNOWN.bits()));
        assertTrue(GoalSelectorBitmaskGate.passesPreFilter(fleeSunGoal, GoalSelectorBitmaskGate.MobStateBits.UNKNOWN.bits()));
    }

    @Test
    void goalSelectorGateInvalidatesPreFilterMidTickWhenEarlierGoalMutatesMobState() {
        final ServerLevel serverLevel = mockServerLevel();
        final Skeleton skeleton = mock(Skeleton.class);
        when(skeleton.level()).thenReturn(serverLevel);
        when(skeleton.getNavigation()).thenReturn(mock(PathNavigation.class));
        when(skeleton.getSensing()).thenReturn(mock(Sensing.class));
        when(skeleton.getLookControl()).thenReturn(mock(LookControl.class));
        final LivingEntity target = mock(LivingEntity.class);
        when(target.isAlive()).thenReturn(true);

        final LivingEntity[] currentTarget = new LivingEntity[] {null};
        when(skeleton.getTarget()).thenAnswer(inv -> currentTarget[0]);

        final Goal targetSetterGoal = new Goal() {
            @Override
            public boolean canUse() {
                return currentTarget[0] == null;
            }

            @Override
            public void start() {
                currentTarget[0] = target;
            }
        };
        final RangedAttackGoal vanillaRanged = new RangedAttackGoal(skeleton, 1.0, 20, 15.0F);
        final RangedAttackGoal gateRanged = new RangedAttackGoal(skeleton, 1.0, 20, 15.0F);

        final GoalSelector vanilla = new GoalSelector();
        vanilla.addGoal(0, targetSetterGoal);
        vanilla.addGoal(1, vanillaRanged);

        final GoalSelector gateSelector = new GoalSelector();
        gateSelector.addGoal(0, new Goal() {
            @Override
            public boolean canUse() {
                return currentTarget[0] == null;
            }

            @Override
            public void start() {
                currentTarget[0] = target;
            }
        });
        gateSelector.addGoal(1, gateRanged);

        // Run vanilla tick starting from target == null
        currentTarget[0] = null;
        vanilla.tick();
        final boolean vanillaRangedRunning = vanilla.getAvailableGoals().stream()
            .filter(wg -> wg.getGoal() == vanillaRanged)
            .findFirst()
            .orElseThrow()
            .isRunning();
        assertTrue(vanillaRangedRunning, "Vanilla RangedAttackGoal must start in the same tick after priority-0 sets target");

        // Run gate tick starting from target == null (captured mobStateBits has BIT_HAS_TARGET == 0!)
        currentTarget[0] = null;
        final long initialBits = GoalSelectorBitmaskGate.captureMobState(skeleton).bits();
        assertEquals(0L, initialBits & GoalSelectorBitmaskGate.BIT_HAS_TARGET);
        final GoalSelectorBitmaskGate gate = new GoalSelectorBitmaskGate();
        gate.tick(gateSelector.getAvailableGoals(), 0L, initialBits);

        final boolean gateRangedRunning = gateSelector.getAvailableGoals().stream()
            .filter(wg -> wg.getGoal() == gateRanged)
            .findFirst()
            .orElseThrow()
            .isRunning();
        assertEquals(
            vanillaRangedRunning,
            gateRangedRunning,
            "GoalSelectorBitmaskGate must not falsely skip RangedAttackGoal after an earlier goal sets target mid-tick"
        );
    }
}
