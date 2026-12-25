package dev.leafcraft.goldleaf.compute;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.PanicGoal;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parity and safety tests for {@link ConfinedMobEpochFolder} covering {@code ADR-131}
 * scenarios {@code P1..P4}: 64-villager trading halls, tick-0 iron farm panic wakeups,
 * {@code 3x3x3} trapdoor/block-mutation epoch invalidation, minecart pickup wakeups, and
 * fail-closed rejection of custom plugin mob/goal subclasses ({@code goldleaf-ADR-038},
 * {@code ADR-131}).
 */
class ConfinedMobEpochFolderParityTest {

    private static Strategy<BlockState> blockStrategy;

    /** Synthetic custom plugin Villager subclass living outside {@code net.minecraft.world.entity.*}. */
    private static final class CustomPluginVillager extends Villager {
        CustomPluginVillager(final EntityType<? extends Villager> entityType, final Level level) {
            super(entityType, level);
        }
    }

    /** Synthetic custom plugin Mob subclass living outside {@code net.minecraft.world.entity.*}. */
    private static final class CustomPluginMob extends Mob {
        CustomPluginMob(final EntityType<? extends Mob> type, final Level level) {
            super(type, level);
        }
    }

    /** Synthetic custom plugin Goal subclass living outside {@code net.minecraft.world.entity.*}. */
    private static final class CustomPluginGoal extends Goal {
        @Override
        public boolean canUse() {
            return false;
        }
    }

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
    }

    private static int[] constantEpochs(final int count, final int baseValue) {
        final int[] epochs = new int[count];
        for (int i = 0; i < count; i++) {
            epochs[i] = baseValue + i;
        }
        return epochs;
    }

    private static ConfinedMobEpochFolder.MobEligibilityInput eligibleInput(
        final int chunkX,
        final int chunkZ,
        final int sectionY,
        final int[] epochs,
        final long nextWakeupTick
    ) {
        return new ConfinedMobEpochFolder.MobEligibilityInput(
            true,
            true,
            true,
            true,
            chunkX,
            chunkZ,
            sectionY,
            epochs,
            nextWakeupTick
        );
    }

    @Test
    void configDefaultsOptInAndValidatesPositiveBounds() {
        final ConfinedMobEpochFolder.Config defaults = ConfinedMobEpochFolder.Config.defaults();
        assertFalse(defaults.enabled(), "ConfinedMobEpochFolder must default disabled (opt-in)");
        assertEquals(40, defaults.quietWindowTicks());
        assertEquals(200, defaults.maxFoldedTicksBeforeAudit());

        assertThrows(IllegalArgumentException.class, () -> new ConfinedMobEpochFolder.Config(true, 0, 200));
        assertThrows(IllegalArgumentException.class, () -> new ConfinedMobEpochFolder.Config(true, -5, 200));
        assertThrows(IllegalArgumentException.class, () -> new ConfinedMobEpochFolder.Config(true, 40, 0));
        assertThrows(IllegalArgumentException.class, () -> new ConfinedMobEpochFolder.Config(true, 40, -10));
        assertThrows(
            IllegalArgumentException.class,
            () -> ConfinedMobEpochFolder.computeNextScheduledWakeupTick(100L, 0, 200L, 300L, 400L, 500L)
        );

        // Disabled default folder must never fold and always wake immediately
        final ConfinedMobEpochFolder disabledFolder = new ConfinedMobEpochFolder();
        final ConfinedMobEpochFolder.FoldState state = new ConfinedMobEpochFolder.FoldState();
        final int[] epochs = constantEpochs(27, 10);
        for (long tick = 0; tick < 500; tick++) {
            assertFalse(
                disabledFolder.evaluateAndMaybeFold(state, eligibleInput(0, 0, 4, epochs, tick + 1000L), tick),
                "Disabled folder must never fold"
            );
            assertTrue(disabledFolder.shouldWakeImmediately(state, epochs, false, tick));
        }
        assertFalse(state.isFolded());
        assertEquals(0L, disabledFolder.foldedTransitions());
    }

    @Test
    void p1TradingHall64VillagersFoldAfterQuietWindowAndWakeOnExactScheduledTicksWithZeroDrift() {
        final int quietWindow = 40;
        final int maxAudit = 200;
        final ConfinedMobEpochFolder folder = new ConfinedMobEpochFolder(
            new ConfinedMobEpochFolder.Config(true, quietWindow, maxAudit)
        );

        final int villagerCount = 64;
        final ConfinedMobEpochFolder.FoldState[] states = new ConfinedMobEpochFolder.FoldState[villagerCount];
        final int[][] watchedEpochs = new int[villagerCount][];
        final long[] activityTicks = new long[villagerCount];
        final long[] restockTicks = new long[villagerCount];
        final long[] gossipDecayTicks = new long[villagerCount];
        final long[] ageBreedTicks = new long[villagerCount];
        final long[] expectedFirstWakeTick = new long[villagerCount];
        final long[] observedFirstWakeTick = new long[villagerCount];

        // Stagger 64 villagers across exact Activity boundaries, restock windows, gossip decay,
        // age/breeding ticks, and audit deadlines so every wakeup source is exercised.
        final long startTick = 1_000L;
        final long foldTick = startTick + quietWindow - 1; // 1039 (40th consecutive quiet tick)
        for (int i = 0; i < villagerCount; i++) {
            states[i] = new ConfinedMobEpochFolder.FoldState();
            watchedEpochs[i] = constantEpochs(27, 100 + i * 31);
            final int category = i % 5;
            switch (category) {
                case 0 -> { // Activity schedule boundary (WORK/MEET/IDLE/REST)
                    activityTicks[i] = foldTick + 10L + (i * 2L);
                    restockTicks[i] = Long.MAX_VALUE;
                    gossipDecayTicks[i] = Long.MAX_VALUE;
                    ageBreedTicks[i] = Long.MAX_VALUE;
                }
                case 1 -> { // Workstation restock tick
                    activityTicks[i] = foldTick + 500L;
                    restockTicks[i] = foldTick + 15L + i;
                    gossipDecayTicks[i] = Long.MAX_VALUE;
                    ageBreedTicks[i] = Long.MAX_VALUE;
                }
                case 2 -> { // Gossip decay tick
                    activityTicks[i] = Long.MAX_VALUE;
                    restockTicks[i] = Long.MAX_VALUE;
                    gossipDecayTicks[i] = foldTick + 25L + i;
                    ageBreedTicks[i] = Long.MAX_VALUE;
                }
                case 3 -> { // Age / breeding cooldown tick
                    activityTicks[i] = Long.MAX_VALUE;
                    restockTicks[i] = Long.MAX_VALUE;
                    gossipDecayTicks[i] = Long.MAX_VALUE;
                    ageBreedTicks[i] = foldTick + 30L + i;
                }
                default -> { // No near event -> bounded strictly by maxFoldedTicksBeforeAudit
                    activityTicks[i] = Long.MAX_VALUE;
                    restockTicks[i] = Long.MAX_VALUE;
                    gossipDecayTicks[i] = Long.MAX_VALUE;
                    ageBreedTicks[i] = Long.MAX_VALUE;
                }
            }
            expectedFirstWakeTick[i] = ConfinedMobEpochFolder.computeNextScheduledWakeupTick(
                foldTick,
                maxAudit,
                activityTicks[i],
                restockTicks[i],
                gossipDecayTicks[i],
                ageBreedTicks[i]
            );
            observedFirstWakeTick[i] = -1L;
        }

        // Run quiet window ticks 1000..1038 (39 ticks): ZERO villagers may fold prematurely
        for (long tick = startTick; tick < foldTick; tick++) {
            for (int i = 0; i < villagerCount; i++) {
                final long nextWake = ConfinedMobEpochFolder.computeNextScheduledWakeupTick(
                    tick, maxAudit, activityTicks[i], restockTicks[i], gossipDecayTicks[i], ageBreedTicks[i]
                );
                assertFalse(
                    folder.evaluateAndMaybeFold(states[i], eligibleInput(i >> 3, i & 7, 4, watchedEpochs[i], nextWake), tick),
                    "Villager " + i + " folded early at tick " + tick
                );
                assertEquals((int) (tick - startTick + 1), states[i].quietTicks());
            }
        }
        assertEquals(0L, folder.foldedTransitions());

        // Tick 1039 (40th consecutive quiet tick): ALL 64 villagers fold cleanly
        for (int i = 0; i < villagerCount; i++) {
            final long nextWake = ConfinedMobEpochFolder.computeNextScheduledWakeupTick(
                foldTick, maxAudit, activityTicks[i], restockTicks[i], gossipDecayTicks[i], ageBreedTicks[i]
            );
            assertTrue(
                folder.evaluateAndMaybeFold(states[i], eligibleInput(i >> 3, i & 7, 4, watchedEpochs[i], nextWake), foldTick),
                "Villager " + i + " must fold on tick " + foldTick
            );
            assertTrue(states[i].isFolded());
            assertEquals(expectedFirstWakeTick[i], states[i].nextScheduledWakeupTick());
            assertEquals(foldTick, states[i].foldedAtGameTime());
        }
        assertEquals(villagerCount, folder.foldedTransitions());

        // Advance tick-by-tick through foldTick + maxAudit and confirm ZERO tick drift on wakeup
        for (long tick = foldTick + 1; tick <= foldTick + maxAudit; tick++) {
            for (int i = 0; i < villagerCount; i++) {
                if (observedFirstWakeTick[i] != -1L) {
                    continue;
                }
                final boolean woke = folder.shouldWakeImmediately(states[i], watchedEpochs[i], false, tick);
                if (tick < expectedFirstWakeTick[i]) {
                    assertFalse(woke, "Villager " + i + " woke prematurely at tick " + tick);
                    assertTrue(states[i].isFolded());
                } else {
                    assertTrue(woke, "Villager " + i + " failed to wake on exact tick " + expectedFirstWakeTick[i]);
                    assertFalse(states[i].isFolded());
                    assertEquals(0, states[i].quietTicks());
                    observedFirstWakeTick[i] = tick;
                }
            }
        }

        for (int i = 0; i < villagerCount; i++) {
            assertEquals(
                expectedFirstWakeTick[i],
                observedFirstWakeTick[i],
                "Tick drift detected for villager " + i
            );
        }
        assertEquals(villagerCount, folder.scheduledWakeups());
        assertEquals(0L, folder.immediateEventWakeups());
        assertEquals(0L, folder.epochMutationWakeups());

        // Verify overflow & past-tick safety in computeNextScheduledWakeupTick
        assertEquals(
            1_000L,
            ConfinedMobEpochFolder.computeNextScheduledWakeupTick(1_000L, 200, 1_000L, 5_000L, 5_000L, 5_000L),
            "Event at exact gameTime must wake immediately"
        );
        assertEquals(
            1_000L,
            ConfinedMobEpochFolder.computeNextScheduledWakeupTick(1_000L, 200, 5_000L, 999L, 5_000L, 5_000L),
            "Overdue event (< gameTime) must return gameTime"
        );
        assertEquals(
            Long.MAX_VALUE,
            ConfinedMobEpochFolder.computeNextScheduledWakeupTick(
                Long.MAX_VALUE - 50L, 200, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE
            ),
            "Audit deadline addition near Long.MAX_VALUE must clamp without overflow"
        );
    }

    @Test
    void p2IronFarmPanicDamageAndPlayerInteractionWakeOnTickZero() {
        final ConfinedMobEpochFolder folder = new ConfinedMobEpochFolder(
            new ConfinedMobEpochFolder.Config(true, 10, 200)
        );
        final int[] epochs = constantEpochs(27, 42);

        // 1. Zombie enters watch radius -> tick-0 wakeup via shouldWakeImmediately + snapshot check
        final ConfinedMobEpochFolder.FoldState state = new ConfinedMobEpochFolder.FoldState();
        foldMob(folder, state, epochs, 500L, 1_000L);
        final ConfinedMobEpochFolder.FoldSnapshot frozenSnapshot = state.snapshot();
        assertTrue(frozenSnapshot.folded());
        assertFalse(folder.shouldWakeImmediately(frozenSnapshot, epochs, false, 510L));
        assertTrue(
            folder.shouldWakeImmediately(frozenSnapshot, epochs, true, 510L),
            "Snapshot check must wake on tick 0 when hostile/zombie enters watch radius"
        );
        assertTrue(
            folder.shouldWakeImmediately(state, epochs, true, 510L),
            "Folded iron-farm villager must wake on tick 0 when zombie enters watch radius"
        );
        assertFalse(state.isFolded());
        assertEquals(0, state.quietTicks());
        assertEquals(1L, folder.immediateEventWakeups());

        // 2. Explicit wakeOnEntityEntry hook (idempotent)
        foldMob(folder, state, epochs, 600L, 1_000L);
        assertTrue(folder.wakeOnEntityEntry(state));
        assertFalse(state.isFolded());
        assertFalse(folder.wakeOnEntityEntry(state), "Second call on awake mob must be an idempotent no-op");
        assertEquals(2L, folder.immediateEventWakeups());

        // 3. Explicit wakeOnDamageOrImpulse hook (idempotent)
        foldMob(folder, state, epochs, 700L, 1_000L);
        assertTrue(folder.wakeOnDamageOrImpulse(state));
        assertFalse(state.isFolded());
        assertFalse(folder.wakeOnDamageOrImpulse(state));
        assertEquals(3L, folder.immediateEventWakeups());

        // 4. Explicit wakeOnPlayerInteraction hook (idempotent)
        foldMob(folder, state, epochs, 800L, 1_000L);
        assertTrue(folder.wakeOnPlayerInteraction(state));
        assertFalse(state.isFolded());
        assertFalse(folder.wakeOnPlayerInteraction(state));
        assertEquals(4L, folder.immediateEventWakeups());

        // 5. Event during quiet window resets quiet streak to 0
        for (int t = 0; t < 5; t++) {
            assertFalse(folder.evaluateAndMaybeFold(state, eligibleInput(0, 0, 4, epochs, 2_000L), 900L + t));
        }
        assertEquals(5, state.quietTicks());
        assertFalse(folder.wakeOnDamageOrImpulse(state));
        assertEquals(0, state.quietTicks());
        assertEquals(4L, folder.immediateEventWakeups(), "Unfolded reset must not inflate wakeup counter");
    }

    @Test
    void p3TrapdoorAndBlockMutationInAnyOf27WatchedSectionsWakesOnTickZero() {
        final ConfinedMobEpochFolder folder = new ConfinedMobEpochFolder(
            new ConfinedMobEpochFolder.Config(true, 5, 200)
        );
        final ConfinedMobEpochFolder.FoldState state = new ConfinedMobEpochFolder.FoldState();
        final int[] baseEpochs = constantEpochs(27, 700);

        // Mutating ANY single index in the 3x3x3 neighborhood must wake on tick 0
        for (int idx = 0; idx < ConfinedMobEpochFolder.MAX_WATCHED_SECTIONS; idx++) {
            foldMob(folder, state, baseEpochs, 1_000L + idx * 10L, 5_000L);
            assertEquals(baseEpochs[idx], state.watchedEpochAt(idx));

            final int[] mutated = baseEpochs.clone();
            mutated[idx]++;
            assertTrue(
                folder.shouldWakeImmediately(state, mutated, false, 1_005L + idx * 10L),
                "Mutating watched section index " + idx + " must wake mob on tick 0"
            );
            assertFalse(state.isFolded());
            assertEquals(0, state.quietTicks());
        }
        assertEquals(27L, folder.epochMutationWakeups());

        // Null or length-mismatched epochs array must fail closed (wake immediately)
        foldMob(folder, state, baseEpochs, 2_000L, 5_000L);
        assertTrue(folder.shouldWakeImmediately(state, null, false, 2_006L));
        assertFalse(state.isFolded());

        foldMob(folder, state, baseEpochs, 2_100L, 5_000L);
        assertTrue(folder.shouldWakeImmediately(state, new int[] {700, 701}, false, 2_106L));
        assertFalse(state.isFolded());

        // Explicit wakeOnBlockMutation hook
        foldMob(folder, state, baseEpochs, 2_200L, 5_000L);
        assertTrue(folder.wakeOnBlockMutation(state));
        assertFalse(state.isFolded());
        assertFalse(folder.wakeOnBlockMutation(state));

        // Mid-quiet-window epoch mutation must reset quiet streak to 0
        final int[] shifting = baseEpochs.clone();
        assertFalse(folder.evaluateAndMaybeFold(state, eligibleInput(0, 0, 4, shifting, 5_000L), 2_300L));
        assertFalse(folder.evaluateAndMaybeFold(state, eligibleInput(0, 0, 4, shifting, 5_000L), 2_301L));
        assertEquals(2, state.quietTicks());
        shifting[13]++;
        assertFalse(folder.evaluateAndMaybeFold(state, eligibleInput(0, 0, 4, shifting, 5_000L), 2_302L));
        assertEquals(0, state.quietTicks(), "Epoch change mid-quiet-window must reset quiet streak to 0");

        // Real LevelChunkSection trapdoor toggle integration: paper$getSectionEpoch()++ wakes on tick 0
        final PalettedContainer<BlockState> states =
            new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy, null);
        final LevelChunkSection section = new LevelChunkSection(states, null);
        section.setBlockState(4, 4, 4, Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, false));
        final int epochBeforeToggle = section.paper$getSectionEpoch();

        final int[] liveEpochs = constantEpochs(27, 1);
        liveEpochs[13] = epochBeforeToggle;
        foldMob(folder, state, liveEpochs, 3_000L, 5_000L);
        assertFalse(folder.shouldWakeImmediately(state, liveEpochs, false, 3_006L));

        // Flip trapdoor open -> LevelChunkSection bumps sectionEpoch -> instant tick-0 wakeup
        section.setBlockState(4, 4, 4, Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true));
        assertNotEquals(epochBeforeToggle, section.paper$getSectionEpoch());
        liveEpochs[13] = section.paper$getSectionEpoch();
        assertTrue(
            folder.shouldWakeImmediately(state, liveEpochs, false, 3_007L),
            "Trapdoor toggle bumping LevelChunkSection#paper$getSectionEpoch must wake mob on tick 0"
        );
        assertFalse(state.isFolded());
    }

    @Test
    void p4MinecartPickupCustomPluginSubclassFailClosedAndMaxAuditDeadlineBound() {
        // 1. Vanilla eligibility class checks: allow concrete vanilla Mobs/Goals, reject custom/abstract/non-Mob
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Villager.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Zombie.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Cow.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Sheep.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(IronGolem.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Creeper.class));

        assertFalse(ConfinedMobEpochFolder.isVanillaEligibleMobClass(null));
        assertFalse(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Mob.class), "Abstract Mob base must be rejected");
        assertFalse(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Player.class), "Player is not a Mob");
        assertFalse(
            ConfinedMobEpochFolder.isVanillaEligibleMobClass(CustomPluginVillager.class),
            "Custom plugin Villager subclass must fail closed"
        );
        assertFalse(
            ConfinedMobEpochFolder.isVanillaEligibleMobClass(CustomPluginMob.class),
            "Custom plugin Mob subclass must fail closed"
        );

        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleGoalClass(FloatGoal.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleGoalClass(PanicGoal.class));
        assertFalse(ConfinedMobEpochFolder.isVanillaEligibleGoalClass(null));
        assertFalse(ConfinedMobEpochFolder.isVanillaEligibleGoalClass(Goal.class));
        assertFalse(
            ConfinedMobEpochFolder.isVanillaEligibleGoalClass(CustomPluginGoal.class),
            "Custom plugin Goal subclass must fail closed"
        );

        // 2. Custom plugin mob (vanillaMobAndGoals == false) NEVER folds
        final ConfinedMobEpochFolder folder = new ConfinedMobEpochFolder(
            new ConfinedMobEpochFolder.Config(true, 10, 50)
        );
        final ConfinedMobEpochFolder.FoldState customState = new ConfinedMobEpochFolder.FoldState();
        final int[] epochs = constantEpochs(27, 5);
        for (long tick = 0; tick < 200; tick++) {
            final ConfinedMobEpochFolder.MobEligibilityInput customInput =
                new ConfinedMobEpochFolder.MobEligibilityInput(
                    ConfinedMobEpochFolder.isVanillaEligibleMobClass(CustomPluginVillager.class),
                    true,
                    true,
                    true,
                    0,
                    0,
                    4,
                    epochs,
                    Long.MAX_VALUE
                );
            assertFalse(folder.evaluateAndMaybeFold(customState, customInput, tick));
        }
        assertFalse(customState.isFolded());
        assertEquals(0, customState.quietTicks());

        // 3. Minecart entry wakes folded mob on tick 0
        final ConfinedMobEpochFolder.FoldState mobState = new ConfinedMobEpochFolder.FoldState();
        foldMob(folder, mobState, epochs, 100L, Long.MAX_VALUE);
        assertTrue(
            folder.shouldWakeImmediately(mobState, epochs, true, 111L),
            "Minecart entry into watch radius must wake folded mob on tick 0"
        );
        assertFalse(mobState.isFolded());

        // 4. maxFoldedTicksBeforeAudit strictly caps fold duration when nextScheduledWakeupTick == Long.MAX_VALUE
        foldMob(folder, mobState, epochs, 200L, Long.MAX_VALUE);
        final long foldTick = 209L; // quietWindow = 10 -> ticks 200..209
        assertEquals(foldTick + 50L, mobState.nextScheduledWakeupTick());
        assertFalse(folder.shouldWakeImmediately(mobState, epochs, false, foldTick + 49L));
        assertTrue(folder.shouldWakeImmediately(mobState, epochs, false, foldTick + 50L));
        assertFalse(mobState.isFolded());

        // 5. Reject null/empty/oversized watchedSectionEpochs and each precondition individually
        final int[] oversized = new int[ConfinedMobEpochFolder.MAX_WATCHED_SECTIONS + 1];
        assertFalse(folder.evaluateAndMaybeFold(
            mobState, eligibleInput(0, 0, 4, null, 1_000L), 300L
        ));
        assertFalse(folder.evaluateAndMaybeFold(
            mobState, eligibleInput(0, 0, 4, new int[0], 1_000L), 301L
        ));
        assertFalse(folder.evaluateAndMaybeFold(
            mobState, eligibleInput(0, 0, 4, oversized, 1_000L), 302L
        ));

        for (int failedFlag = 0; failedFlag < 4; failedFlag++) {
            foldMob(folder, mobState, epochs, 400L + failedFlag * 20L, 10_000L);
            assertTrue(mobState.isFolded());
            final ConfinedMobEpochFolder.MobEligibilityInput broken =
                new ConfinedMobEpochFolder.MobEligibilityInput(
                    failedFlag != 0,
                    failedFlag != 1,
                    failedFlag != 2,
                    failedFlag != 3,
                    0,
                    0,
                    4,
                    epochs,
                    10_000L
                );
            assertFalse(
                folder.evaluateAndMaybeFold(mobState, broken, 415L + failedFlag * 20L),
                "Failing precondition " + failedFlag + " must immediately unfold"
            );
            assertFalse(mobState.isFolded());
            assertEquals(0, mobState.quietTicks());
        }
    }

    private static void foldMob(
        final ConfinedMobEpochFolder folder,
        final ConfinedMobEpochFolder.FoldState state,
        final int[] epochs,
        final long startTick,
        final long nextWakeupTick
    ) {
        state.reset();
        final int quietWindow = folder.config().quietWindowTicks();
        for (int i = 0; i < quietWindow; i++) {
            final boolean folded = folder.evaluateAndMaybeFold(
                state,
                eligibleInput(0, 0, 4, epochs, nextWakeupTick),
                startTick + i
            );
            if (i < quietWindow - 1) {
                assertFalse(folded);
            } else {
                assertTrue(folded);
            }
        }
    }
}
