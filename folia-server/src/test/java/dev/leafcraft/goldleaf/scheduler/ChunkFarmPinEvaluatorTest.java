package dev.leafcraft.goldleaf.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.leafcraft.goldleaf.telemetry.ChunkExecutionMask;
import io.papermc.paper.spi.ChunkActivityCounters;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.ticks.TickContainerAccess;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Deterministic unit tests for {@link ChunkFarmPinEvaluator} ({@code goldleaf-ADR-038}):
 * 4-rule non-sticky mechanical contraption predicate, sustained multi-tick qualification,
 * cumulative-to-delta counter tracking, grace-window persistence and expiry, lag-source cutoffs,
 * emergency MSPT global yield, bounded capacity, and leak-free lifecycle cleanup ({@code S-002}).
 */
public final class ChunkFarmPinEvaluatorTest {

    private static final double CALM_MSPT = 24.0D;

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static long chunkKey(final int x, final int z) {
        return (((long) z) << 32) | (x & 0xFFFF_FFFFL);
    }

    private static boolean qualifyChunk(
        final ChunkFarmPinEvaluator evaluator,
        final long key,
        final long startTick,
        final int pendingBlockTicks,
        final int activeMechanicalBlockEntities,
        final int mechanicalOpsDelta
    ) {
        assertFalse(evaluator.shouldPinChunk(
            key, startTick, pendingBlockTicks, activeMechanicalBlockEntities, mechanicalOpsDelta,
            ChunkExecutionMask.NONE, CALM_MSPT
        ));
        assertFalse(evaluator.shouldPinChunk(
            key, startTick + 1L, pendingBlockTicks, activeMechanicalBlockEntities, mechanicalOpsDelta,
            ChunkExecutionMask.NONE, CALM_MSPT
        ));
        return evaluator.shouldPinChunk(
            key, startTick + 2L, pendingBlockTicks, activeMechanicalBlockEntities, mechanicalOpsDelta,
            ChunkExecutionMask.NONE, CALM_MSPT
        );
    }

    @Test
    void defaultsAndConfigValidationEnforceAllBounds() {
        final ChunkFarmPinEvaluator.Config defaults = ChunkFarmPinEvaluator.Config.defaults();
        assertTrue(defaults.enabled());
        assertEquals(2, defaults.minScheduledBlockTicks());
        assertEquals(2, defaults.minActiveBlockEntities());
        assertEquals(2, defaults.minMechanicalOpsPerTick());
        assertEquals(3, defaults.minActiveSamples());
        assertEquals(40L, defaults.qualificationWindowTicks());
        assertEquals(100L, defaults.pinGraceTicks());
        assertEquals(128, defaults.maxScheduledTicksBeforeUnpin());
        assertEquals(256, defaults.maxMechanicalOpsPerTick());
        assertEquals(48.0D, defaults.emergencyOverrideMsptMs(), 1e-9D);
        assertEquals(64, defaults.maxPinnedChunks());

        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 0, 2, 2, 3, 40L, 100L, 128, 256, 48.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 0, 2, 3, 40L, 100L, 128, 256, 48.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 0, 3, 40L, 100L, 128, 256, 48.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 2, 0, 40L, 100L, 128, 256, 48.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 2, 3, 0L, 100L, 128, 256, 48.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 2, 3, 40L, -1L, 128, 256, 48.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 5, 2, 2, 3, 40L, 100L, 4, 256, 48.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 10, 3, 40L, 100L, 128, 9, 48.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 2, 3, 40L, 100L, 128, 256, Double.NaN, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 2, 3, 40L, 100L, 128, 256, 0.0D, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 2, 3, 40L, 100L, 128, 256, Double.POSITIVE_INFINITY, 64));
        assertThrows(IllegalArgumentException.class, () ->
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 2, 3, 40L, 100L, 128, 256, 48.0D, 0));
    }

    @Test
    void singleTickBlipDoesNotPinAndSlidingWindowExpiresStaleSamples() {
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator();
        final long key = chunkKey(1, 1);

        // Single-tick button/door blip (even queried multiple times on the same tick) MUST NOT pin
        assertFalse(evaluator.shouldPinChunk(key, 10L, 3, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertFalse(evaluator.shouldPinChunk(key, 10L, 3, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertFalse(evaluator.shouldPinChunk(key, 10L, 3, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertEquals(0, evaluator.pinnedCount());
        assertFalse(evaluator.isPinned(key, 10L));

        // 2nd distinct sample at tick 45 (elapsed 35 <= 40) -> still 2 < 3
        assertFalse(evaluator.shouldPinChunk(key, 45L, 3, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertEquals(0, evaluator.pinnedCount());

        // 3rd sample at tick 51: tick 10 expired (51 - 10 = 41 > 40), only {45, 51} remain -> still 2 < 3
        assertFalse(evaluator.shouldPinChunk(key, 51L, 3, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertEquals(0, evaluator.pinnedCount());

        // 4th sample at tick 85: {45, 51, 85} are all within 40 ticks (85 - 45 = 40 <= 40) -> pins!
        assertTrue(evaluator.shouldPinChunk(key, 85L, 3, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertEquals(1, evaluator.pinnedCount());
        assertTrue(evaluator.isPinned(key, 85L));
    }

    @Test
    void singleFurnaceDoesNotPinWhileTwoActiveMachinesOrScheduledTicksDoPin() {
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator();

        // Single furnace (activeMechanicalBlockEntities == 1) never pins, even sustained over 50 ticks
        final long singleFurnaceKey = chunkKey(2, 0);
        for (long t = 100L; t < 150L; t++) {
            assertFalse(evaluator.shouldPinChunk(
                singleFurnaceKey, t, 0, 1, 0, ChunkExecutionMask.NONE, CALM_MSPT
            ));
        }
        assertEquals(0, evaluator.pinnedCount());

        // Two idle hoppers/furnaces with zero live work MUST NOT pin; with live work (>= 1 op/tick) -> pins
        final long dualIdleKey = chunkKey(3, 1);
        assertFalse(qualifyChunk(evaluator, dualIdleKey, 200L, 0, 2, 0));
        assertFalse(evaluator.isPinned(dualIdleKey, 202L));

        final long dualMachineKey = chunkKey(3, 0);
        assertTrue(qualifyChunk(evaluator, dualMachineKey, 200L, 0, 2, 1));
        assertTrue(evaluator.isPinned(dualMachineKey, 202L));

        // >= 2 scheduled block ticks sustained for 3 distinct ticks -> pins
        final long redstoneClockKey = chunkKey(4, 0);
        assertTrue(qualifyChunk(evaluator, redstoneClockKey, 200L, 2, 0, 0));
        assertTrue(evaluator.isPinned(redstoneClockKey, 202L));

        // >= 2 mechanical ops delta sustained for 3 distinct ticks -> pins
        final long hopperLineKey = chunkKey(5, 0);
        assertTrue(qualifyChunk(evaluator, hopperLineKey, 200L, 0, 0, 2));
        assertTrue(evaluator.isPinned(hopperLineKey, 202L));

        assertEquals(3, evaluator.pinnedCount());
    }

    @Test
    @SuppressWarnings("unchecked")
    void countActiveMechanicalBlockEntitiesAndLevelChunkCumulativeToDeltaTracking() {
        final HopperBlockEntity activeHopper = mock(HopperBlockEntity.class);
        final AbstractFurnaceBlockEntity activeFurnace = mock(AbstractFurnaceBlockEntity.class);
        final BrewingStandBlockEntity activeBrewing = mock(BrewingStandBlockEntity.class);
        final CrafterBlockEntity activeCrafter = mock(CrafterBlockEntity.class);
        final SpawnerBlockEntity activeSpawner = mock(SpawnerBlockEntity.class);
        final HopperBlockEntity removedHopper = mock(HopperBlockEntity.class);
        final BlockEntity nonMechanical = mock(BlockEntity.class);

        when(activeHopper.isRemoved()).thenReturn(false);
        when(activeFurnace.isRemoved()).thenReturn(false);
        when(activeBrewing.isRemoved()).thenReturn(false);
        when(activeCrafter.isRemoved()).thenReturn(false);
        when(activeSpawner.isRemoved()).thenReturn(false);
        when(removedHopper.isRemoved()).thenReturn(true);
        when(nonMechanical.isRemoved()).thenReturn(false);

        final Map<BlockPos, BlockEntity> blockEntities = new LinkedHashMap<>();
        blockEntities.put(new BlockPos(0, 64, 0), activeHopper);
        blockEntities.put(new BlockPos(1, 64, 0), activeFurnace);
        blockEntities.put(new BlockPos(2, 64, 0), activeBrewing);
        blockEntities.put(new BlockPos(3, 64, 0), activeCrafter);
        blockEntities.put(new BlockPos(4, 64, 0), activeSpawner);
        blockEntities.put(new BlockPos(5, 64, 0), removedHopper);
        blockEntities.put(new BlockPos(6, 64, 0), nonMechanical);

        final LevelChunk machineChunk = mock(LevelChunk.class);
        when(machineChunk.getBlockEntities()).thenReturn(blockEntities);
        assertEquals(5, ChunkFarmPinEvaluator.countActiveMechanicalBlockEntities(machineChunk));
        assertEquals(0, ChunkFarmPinEvaluator.countActiveMechanicalBlockEntities(null));

        // Verify LevelChunk overload uses per-tick delta (NOT cumulative total) and ignores blockGrowths
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator();
        final TickContainerAccess<Block> emptyBlockTicks = mock(TickContainerAccess.class);
        when(emptyBlockTicks.count()).thenReturn(0);

        final ChunkActivityCounters counters = new ChunkActivityCounters();
        // Record passive crop growth & ambient entity ticks only -> must NEVER pin
        for (int i = 0; i < 50; i++) {
            counters.recordBlockGrowth();
            counters.recordEntityTick();
        }
        final LevelChunk chunk = mock(LevelChunk.class);
        when(chunk.getBlockTicks()).thenReturn(emptyBlockTicks);
        when(chunk.getBlockEntities()).thenReturn(Map.of());
        when(chunk.paper$getExecutionMask()).thenReturn(ChunkExecutionMask.NONE);
        when(chunk.paper$getActivityCountersIfPresent()).thenReturn(counters);

        final long chunkKey = chunkKey(8, 9);
        for (long t = 10L; t < 20L; t++) {
            assertFalse(evaluator.shouldPinChunk(chunkKey, t, chunk, CALM_MSPT));
        }

        // One-shot burst of 10 redstone updates at tick 20, then counters stay at cumulative 10 -> MUST NOT pin!
        for (int i = 0; i < 10; i++) {
            counters.recordRedstoneUpdate();
        }
        assertFalse(evaluator.shouldPinChunk(chunkKey, 20L, chunk, CALM_MSPT)); // delta = 10 (sample 1/3)
        assertFalse(evaluator.shouldPinChunk(chunkKey, 21L, chunk, CALM_MSPT)); // delta = 0
        assertFalse(evaluator.shouldPinChunk(chunkKey, 22L, chunk, CALM_MSPT)); // delta = 0
        assertFalse(evaluator.shouldPinChunk(chunkKey, 23L, chunk, CALM_MSPT)); // delta = 0
        assertEquals(0, evaluator.pinnedCount());

        // Drain/reset counters mid-stream (total drops 10 -> 0) -> resets cleanly with zero delta
        counters.drainSnapshot();
        assertEquals(0, evaluator.computeMechanicalOpsDelta(chunkKey, 24L, counters));
        assertFalse(evaluator.shouldPinChunk(chunkKey, 25L, chunk, CALM_MSPT));

        // Sustained activity across distinct ticks after drain (redstone + hopper + piston) -> pins!
        counters.recordHopperTransfer();
        counters.recordHopperTransfer();
        assertFalse(evaluator.shouldPinChunk(chunkKey, 30L, chunk, CALM_MSPT)); // delta = 2 (sample 2/3 with tick 20)
        counters.recordPistonMove();
        counters.recordPistonMove();
        // Tick 20 was sample 1, tick 30 was sample 2, tick 31 is sample 3 -> pins!
        assertTrue(evaluator.shouldPinChunk(chunkKey, 31L, chunk, CALM_MSPT));
        assertTrue(evaluator.isPinned(chunkKey, 31L));

        // Counter drain followed immediately by 3 new ops (total 3 < previous 4) produces clean non-negative delta 3
        counters.drainSnapshot();
        counters.recordRedstoneUpdate();
        counters.recordHopperTransfer();
        counters.recordPistonMove();
        assertEquals(3, evaluator.computeMechanicalOpsDelta(chunkKey, 32L, counters));
    }

    @Test
    void graceWindowPersistsAcrossBriefClockPauseAndExpiresAfter100Ticks() {
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator();
        final long key = chunkKey(10, -4);

        // Qualify on ticks 100, 101, 102
        assertTrue(qualifyChunk(evaluator, key, 100L, 2, 0, 0));
        assertEquals(1, evaluator.pinnedCount());

        // Pause for 100 ticks (ticks 103..202 -> elapsed <= 100) stays pinned
        for (long t = 103L; t <= 202L; t++) {
            assertTrue(
                evaluator.shouldPinChunk(key, t, 0, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT),
                "Chunk must remain pinned within grace window at tick " + t
            );
        }

        // Refresh on final grace tick 202 extends grace window through tick 302
        assertTrue(evaluator.shouldPinChunk(key, 202L, 0, 2, 1, ChunkExecutionMask.NONE, CALM_MSPT));
        assertTrue(evaluator.shouldPinChunk(key, 302L, 0, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertEquals(1, evaluator.pinnedCount());

        // Tick 303 (elapsed == 101 > 100) expires and unpins cleanly
        assertFalse(evaluator.shouldPinChunk(key, 303L, 0, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertEquals(0, evaluator.pinnedCount());
        assertFalse(evaluator.isPinned(key, 303L));

        // After expiry, a single-tick blip at tick 500 MUST NOT re-pin immediately (requires fresh 3-tick qualification)
        assertFalse(evaluator.shouldPinChunk(key, 500L, 4, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertEquals(0, evaluator.pinnedCount());
    }

    @Test
    void lagSourceCutoffsAndEmergencyMsptImmediatelyDisqualifyOrYieldPinnedChunks() {
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator();

        // 1. pendingBlockTicks > 128 immediately unpins an already-pinned chunk
        final long kTicks = chunkKey(1, 0);
        assertTrue(qualifyChunk(evaluator, kTicks, 100L, 4, 0, 0));
        assertTrue(evaluator.isPinned(kTicks, 102L));
        assertFalse(evaluator.shouldPinChunk(kTicks, 103L, 129, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertFalse(evaluator.isPinned(kTicks, 103L));

        // 2. mechanicalOpsDelta > 256 immediately unpins an already-pinned chunk
        final long kOps = chunkKey(2, 0);
        assertTrue(qualifyChunk(evaluator, kOps, 100L, 0, 0, 8));
        assertTrue(evaluator.isPinned(kOps, 102L));
        assertFalse(evaluator.shouldPinChunk(kOps, 103L, 0, 0, 257, ChunkExecutionMask.NONE, CALM_MSPT));
        assertFalse(evaluator.isPinned(kOps, 103L));

        // 3. executionMask != NONE immediately unpins an already-pinned chunk
        final long kMasked = chunkKey(3, 0);
        assertTrue(qualifyChunk(evaluator, kMasked, 100L, 0, 3, 1));
        assertTrue(evaluator.isPinned(kMasked, 102L));
        assertFalse(evaluator.shouldPinChunk(
            kMasked, 103L, 0, 3, 1, ChunkExecutionMask.SUPPRESS_REDSTONE, CALM_MSPT
        ));
        assertFalse(evaluator.isPinned(kMasked, 103L));

        // 4. Emergency MSPT >= 48.0 and non-finite MSPT immediately yield (return false) even for pinned chunks
        final long kHealthy = chunkKey(4, 0);
        assertTrue(qualifyChunk(evaluator, kHealthy, 100L, 4, 2, 4));
        assertTrue(evaluator.isPinned(kHealthy, 102L));
        assertFalse(evaluator.shouldPinChunk(kHealthy, 103L, 4, 2, 4, ChunkExecutionMask.NONE, 48.0D));
        assertFalse(evaluator.shouldPinChunk(kHealthy, 104L, 4, 2, 4, ChunkExecutionMask.NONE, 55.0D));
        assertFalse(evaluator.shouldPinChunk(kHealthy, 105L, 4, 2, 4, ChunkExecutionMask.NONE, Double.NaN));
        assertFalse(evaluator.shouldPinChunk(
            kHealthy, 106L, 4, 2, 4, ChunkExecutionMask.NONE, Double.POSITIVE_INFINITY
        ));

        // Once MSPT recovers below 48.0 within grace window, healthy contraption resumes normally
        assertTrue(evaluator.shouldPinChunk(kHealthy, 107L, 4, 2, 4, ChunkExecutionMask.NONE, 32.0D));
    }

    @Test
    void maxPinnedChunksCapPrunesExpiredBeforeRejectingAndBoundsCandidates() {
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator();

        // Fill default maxPinnedChunks (64)
        for (int i = 0; i < 64; i++) {
            final long key = chunkKey(i, 0);
            assertTrue(qualifyChunk(evaluator, key, 100L + i, 2, 0, 0));
        }
        assertEquals(64, evaluator.pinnedCount());

        // 65th chunk qualifies at tick 170 while all 64 pins are still within 100-tick grace -> rejected at cap
        final long overflowKey = chunkKey(99, 0);
        assertFalse(qualifyChunk(evaluator, overflowKey, 168L, 2, 0, 0));
        assertEquals(64, evaluator.pinnedCount());
        assertFalse(evaluator.isPinned(overflowKey, 170L));

        // At tick 203, chunk 0 (lastActive 102, elapsed 101 > 100) has expired -> pruned before admitting new pin
        assertTrue(qualifyChunk(evaluator, overflowKey, 201L, 2, 0, 0));
        assertEquals(64, evaluator.pinnedCount());
        assertFalse(evaluator.isPinned(chunkKey(0, 0), 203L));
        assertTrue(evaluator.isPinned(overflowKey, 203L));

        // S-002: Thousands of single-tick blips across distinct idle chunks never cause unbounded candidate growth
        for (int i = 0; i < 1_000; i++) {
            assertFalse(evaluator.shouldPinChunk(
                chunkKey(10_000 + i, 5), 300L + (i / 10), 2, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT
            ));
        }
        assertTrue(evaluator.candidateCount() <= 256, "Candidate tracking must stay strictly bounded");
    }

    @Test
    void pruneExpiredUnpinClearNullChunkAndDisablePreventMemoryLeaks() {
        final AtomicReference<ChunkFarmPinEvaluator.Config> configRef =
            new AtomicReference<>(new ChunkFarmPinEvaluator.Config(
                true, 2, 2, 2, 3, 40L, 20L, 128, 256, 48.0D, 64
            ));
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator(configRef::get);

        final long k1 = chunkKey(1, 1);
        final long k2 = chunkKey(2, 2);
        final long k3 = chunkKey(3, 3);
        final long k4 = chunkKey(4, 4);

        assertTrue(qualifyChunk(evaluator, k1, 8L, 2, 0, 0));   // lastActive 10
        assertTrue(qualifyChunk(evaluator, k2, 23L, 0, 2, 1));  // lastActive 25
        assertTrue(qualifyChunk(evaluator, k3, 27L, 0, 0, 2));  // lastActive 29
        assertTrue(qualifyChunk(evaluator, k4, 28L, 2, 0, 0));  // lastActive 30
        assertEquals(4, evaluator.pinnedCount());

        // At tick 31: only k1 (lastActive 10, elapsed 21 > 20) is expired
        assertEquals(1, evaluator.pruneExpired(31L));
        assertEquals(3, evaluator.pinnedCount());
        assertFalse(evaluator.isPinned(k1, 31L));
        assertTrue(evaluator.isPinned(k2, 31L));

        // Explicit unpin on chunk unload removes immediately
        assertTrue(evaluator.unpin(k2));
        assertFalse(evaluator.unpin(k2));
        assertEquals(2, evaluator.pinnedCount());

        // Null LevelChunk (unloaded) immediately unpins k3 and returns false
        assertFalse(evaluator.shouldPinChunk(k3, 36L, (LevelChunk) null, CALM_MSPT));
        assertEquals(1, evaluator.pinnedCount());
        assertFalse(evaluator.isPinned(k3, 36L));

        // Disabling evaluator returns false and clears all remaining entries
        configRef.set(new ChunkFarmPinEvaluator.Config(
            false, 2, 2, 2, 3, 40L, 20L, 128, 256, 48.0D, 64
        ));
        assertFalse(evaluator.isPinned(k4, 37L));
        assertFalse(evaluator.shouldPinChunk(k4, 37L, 4, 4, 4, ChunkExecutionMask.NONE, CALM_MSPT));
        assertEquals(0, evaluator.pinnedCount());
        assertEquals(0, evaluator.candidateCount());

        evaluator.clear();
        assertEquals(0, evaluator.pinnedCount());
        assertEquals(0, evaluator.pruneExpired(100L));
    }

    @Test
    void splitAndMergePreserveFreshestActivePinsAndCandidatesWithinCap() {
        final ChunkFarmPinEvaluator.Config cfg =
            new ChunkFarmPinEvaluator.Config(true, 2, 2, 2, 3, 40L, 40L, 128, 256, 48.0D, 3);
        final ChunkFarmPinEvaluator regionA = new ChunkFarmPinEvaluator(cfg);
        final ChunkFarmPinEvaluator regionB = new ChunkFarmPinEvaluator(cfg);

        final long shared = chunkKey(1, 0);
        final long onlyA = chunkKey(2, 0);
        final long onlyB = chunkKey(3, 0);
        final long expiredB = chunkKey(4, 0);
        final long candidateB = chunkKey(5, 0);

        assertTrue(qualifyChunk(regionA, shared, 98L, 2, 0, 0));     // lastActive 100
        assertTrue(qualifyChunk(regionA, onlyA, 108L, 2, 0, 0));     // lastActive 110

        assertTrue(qualifyChunk(regionB, shared, 128L, 2, 0, 0));    // lastActive 130
        assertTrue(qualifyChunk(regionB, onlyB, 123L, 2, 0, 0));     // lastActive 125
        assertTrue(qualifyChunk(regionB, expiredB, 48L, 2, 0, 0));   // lastActive 50
        // 2-of-3 candidate on regionB
        assertFalse(regionB.shouldPinChunk(candidateB, 131L, 2, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));
        assertFalse(regionB.shouldPinChunk(candidateB, 132L, 2, 0, 0, ChunkExecutionMask.NONE, CALM_MSPT));

        final ChunkFarmPinEvaluator splitChild = regionA.copyForSplit();
        assertEquals(2, splitChild.pinnedCount());
        assertTrue(splitChild.isPinned(shared, 135L));

        // Merge regionB into regionA at tick 135: expiredB skipped, shared keeps fresher tick 130
        regionA.mergeFrom(regionB, 135L);
        assertEquals(3, regionA.pinnedCount());
        assertFalse(regionA.isPinned(expiredB, 135L));
        assertTrue(regionA.isPinned(onlyB, 135L));
        // Fresher timestamp (130) keeps shared alive at tick 165 (would have expired from tick 100)
        assertTrue(regionA.isPinned(shared, 165L));
        // Merged candidate progress from regionB is preserved
        assertEquals(1, regionA.candidateCount());

        // 1-arg mergeFrom overload also merges safely into an empty target
        final ChunkFarmPinEvaluator target = new ChunkFarmPinEvaluator(cfg);
        target.mergeFrom(regionA);
        assertEquals(3, target.pinnedCount());
        assertTrue(target.isPinned(shared, 165L));
    }

    @Test
    void idleHoppersNeverSaturateCapEmergencyYieldSuppressesIsPinnedAndBaselineSweepStaysSafe() {
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator();

        // 1. 64 chunks with 2 idle hoppers (0 ops, 0 ticks) must never saturate the 64-pin cap
        for (int i = 0; i < 64; i++) {
            assertFalse(qualifyChunk(evaluator, chunkKey(i, 10), 100L, 0, 2, 0));
        }
        assertEquals(0, evaluator.pinnedCount(), "Idle mechanical block entities must not occupy pin slots");

        // A real active farm (2 hoppers + 1 op/tick) qualifies cleanly
        final long farmKey = chunkKey(500, 500);
        assertTrue(qualifyChunk(evaluator, farmKey, 120L, 0, 2, 1));
        assertEquals(1, evaluator.pinnedCount());
        assertTrue(evaluator.isPinned(farmKey, 122L));

        // 2. Emergency MSPT (>= 48ms) must suppress BOTH shouldPinChunk() AND isPinned(), then recover cleanly
        assertFalse(evaluator.shouldPinChunk(farmKey, 123L, 0, 2, 1, ChunkExecutionMask.NONE, 49.0D));
        assertFalse(evaluator.isPinned(farmKey, 123L), "isPinned must return false while emergency MSPT yield is active");
        assertTrue(evaluator.shouldPinChunk(farmKey, 124L, 0, 2, 1, ChunkExecutionMask.NONE, 32.0D));
        assertTrue(evaluator.isPinned(farmKey, 124L), "isPinned must resume once MSPT recovers below emergency ceiling");

        // 3. Sweeping >512 chunks never evicts a pinned farm's baseline, and unknown baselines seed conservatively at 0
        final ChunkActivityCounters farmCounters = new ChunkActivityCounters();
        for (int i = 0; i < 310; i++) {
            farmCounters.recordHopperTransfer();
        }
        // First observation of cumulative 310 seeds baseline conservatively (delta = 0, not 310 > 256)
        assertEquals(0, evaluator.computeMechanicalOpsDelta(farmKey, 125L, farmCounters));

        // Sweep 520 unrelated chunks (> 512 baseline cap)
        final ChunkActivityCounters sweepCounters = new ChunkActivityCounters();
        sweepCounters.recordRedstoneUpdate();
        for (int i = 0; i < 520; i++) {
            evaluator.computeMechanicalOpsDelta(chunkKey(10_000 + i, 0), 126L + (i / 100), sweepCounters);
        }

        // Add 5 legitimate ops to the pinned farm: baseline survived sweep -> delta is exactly 5 (not 315 > 256!)
        for (int i = 0; i < 5; i++) {
            farmCounters.recordHopperTransfer();
        }
        assertEquals(5, evaluator.computeMechanicalOpsDelta(farmKey, 132L, farmCounters));

        // Even for a brand-new/evicted chunk whose counter already sits at 315, first observation returns 0
        final long uncachedKey = chunkKey(99_999, 99_999);
        assertEquals(0, evaluator.computeMechanicalOpsDelta(uncachedKey, 133L, farmCounters));
    }
}
