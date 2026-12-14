package dev.leafcraft.goldleaf.scheduler;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.compute.ConfinedMobEpochFolder;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.network.CompressedWireSliceCache;
import dev.leafcraft.goldleaf.network.DormantTrackerPark;
import dev.leafcraft.goldleaf.storage.ColdChunkSavePolicy;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.WaveChunkArena;
import dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals;
import dev.leafcraft.goldleaf.threading.SpawnRateBudget;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.util.ReferenceCountUtil;
import io.papermc.paper.spi.ChunkActivityCounters;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.spi.RegionLocalRegistry;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.DataFormatException;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Targeted pure-Java unit coverage for {@link DormantTrackerPark}, {@link SpawnPacingController},
 * {@link AdaptiveChunkGenBackpressure}, {@link ColdChunkSavePolicy}, {@link WaveChunkArena},
 * {@link LcaResidencyManager}, and {@link RegionChunkPacer}.
 */
final class SchedulerNetworkStorageCoverageTest {

    private static RegionizedWorldData allocateMinimalWorldData() throws Exception {
        final Field unsafeField = Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        final Unsafe unsafe = (Unsafe) unsafeField.get(null);
        final RegionizedWorldData data = (RegionizedWorldData) unsafe.allocateInstance(RegionizedWorldData.class);
        final Field trackerField = RegionizedWorldData.class.getDeclaredField("trackerEntities");
        trackerField.setAccessible(true);
        trackerField.set(data, new ReferenceList<>(new Entity[0]));
        final int slotCount = Math.max(32, RegionLocalRegistry.slotCount() + 4);
        final Field extField = RegionizedWorldData.class.getDeclaredField("paper$extensions");
        extField.setAccessible(true);
        extField.set(data, new Object[slotCount]);
        GoldLeafRegionLocals.SPAWN_RATE_BUDGET.set(data, new SpawnRateBudget());
        return data;
    }

    @Test
    void dormantTrackerParkCoversParkDirtyUnparkMergeSplitAndClear() throws Exception {
        final DormantTrackerPark park = new DormantTrackerPark();
        final RegionizedWorldData worldData = allocateMinimalWorldData();
        final RegionizedWorldData mergedInto = allocateMinimalWorldData();
        final RegionizedWorldData splitTarget = allocateMinimalWorldData();

        final Entity e1 = mock(Entity.class);
        when(e1.getId()).thenReturn(101);
        when(e1.isRemoved()).thenReturn(false);
        when(e1.chunkPosition()).thenReturn(new ChunkPos(2, 3));

        final Entity e2 = mock(Entity.class);
        when(e2.getId()).thenReturn(102);
        when(e2.isRemoved()).thenReturn(false);
        when(e2.chunkPosition()).thenReturn(new ChunkPos(2, 3));

        final Entity e3 = mock(Entity.class);
        when(e3.getId()).thenReturn(103);
        when(e3.isRemoved()).thenReturn(true);
        when(e3.chunkPosition()).thenReturn(new ChunkPos(2, 3));

        final NearbyPlayers.TrackedChunk tracked = mock(NearbyPlayers.TrackedChunk.class);
        when(tracked.goldleaf$getViewDistanceUpdateCount()).thenReturn(5L);
        final long chunkKey = CoordinateUtils.getChunkKey(2, 3);

        // Edge cases when empty / null / not in trackerEntities
        assertEquals(0, park.unparkDirtyChunks(worldData));
        park.unparkEntity(worldData, null, true);
        park.unparkEntity(worldData, e1, true);
        park.unparkAllInto(mergedInto);
        park.unparkAllOnSplit(4, new Long2ReferenceOpenHashMap<>());
        assertFalse(park.park(worldData, null, chunkKey, tracked, 5L));
        assertFalse(park.park(worldData, e1, chunkKey, null, 5L));
        assertFalse(park.park(worldData, e1, chunkKey, tracked, 5L)); // not in trackerEntities

        // Park e1, e2, e3
        worldData.trackerEntities.add(e1);
        worldData.trackerEntities.add(e2);
        worldData.trackerEntities.add(e3);
        assertTrue(park.park(worldData, e1, chunkKey, tracked, 5L));
        assertFalse(park.park(worldData, e1, chunkKey, tracked, 5L)); // duplicate
        assertTrue(park.park(worldData, e2, chunkKey, tracked, 5L));
        assertTrue(park.park(worldData, e3, chunkKey, tracked, 5L));
        assertEquals(3, park.totalParkedCount());
        assertEquals(3, park.parkedCountInChunk(chunkKey));
        assertEquals(0, park.parkedCountInChunk(9999L));

        // Clean chunk -> 0 unparked
        assertEquals(0, park.unparkDirtyChunks(worldData));

        // Unpark single entity (exercises swap-remove when not last)
        park.unparkEntity(worldData, e1, true);
        assertEquals(2, park.totalParkedCount());
        assertTrue(worldData.trackerEntities.contains(e1));
        park.unparkEntity(worldData, e1, true); // absent no-op

        // Dirty chunk -> unparks e2 (re-added) and e3 (removed, not re-added)
        when(tracked.goldleaf$getViewDistanceUpdateCount()).thenReturn(6L);
        assertEquals(2, park.unparkDirtyChunks(worldData));
        assertEquals(0, park.totalParkedCount());
        assertTrue(worldData.trackerEntities.contains(e2));
        assertFalse(worldData.trackerEntities.contains(e3));

        // Merge & split paths
        assertTrue(park.park(worldData, e1, chunkKey, tracked, 6L));
        park.unparkAllInto(mergedInto);
        assertTrue(mergedInto.trackerEntities.contains(e1));
        assertEquals(0, park.totalParkedCount());

        worldData.trackerEntities.add(e1);
        assertTrue(park.park(worldData, e1, chunkKey, tracked, 6L));
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionMap = new Long2ReferenceOpenHashMap<>();
        regionMap.put(CoordinateUtils.getChunkKey(2 >> 4, 3 >> 4), splitTarget);
        park.unparkAllOnSplit(4, regionMap);
        assertTrue(splitTarget.trackerEntities.contains(e1));
        assertEquals(0, park.totalParkedCount());
    }

    @Test
    void spawnPacingControllerCoversEmaTravelCachingAndRegionBudgets() throws Exception {
        assertEquals(0.0D, SpawnPacingController.nextHorizontalSpeedEma(Double.NaN, 0, 1, 1, 5.0D));
        assertEquals(8.0D, SpawnPacingController.nextHorizontalSpeedEma(0, 0, 500, 0, 10.0D), 1e-6D);
        assertTrue(SpawnPacingController.nextHorizontalSpeedEma(0, 0, 1, 0, 0.0D) > 0.0D);

        assertEquals(1, SpawnPacingController.nextFastTravelTicks(0, 12.0D, false, 10.0D));
        assertEquals(2, SpawnPacingController.nextFastTravelTicks(1, 0.0D, true, 10.0D));
        assertEquals(3, SpawnPacingController.nextFastTravelTicks(5, 2.0D, false, 10.0D));

        assertTrue(SpawnPacingController.isCategoryTravelDampable(MobCategory.MONSTER, false));
        assertTrue(SpawnPacingController.isCategoryTravelDampable(MobCategory.CREATURE, true));
        assertFalse(SpawnPacingController.isCategoryTravelDampable(MobCategory.CREATURE, false));
        assertFalse(SpawnPacingController.isCategoryTravelDampable(MobCategory.MISC, true));

        final ServerPlayer fast = mock(ServerPlayer.class);
        when(fast.isSpectator()).thenReturn(false);
        when(fast.goldleaf$isFastTraveling(10.0D, 20)).thenReturn(true);
        when(fast.getX()).thenReturn(8.0D);
        when(fast.getZ()).thenReturn(8.0D);

        final ServerPlayer walker = mock(ServerPlayer.class);
        when(walker.isSpectator()).thenReturn(false);
        when(walker.goldleaf$isFastTraveling(10.0D, 20)).thenReturn(false);
        when(walker.getX()).thenReturn(12.0D);
        when(walker.getZ()).thenReturn(12.0D);

        final ServerPlayer spectator = mock(ServerPlayer.class);
        when(spectator.isSpectator()).thenReturn(true);

        assertFalse(SpawnPacingController.hasAnyFastTravelingPlayer(null, 10.0D, 20));
        assertFalse(SpawnPacingController.hasAnyFastTravelingPlayer(List.of(walker, spectator), 10.0D, 20));
        assertTrue(SpawnPacingController.hasAnyFastTravelingPlayer(List.of(walker, fast), 10.0D, 20));

        final RegionizedWorldData wd = allocateMinimalWorldData();
        assertFalse(SpawnPacingController.prepareTickFastTravelers(wd, 100L, List.of(), 10.0D, 20));
        assertTrue(SpawnPacingController.prepareTickFastTravelers(wd, 100L, List.of(fast, spectator), 10.0D, 20));
        assertTrue(SpawnPacingController.prepareTickFastTravelers(null, 100L, List.of(fast), 10.0D, 20));

        final ReferenceList<ServerPlayer> inRange = new ReferenceList<>(new ServerPlayer[0]);
        inRange.add(fast);
        inRange.add(spectator);
        assertTrue(SpawnPacingController.areAllNearbyPlayersFastTravelingCached(
            wd, 100L, 0, 0, inRange, List.of(fast), 10.0D, 20
        ));
        // Second call hits per-tick chunk cache
        assertTrue(SpawnPacingController.areAllNearbyPlayersFastTravelingCached(
            wd, 100L, 0, 0, inRange, List.of(fast), 10.0D, 20
        ));
        // Far chunk outside 128b of fast-traveler short-circuits false
        assertFalse(SpawnPacingController.areAllNearbyPlayersFastTravelingCached(
            wd, 100L, 50, 50, inRange, List.of(fast), 10.0D, 20
        ));
        // Adding walker makes nearby chunk return false (farm safety)
        inRange.add(walker);
        assertFalse(SpawnPacingController.areAllNearbyPlayersFastTraveling(
            0, 0, inRange, List.of(fast, walker), 10.0D, 20
        ));
        // Fallback to localPlayers when inRange is null
        assertTrue(SpawnPacingController.areAllNearbyPlayersFastTraveling(
            0, 0, null, List.of(fast, spectator), 10.0D, 20
        ));
        assertFalse(SpawnPacingController.areAllNearbyPlayersFastTraveling(
            0, 0, null, List.of(fast, walker), 10.0D, 20
        ));

        // Region spawn budget accounting
        assertEquals(Integer.MAX_VALUE, SpawnPacingController.computeRemainingTickBudget(false, 35.0, 4, 40, 45.0, 0, 0));
        assertEquals(Integer.MAX_VALUE, SpawnPacingController.computeRemainingTickBudget(true, 35.0, 4, 40, 20.0, 0, 0));
        assertEquals(3, SpawnPacingController.computeRemainingTickBudget(true, 35.0, 4, 10, 40.0, 7, 0));

        final GoldLeafConfig.Entities cfg = new GoldLeafConfig.Entities();
        cfg.regionSpawnRateLimitEnabled = false;
        assertEquals(Integer.MAX_VALUE, SpawnPacingController.beginRegionSpawnTick(wd, 200L, cfg));
        cfg.regionSpawnRateLimitEnabled = true;
        SpawnPacingController.beginRegionSpawnTick(wd, 200L, cfg);
        assertEquals(5, SpawnPacingController.recordRegionNaturalSpawns(wd, 5, 0));
        assertEquals(Integer.MAX_VALUE, SpawnPacingController.recordRegionNaturalSpawns(wd, Integer.MAX_VALUE, 3));
        assertEquals(2, SpawnPacingController.recordRegionNaturalSpawns(wd, 5, 3));
    }

    @Test
    void regionChunkPacerCoversAimdMsptBudgetsSplitAndMerge() {
        final long t0 = TimeUnit.SECONDS.toNanos(100);
        final RegionChunkPacer pacer = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        assertEquals(1.0D, pacer.aimdScale(), 1e-6D);
        assertFalse(pacer.isPacingActive());
        assertEquals(1.0D, pacer.regionGenMsptScale(), 1e-6D);
        assertFalse(pacer.isGenMsptGatingActive());

        pacer.onTickStart(t0);
        assertEquals(t0, pacer.currentTickStartNanos());
        pacer.onTickEnd(TimeUnit.MILLISECONDS.toNanos(45), t0 + TimeUnit.MILLISECONDS.toNanos(45));
        assertTrue(pacer.regionEwmaMsptMs() >= 42.0D);
        assertTrue(pacer.isGenMsptGatingActive());
        assertEquals(0.0D, pacer.regionGenMsptScale(), 1e-6D);
        assertNotNull(pacer.dynamicSimController());
        assertNotNull(pacer.farmPinEvaluator());
        assertNotNull(pacer.chunkDrainPacer());
        pacer.sampleEffectiveSimulationDistance(10, 0.5, 0.5);
        pacer.recordChunkTaskDuration(500_000L);
        assertTrue(pacer.canDrainAnotherChunkTask(0L, 1_000_000L, false));
        assertTrue(pacer.computeChunkDrainBudgetNanos(t0 + 1_000_000L, 5_000_000L) > 0L);
        assertEquals(0L, pacer.computeChunkDrainBudgetNanos(t0, 0L));

        // Split & merge
        final RegionChunkPacer child = pacer.copyForSplit();
        child.mergeConservativeFrom(null);
        child.mergeConservativeFrom(pacer);

        // RegionGenBudget & allocateIntegerBudgets & urgency weight
        assertEquals(0, RegionChunkPacer.computeRegionGenBudget(0L, 2, 1.0, 10.0).totalBudget());
        assertEquals(0, RegionChunkPacer.computeRegionGenBudget(16L, 2, 1.0, 45.0).totalBudget());
        assertEquals(0, RegionChunkPacer.computeRegionGenBudget(16L, 2, 1.0, 36.0).minPerPlayer());
        assertEquals(1, RegionChunkPacer.computeRegionGenBudget(16L, 2, 1.0, 10.0).minPerPlayer());
        assertTrue(RegionChunkPacer.computeLookaheadUrgencyWeight(1, 6, true) > 1.0D);
        assertEquals(Map.of(), RegionChunkPacer.allocateIntegerBudgets(null, null, 10, 1));

        final Map<Long, Integer> demands = new LinkedHashMap<>();
        demands.put(1L, 0);
        demands.put(2L, 10);
        demands.put(3L, 10);
        final Map<Long, Double> weights = Map.of(2L, 3.0D, 3L, 1.0D);
        final Map<Long, Integer> grants = RegionChunkPacer.allocateIntegerBudgets(demands, weights, 9, 1);
        assertEquals(0, grants.get(1L));
        assertEquals(9, grants.get(2L) + grants.get(3L));
    }

    @Test
    @SuppressWarnings("deprecation")
    void coldChunkSavePolicyWaveChunkArenaAndLcaResidencyManagerCoverAllPaths() {
        final ColdChunkSavePolicy policy = new ColdChunkSavePolicy();
        assertNotNull(ColdChunkSavePolicy.global());
        policy.resetTelemetry();
        ColdChunkSavePolicy.enterNaturalTick();
        policy.shouldIgnoreNaturalTickModification();
        ColdChunkSavePolicy.exitNaturalTick();
        ColdChunkSavePolicy.resetNaturalTickDepth();

        assertFalse(policy.shouldSkipSave("w", true, true, false, false, 0L, 1L, false, 100L, 2));
        assertTrue(policy.shouldSkipSave("w", false, true, false, false, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("w", false, false, false, false, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("w", true, false, false, false, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("w", true, true, true, false, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("w", true, true, false, false, 150L, 1L, true, 100L, 2));
        assertTrue(policy.shouldSkipSave("w", true, true, false, false, 0L, 1L, true, 100L, 2));
        assertEquals(1, policy.recordFreshGeneration("w", 1L));
        assertEquals(2, policy.recordFreshGeneration("w", 1L));
        assertEquals(2, policy.revisitCount("w", 1L));
        assertEquals(0, policy.revisitCount("missing", 1L));
        assertFalse(policy.shouldSkipSave("w", true, true, false, false, 0L, 1L, true, 100L, 2));
        assertEquals(1L, policy.skippedLevelChunkSaves());
        assertEquals(1L, policy.skippedProtoChunkSaves());
        assertEquals(1L, policy.persistedModified());
        assertEquals(1L, policy.persistedWarm());
        assertEquals(1L, policy.persistedRevisited());
        assertTrue(policy.formatSummary().contains("skippedLevel=1"));

        // WaveChunkArena full state machine
        final WaveChunkArena arena = new WaveChunkArena(64, 4);
        assertNotNull(WaveChunkArena.global());
        assertEquals(64, arena.slotCount());
        assertEquals(4, arena.sectionsPerSlot());
        assertEquals(WaveChunkArena.STATE_FREE, arena.stateOf(-1));
        assertEquals(Long.MIN_VALUE, arena.chunkKeyOf(-1));
        assertEquals(0L, arena.acquiredNanosOf(-1));
        assertNull(arena.worldChunkKeyOf(-1));
        assertEquals(WaveChunkArena.FLAT_4BIT_SECTION_BYTES, arena.sectionFlatBuffer(-1, 0).length);

        final int s1 = arena.acquireForGpuGen("world", 42L);
        assertTrue(s1 >= 0);
        assertEquals(1, arena.activeSlots());
        assertTrue(arena.occupancyRatio() > 0.0D);
        assertFalse(arena.shouldDetachLongLived());
        assertEquals(42L, arena.chunkKeyOf(s1));
        assertTrue(arena.acquiredNanosOf(s1) > 0L);
        assertNotNull(arena.worldChunkKeyOf(s1));
        final byte[] buf = arena.sectionFlatBuffer(s1, 0);
        assertSame(buf, arena.sectionFlatBuffer(s1, 0));

        assertTrue(arena.markLive(s1));
        assertFalse(arena.markLive(-1));
        assertTrue(arena.tryBeginSave(s1));
        assertFalse(arena.tryBeginSave(-1));
        // Unload while save in flight -> STATE_UNLOADED_SAVING, then completeSave frees it
        assertTrue(arena.markUnloadedByChunkKey("world", 42L));
        assertEquals(WaveChunkArena.STATE_UNLOADED_SAVING, arena.stateOf(s1));
        assertEquals(1L, arena.deferredUnloadReleases());
        assertTrue(arena.completeSave(s1));
        assertEquals(WaveChunkArena.STATE_FREE, arena.stateOf(s1));
        assertEquals(0, arena.activeSlots());
        assertFalse(arena.completeSave(s1));
        assertFalse(arena.markUnloadedByChunkKey("world", 42L));

        // Direct unload from GPU_GEN & save completion while still loaded
        final int s2 = arena.acquireForGpuGen(77L);
        assertTrue(arena.markLive(s2));
        assertTrue(arena.tryBeginSave(s2));
        assertTrue(arena.completeSave(s2));
        assertEquals(WaveChunkArena.STATE_LIVE, arena.stateOf(s2));
        assertTrue(arena.markUnloadedByChunkKey(77L));
        assertEquals(0, arena.activeSlots());
        assertEquals(2L, arena.totalAcquires());
        assertEquals(0L, arena.exhaustionFallbacks());

        // LcaResidencyManager
        assertThrows(IllegalArgumentException.class, () -> new LcaResidencyManager(0));
        final LcaResidencyManager mgr = new LcaResidencyManager(16);
        assertNotNull(LcaResidencyManager.global());
        assertNull(mgr.getCacheIfPresent(null));
        assertNull(mgr.getCacheIfPresent("missing"));
        assertFalse(mgr.releaseBaseFrameIfClean("missing", 0, 0));
        mgr.onChunkBlockEdited("missing", 0, 0, 0, 0, 1);
        mgr.onChunkUnloaded("missing", 0, 0);
        mgr.onRegionTickEnd("missing", new long[] {0L}, 1);

        final RawChunkFrameSnapshot frame = mock(RawChunkFrameSnapshot.class);
        mgr.installBaseFrame("world", 1, 2, frame);
        assertEquals(1L, mgr.totalBaseFramesInstalled());
        mgr.onChunkBlockEdited("world", 1, 2, 0, 5, 10);
        mgr.onRegionTickEnd("world", new long[] {CoordinateUtils.getChunkKey(1, 2)}, 1);

        final LcaRegionStorageProvider sp = mock(LcaRegionStorageProvider.class);
        mgr.registerStorageProvider("world", sp);
        assertSame(sp, mgr.getStorageProvider("world"));
        assertNull(mgr.getStorageProvider(null));
        mgr.registerWorldgenBlockDictionary("world", new String[] {"minecraft:air"});
        mgr.registerWorldgenBlockDictionary(null, new String[] {"minecraft:air"});
        mgr.findUniqueResidentWorldWithStorage(1, 2);
        mgr.unregisterStorageProvider("world", sp);
        assertNull(mgr.getStorageProvider("world"));

        mgr.onChunkUnloaded("world", 1, 2);
        assertEquals(1L, mgr.totalChunksEvicted());
        mgr.evictWorld("world");
        mgr.clearAll();
    }

    @Test
    void confinedMobRecordsFarmPinMergeAndWireSliceDirectCompressionCoverAllBranches() throws Exception {
        // ConfinedMobEpochFolder MobEligibilityInput & FoldSnapshot equals/hashCode/toString/allPreconditionsMet
        final int[] ep1 = {1, 2, 3};
        final int[] ep2 = {1, 2, 4};
        final ConfinedMobEpochFolder.MobEligibilityInput inA =
            new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, true, 1, 2, 3, ep1, 100L);
        final ConfinedMobEpochFolder.MobEligibilityInput inSame =
            new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, true, 1, 2, 3, ep1.clone(), 100L);
        assertTrue(inA.allPreconditionsMet());
        final Object inASelf = inA;
        final Object otherObj = "other";
        assertEquals(inA, inASelf);
        assertEquals(inA, inSame);
        assertEquals(inA.hashCode(), inSame.hashCode());
        assertTrue(inA.toString().contains("chunk=(1,2)"));
        assertNotEquals(inA, otherObj);
        assertFalse(new ConfinedMobEpochFolder.MobEligibilityInput(false, true, true, true, 1, 2, 3, ep1, 100L).allPreconditionsMet());
        assertFalse(new ConfinedMobEpochFolder.MobEligibilityInput(true, false, true, true, 1, 2, 3, ep1, 100L).allPreconditionsMet());
        assertFalse(new ConfinedMobEpochFolder.MobEligibilityInput(true, true, false, true, 1, 2, 3, ep1, 100L).allPreconditionsMet());
        assertFalse(new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, false, 1, 2, 3, ep1, 100L).allPreconditionsMet());
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(false, true, true, true, 1, 2, 3, ep1, 100L));
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(true, false, true, true, 1, 2, 3, ep1, 100L));
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(true, true, false, true, 1, 2, 3, ep1, 100L));
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, false, 1, 2, 3, ep1, 100L));
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, true, 9, 2, 3, ep1, 100L));
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, true, 1, 9, 3, ep1, 100L));
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, true, 1, 2, 9, ep1, 100L));
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, true, 1, 2, 3, ep2, 100L));
        assertNotEquals(inA, new ConfinedMobEpochFolder.MobEligibilityInput(true, true, true, true, 1, 2, 3, ep1, 200L));

        final ConfinedMobEpochFolder.FoldSnapshot fs1 = new ConfinedMobEpochFolder.FoldSnapshot(1, 2, ep1, 50L, true);
        final ConfinedMobEpochFolder.FoldSnapshot fsSame = new ConfinedMobEpochFolder.FoldSnapshot(1, 2, ep1, 50L, true);
        final ConfinedMobEpochFolder.FoldSnapshot fsNull = new ConfinedMobEpochFolder.FoldSnapshot(1, 2, null, 50L, false);
        final Object fs1Self = fs1;
        assertEquals(fs1, fs1Self);
        assertEquals(fs1, fsSame);
        assertEquals(fs1.hashCode(), fsSame.hashCode());
        assertNotEquals(fs1, otherObj);
        assertNotEquals(fs1, fsNull);
        assertNotEquals(fs1, new ConfinedMobEpochFolder.FoldSnapshot(9, 2, ep1, 50L, true));
        assertNotEquals(fs1, new ConfinedMobEpochFolder.FoldSnapshot(1, 9, ep1, 50L, true));
        assertNotEquals(fs1, new ConfinedMobEpochFolder.FoldSnapshot(1, 2, ep2, 50L, true));
        assertNotEquals(fs1, new ConfinedMobEpochFolder.FoldSnapshot(1, 2, ep1, 99L, true));
        assertEquals(0, fsNull.watchedSectionEpochs().length);
        assertTrue(fs1.toString().contains("centerChunkX=1"));

        // ChunkFarmPinEvaluator mergeFrom & baseline pruning
        final ChunkFarmPinEvaluator.Config pinCfg = new ChunkFarmPinEvaluator.Config(
            true, 2, 2, 2, 2, 40, 200, 100, 100, 48.0D, 8
        );
        final ChunkFarmPinEvaluator evalA = new ChunkFarmPinEvaluator(pinCfg);
        final ChunkFarmPinEvaluator evalB = new ChunkFarmPinEvaluator(pinCfg);
        final ChunkActivityCounters c1 = new ChunkActivityCounters();
        c1.recordRedstoneUpdate();
        c1.recordHopperTransfer();
        final ChunkActivityCounters c2 = new ChunkActivityCounters();
        c2.recordRedstoneUpdate();
        c2.recordHopperTransfer();
        c2.recordPistonMove();
        for (int i = 0; i < 6; i++) {
            final long ck = CoordinateUtils.getChunkKey(i, 0);
            evalA.shouldPinChunk(ck, 10L, 4, 4, 4, 0, 15.0D);
            evalA.shouldPinChunk(ck, 11L, 4, 4, 4, 0, 15.0D);
            evalA.computeMechanicalOpsDelta(ck, 10L, c1);
            evalA.computeMechanicalOpsDelta(ck, 11L, c2);
        }
        for (int i = 3; i < 9; i++) {
            final long ck = CoordinateUtils.getChunkKey(i, 0);
            evalB.shouldPinChunk(ck, 12L, 4, 4, 4, 0, 15.0D);
            evalB.shouldPinChunk(ck, 13L, 4, 4, 4, 0, 15.0D);
            evalB.computeMechanicalOpsDelta(ck, 12L, c1);
            evalB.computeMechanicalOpsDelta(ck, 13L, c2);
        }
        // Candidate-only entry in evalB & evalA + baseline pruning
        evalB.shouldPinChunk(CoordinateUtils.getChunkKey(50, 50), 13L, 4, 4, 4, 0, 15.0D);
        evalA.shouldPinChunk(CoordinateUtils.getChunkKey(50, 50), 11L, 4, 4, 4, 0, 15.0D);
        evalA.computeMechanicalOpsDelta(CoordinateUtils.getChunkKey(50, 50), 11L, null);
        evalA.mergeFrom(evalB);
        final ChunkFarmPinEvaluator copy = evalA.copyForSplit();
        copy.mergeFrom(evalA, 15L);
        assertTrue(evalA.pinnedCount() > 0);
        evalA.pruneExpired(10_000L);

        // CompressedWireSliceCache direct zlib compression & decompression (native + JDK + corrupt)
        final CompressedWireSliceCache cache = new CompressedWireSliceCache(
            UnpooledByteBufAllocator.DEFAULT, 16, 1024L * 1024L, 4, true
        );
        final byte[] payload = new byte[4096];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 13);
        }
        final ByteBuf srcDirect = UnpooledByteBufAllocator.DEFAULT.directBuffer(payload.length);
        srcDirect.writeBytes(payload);
        try {
            final CompressedWireSliceCache.SliceKey k1 =
                new CompressedWireSliceCache.SliceKey("world", 1, 2, 10L);
            final CompressedWireSliceCache.SliceKey k2 =
                new CompressedWireSliceCache.SliceKey("world", 1, 2, 11L);
            cache.putEncodedSectionsDirect(k1, srcDirect, true);
            cache.putEncodedSectionsDirect(k1, srcDirect, true); // duplicate no-op
            cache.putEncodedSectionsDirect(k2, srcDirect, true); // supersedes k1 for same coord

            // Direct compress + decompress with native=true and native=false
            for (final boolean allowNative : new boolean[] {true, false}) {
                final ByteBuf comp = cache.compressZlibDirect(srcDirect, 4, allowNative);
                try {
                    final ByteBuf dec = cache.decompressZlibDirect(comp, payload.length, allowNative);
                    try {
                        final byte[] out = new byte[dec.readableBytes()];
                        dec.getBytes(dec.readerIndex(), out);
                        assertArrayEquals(payload, out);
                    } finally {
                        ReferenceCountUtil.safeRelease(dec);
                    }
                    // Native libdeflate enforces exact expectedUncompressedLen bound; JDK Inflater treats it as initial capacity.
                    if (allowNative) {
                        assertThrows(
                            DataFormatException.class,
                            () -> cache.decompressZlibDirect(comp, 8, true)
                        );
                    }
                } finally {
                    ReferenceCountUtil.safeRelease(comp);
                }
            }
            assertThrows(
                IllegalArgumentException.class,
                () -> cache.decompressZlibDirect(srcDirect, -1, true)
            );
            // Corrupt direct zlib stream -> DataFormatException
            final ByteBuf corrupt = UnpooledByteBufAllocator.DEFAULT.directBuffer(16);
            corrupt.writeBytes(new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
            try {
                assertThrows(
                    DataFormatException.class,
                    () -> cache.decompressZlibDirect(corrupt, 64, true)
                );
            } finally {
                ReferenceCountUtil.safeRelease(corrupt);
            }
            cache.resetForTest();
        } finally {
            ReferenceCountUtil.safeRelease(srcDirect);
        }
    }
}
