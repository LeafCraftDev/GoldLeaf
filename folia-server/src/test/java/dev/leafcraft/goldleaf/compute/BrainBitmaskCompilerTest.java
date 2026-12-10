package dev.leafcraft.goldleaf.compute;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.schedule.Activity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for {@link BrainBitmaskCompiler} 64/128-bit precondition compilation,
 * {@link MemoryStatus#REGISTERED} and non-{@link Behavior} always-pass parity, {@code >64}
 * behavior overflow, {@code >128} memory-type overflow fallback, and {@link BrainBitmaskCompiler.RuleSignature}
 * deduplication ({@code goldleaf-ADR-008}, {@code S-001}).
 */
class BrainBitmaskCompilerTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class StubBehavior extends Behavior<LivingEntity> {
        StubBehavior(final Map<MemoryModuleType<?>, MemoryStatus> entryCondition) {
            super(entryCondition);
        }
    }

    private static final class NonBehaviorControl implements BehaviorControl<LivingEntity> {
        @Override
        public Behavior.Status getStatus() {
            return Behavior.Status.STOPPED;
        }

        @Override
        public boolean tryStart(final ServerLevel level, final LivingEntity entity, final long gameTime) {
            return false;
        }

        @Override
        public void tickOrStop(final ServerLevel level, final LivingEntity entity, final long gameTime) {
        }

        @Override
        public void doStop(final ServerLevel level, final LivingEntity entity, final long gameTime) {
        }

        @Override
        public String debugString() {
            return "NonBehaviorControl";
        }

        @Override
        public Set<MemoryModuleType<?>> getRequiredMemories() {
            return Set.of();
        }
    }

    @Test
    void compilesLowAndHigh64BitMasksRegisteredAndNonBehaviorAlwaysPass() {
        // Allocate enough distinct MemoryModuleTypes to span both low (<64) and high (64..127) bit ranges
        MemoryModuleType<?> lowPres = null;
        MemoryModuleType<?> lowAbs = null;
        MemoryModuleType<?> highPres = null;
        MemoryModuleType<?> highAbs = null;
        MemoryModuleType<?> registeredMem = null;
        MemoryModuleType<?> overflowMem = null;

        // Seed built-in MemoryModuleTypes first so shared static [0..127] bit indices stay
        // discoverable by subsequent tests in the same JVM suite (e.g. CpuBrainAndGoalGateParityTest).
        for (final MemoryModuleType<?> mem : BuiltInRegistries.MEMORY_MODULE_TYPE) {
            final int bit = BrainBitmaskCompiler.bitIndexFor(mem);
            assertEquals(bit, BrainBitmaskCompiler.bitIndexFor(mem), "bitIndexFor must be stable for the same MemoryModuleType");
            if (bit >= 0 && bit < 64) {
                if (lowPres == null) {
                    lowPres = mem;
                } else if (lowAbs == null) {
                    lowAbs = mem;
                } else if (registeredMem == null) {
                    registeredMem = mem;
                }
            } else if (bit >= 64 && bit < BrainBitmaskCompiler.MAX_MEMORY_BITS) {
                if (highPres == null) {
                    highPres = mem;
                } else if (highAbs == null) {
                    highAbs = mem;
                }
            } else if (bit == -1 && overflowMem == null) {
                overflowMem = mem;
            }
        }

        for (int i = 0; i < 140 && (highPres == null || highAbs == null || overflowMem == null); i++) {
            final MemoryModuleType<Void> mem = new MemoryModuleType<>(Optional.empty());
            final int bit = BrainBitmaskCompiler.bitIndexFor(mem);
            assertEquals(bit, BrainBitmaskCompiler.bitIndexFor(mem), "bitIndexFor must be stable for the same MemoryModuleType");
            if (bit >= 0 && bit < 64) {
                if (lowPres == null) {
                    lowPres = mem;
                } else if (lowAbs == null) {
                    lowAbs = mem;
                } else if (registeredMem == null) {
                    registeredMem = mem;
                }
            } else if (bit >= 64 && bit < BrainBitmaskCompiler.MAX_MEMORY_BITS) {
                if (highPres == null) {
                    highPres = mem;
                } else if (highAbs == null) {
                    highAbs = mem;
                }
            } else if (bit == -1 && overflowMem == null) {
                overflowMem = mem;
            }
        }

        assertTrue(highPres != null && highAbs != null, "Must assign high-word [64..127] bit indices");
        assertTrue(overflowMem != null, "Distinct MemoryModuleTypes beyond 128 must return -1");

        final Map<MemoryModuleType<?>, MemoryStatus> conds = new LinkedHashMap<>();
        if (lowPres != null) {
            conds.put(lowPres, MemoryStatus.VALUE_PRESENT);
        }
        if (lowAbs != null) {
            conds.put(lowAbs, MemoryStatus.VALUE_ABSENT);
        }
        conds.put(highPres, MemoryStatus.VALUE_PRESENT);
        conds.put(highAbs, MemoryStatus.VALUE_ABSENT);
        if (registeredMem != null) {
            conds.put(registeredMem, MemoryStatus.REGISTERED);
        }
        // >128 overflow memory must be omitted conservatively (never false negative)
        conds.put(overflowMem, MemoryStatus.VALUE_PRESENT);

        final Behavior<LivingEntity> behavior = new StubBehavior(conds);
        final BehaviorControl<LivingEntity> nonBehavior = new NonBehaviorControl();

        final Set<BehaviorControl<? super LivingEntity>> set = new LinkedHashSet<>();
        set.add(behavior);
        set.add(nonBehavior);
        final Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> table = new LinkedHashMap<>();
        table.put(0, Map.of(Activity.CORE, set));

        final BrainBitmaskCompiler.CompiledBrainLayout<LivingEntity> layout =
            BrainBitmaskCompiler.compile(table, Behavior::goldleafEntryCondition);

        assertEquals(2, layout.count);
        assertTrue(layout.overflowBehaviors.isEmpty());

        final int highPresBit = BrainBitmaskCompiler.bitIndexFor(highPres) - 64;
        final int highAbsBit = BrainBitmaskCompiler.bitIndexFor(highAbs) - 64;
        final long lowPresMask = lowPres != null ? (1L << BrainBitmaskCompiler.bitIndexFor(lowPres)) : 0L;
        final long lowAbsMask = lowAbs != null ? (1L << BrainBitmaskCompiler.bitIndexFor(lowAbs)) : 0L;
        final long highPresMask = 1L << highPresBit;
        final long highAbsMask = 1L << highAbsBit;

        assertEquals(lowPresMask, layout.reqPres0[0]);
        assertEquals(lowAbsMask, layout.reqAbs0[0]);
        assertEquals(highPresMask, layout.reqPres1[0]);
        assertEquals(highAbsMask, layout.reqAbs1[0]);

        // Exact satisfaction passes
        assertTrue(layout.passesLiveMasks(0, lowPresMask, highPresMask));
        // Missing required high-word present bit fails
        assertFalse(layout.passesLiveMasks(0, lowPresMask, 0L));
        // Present forbidden high-word absent bit fails
        assertFalse(layout.passesLiveMasks(0, lowPresMask, highPresMask | highAbsMask));
        if (lowPres != null) {
            assertFalse(layout.passesLiveMasks(0, 0L, highPresMask));
        }
        if (lowAbs != null) {
            assertFalse(layout.passesLiveMasks(0, lowPresMask | lowAbsMask, highPresMask));
        }

        // Non-Behavior control compiles to all-zero always-pass mask
        assertEquals(0L, layout.reqPres0[1]);
        assertEquals(0L, layout.reqPres1[1]);
        assertEquals(0L, layout.reqAbs0[1]);
        assertEquals(0L, layout.reqAbs1[1]);
        assertTrue(layout.passesLiveMasks(1, 0L, 0L));
        assertTrue(layout.passesLiveMasks(1, -1L, -1L));
    }

    @Test
    void overflowsPast64BehaviorsAndDeduplicatesRuleSignatures() {
        final Set<BehaviorControl<? super LivingEntity>> behaviors = new LinkedHashSet<>();
        for (int i = 0; i < EntityComputeSlab.MAX_BEHAVIORS + 5; i++) {
            behaviors.add(new StubBehavior(Map.of()));
        }
        final Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> tableA = new LinkedHashMap<>();
        tableA.put(1, Map.of(Activity.IDLE, behaviors));

        final BrainBitmaskCompiler.CompiledBrainLayout<LivingEntity> layoutA =
            BrainBitmaskCompiler.compile(tableA, Behavior::goldleafEntryCondition);
        final BrainBitmaskCompiler.CompiledBrainLayout<LivingEntity> layoutB =
            BrainBitmaskCompiler.compile(tableA, Behavior::goldleafEntryCondition);

        assertEquals(EntityComputeSlab.MAX_BEHAVIORS, layoutA.count);
        assertEquals(5, layoutA.overflowBehaviors.size());
        assertEquals(5, layoutA.overflowActivities.size());
        assertEquals(layoutA.ruleSignature, layoutB.ruleSignature);
        assertEquals(layoutA.ruleSignature.hashCode(), layoutB.ruleSignature.hashCode());

        // Different rule table must produce a distinct RuleSignature
        final MemoryModuleType<Void> distinctMem = new MemoryModuleType<>(Optional.empty());
        final Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> tableC = Map.of(
            1, Map.of(Activity.IDLE, Set.of(new StubBehavior(Map.of(distinctMem, MemoryStatus.VALUE_PRESENT))))
        );
        final BrainBitmaskCompiler.CompiledBrainLayout<LivingEntity> layoutC =
            BrainBitmaskCompiler.compile(tableC, Behavior::goldleafEntryCondition);
        assertNotEquals(layoutA.ruleSignature, layoutC.ruleSignature);
    }
}
