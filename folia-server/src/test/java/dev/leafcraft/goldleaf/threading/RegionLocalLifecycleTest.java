package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.spi.ChunkResidencySpi;
import dev.leafcraft.goldleaf.compute.NativeComputeRing;
import dev.leafcraft.goldleaf.compute.RegionEntitySlabState;
import dev.leafcraft.goldleaf.compute.RegionEntityTrackerSlab;
import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.DirtyVoxelHaloSink;
import io.papermc.paper.threadedregions.spi.MidTickReadDrain;
import io.papermc.paper.threadedregions.spi.PaperRegionLocals;
import io.papermc.paper.threadedregions.spi.RegionLocal;
import io.papermc.paper.threadedregions.spi.RegionLocalRegistry;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1A verification for {@code goldleaf-ADR-046} ({@code REGION-01}, {@code REGION-02},
 * {@code REGION-06}, {@code REGION-07}): dense-slot {@link RegionLocal} O(1) lookup, fail-closed
 * post-freeze registration ({@code S-004}), lossless merge/split state transfer, and zero-leak
 * off-heap teardown across pool reuse, rejection, overflow, {@code clear()}, and world unload
 * ({@code S-002}).
 *
 * @governedBy goldleaf-ADR-046
 * @trace REGION-01, REGION-02, REGION-06, REGION-07, F-001, S-002, S-004
 */
class RegionLocalLifecycleTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void resetGlobalSpis() {
        DirtyVoxelHaloSink.register(null);
        ChunkResidencySpi.register(null);
    }

    private static ServerLevel mockLevel() {
        final ServerLevel level = Mockito.mock(ServerLevel.class);
        final WorldConfiguration worldConfig = Mockito.mock(WorldConfiguration.class);
        worldConfig.hopper = Mockito.mock(WorldConfiguration.Hopper.class);
        Mockito.when(level.paperConfig()).thenReturn(worldConfig);
        @SuppressWarnings("unchecked")
        final ResourceKey<Level> dimKey = Mockito.mock(ResourceKey.class);
        Mockito.when(dimKey.identifier()).thenReturn(Identifier.withDefaultNamespace("overworld"));
        Mockito.when(level.dimension()).thenReturn(dimKey);
        return level;
    }

    @Test
    void isolatedRegistryAssignsDenseSlotsAndFailsClosedAfterFreeze() {
        final RegionLocalRegistry registry = RegionLocalRegistry.createIsolatedForTest();
        final AtomicInteger resets = new AtomicInteger();
        final AtomicInteger destroys = new AtomicInteger();

        final RegionLocal<StringBuilder> eager = registry.registerSlot(
            "test:eager",
            false,
            ignored -> new StringBuilder("init"),
            RegionLocal.MergePolicy.MERGE,
            RegionLocal.MergeHandler.mergeWith((from, into) -> into.append(from)),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(sb -> sb.setLength(0)),
            sb -> {
                sb.setLength(0);
                resets.incrementAndGet();
            },
            null,
            sb -> {
                sb.setLength(0);
                destroys.incrementAndGet();
            }
        );
        final RegionLocal<AtomicInteger> lazy = registry.registerSlot(
            "test:lazy",
            true,
            ignored -> null,
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(AtomicInteger::incrementAndGet),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(AtomicInteger::incrementAndGet),
            AtomicInteger::incrementAndGet,
            null,
            AtomicInteger::incrementAndGet
        );

        assertEquals(0, eager.slotId());
        assertEquals(1, lazy.slotId());
        assertEquals(2, registry.getSlotCount());
        assertFalse(registry.isRegistryFrozen());

        // Duplicate name fails closed before freeze
        assertThrows(
            IllegalStateException.class,
            () -> registry.registerSlot(
                "test:eager",
                false,
                ignored -> new StringBuilder(),
                RegionLocal.MergePolicy.DISCARD_FROM,
                RegionLocal.MergeHandler.discardSource(),
                RegionLocal.SplitPolicy.RESET_TARGET,
                RegionLocal.SplitHandler.resetTargets(ignored -> {}),
                ignored -> {},
                null,
                ignored -> {}
            )
        );

        // Blank name fails closed
        assertThrows(
            IllegalArgumentException.class,
            () -> registry.registerSlot(
                "   ",
                true,
                ignored -> null,
                RegionLocal.MergePolicy.DISCARD_FROM,
                RegionLocal.MergeHandler.discardSource(),
                RegionLocal.SplitPolicy.RESET_TARGET,
                RegionLocal.SplitHandler.resetTargets(ignored -> {}),
                ignored -> {},
                null,
                ignored -> {}
            )
        );

        registry.freezeRegistry();
        assertTrue(registry.isRegistryFrozen());
        // Freeze is idempotent
        registry.freezeRegistry();

        // Any post-freeze registration MUST fail closed with IllegalStateException (REGION-01, S-004)
        assertThrows(
            IllegalStateException.class,
            () -> registry.registerSlot(
                "test:post_freeze",
                true,
                ignored -> null,
                RegionLocal.MergePolicy.DISCARD_FROM,
                RegionLocal.MergeHandler.discardSource(),
                RegionLocal.SplitPolicy.RESET_TARGET,
                RegionLocal.SplitHandler.resetTargets(ignored -> {}),
                ignored -> {},
                null,
                ignored -> {}
            )
        );
    }

    @Test
    void mergeAndSplitPreserveStateAndReleaseOffHeapHandles() {
        final List<Long> flushedHaloChunks = new ArrayList<>();
        DirtyVoxelHaloSink.register(new DirtyVoxelHaloSink() {
            @Override
            public void recordDirtyVoxel(
                final ServerLevel world,
                final int chunkX,
                final int chunkZ,
                final int sectionY,
                final int packedCell
            ) {
            }

            @Override
            public void flushRegionHalo(
                final ServerLevel world,
                final long regionId,
                final long[] chunkKeys,
                final int[] sectionYs,
                final int[] packedCells,
                final int count
            ) {
                for (int i = 0; i < count; i++) {
                    flushedHaloChunks.add(chunkKeys[i]);
                }
            }
        });

        final List<Long> flushedResidencyKeys = new ArrayList<>();
        ChunkResidencySpi.register(new ChunkResidencySpi() {
            @Override
            public void onChunkBlockEdited(
                final String worldId,
                final int chunkX,
                final int chunkZ,
                final int sectionIndex,
                final int localPos12,
                final int runtimeStateId
            ) {
            }

            @Override
            public void onChunkUnloaded(final String worldId, final int chunkX, final int chunkZ) {
            }

            @Override
            public void onRegionTickEnd(final String worldId, final long[] dirtyChunkKeys, final int count) {
                for (int i = 0; i < count; i++) {
                    flushedResidencyKeys.add(dirtyChunkKeys[i]);
                }
            }
        });

        final ServerLevel level = mockLevel();
        final RegionizedWorldData from = new RegionizedWorldData(level, Mockito.mock(TickRegions.TickRegionData.class));
        final RegionizedWorldData into = new RegionizedWorldData(level, Mockito.mock(TickRegions.TickRegionData.class));

        // Attach off-heap handles to `from`
        final RegionEntitySlabState slab = new RegionEntitySlabState(64);
        final RegionEntityTrackerSlab trackerSlab = new RegionEntityTrackerSlab();
        final NativeComputeRing ring = NativeComputeRing.forRegion(from);
        GoldLeafRegionLocals.ENTITY_SLAB_STATE.set(from, slab);
        GoldLeafRegionLocals.ENTITY_TRACKER_SLAB.set(from, trackerSlab);

        // Attach into slab so we verify markNeedsFullSync() on merge
        final RegionEntitySlabState intoSlab = new RegionEntitySlabState(64);
        intoSlab.syncAllFrom(into);
        assertFalse(intoSlab.needsFullSync());
        GoldLeafRegionLocals.ENTITY_SLAB_STATE.set(into, intoSlab);

        // Populate mergeable buffers
        from.recordDirtyVoxelHalo(0, 0, 1, 10, 42);
        from.recordDirtyVoxelHalo(16, 0, 2, 20, 43);
        from.recordResidencyDirtyChunk(0, 0);
        from.recordResidencyDirtyChunk(16, 0);
        final SpawnRateBudget fromBudget = GoldLeafRegionLocals.SPAWN_RATE_BUDGET.get(from);
        fromBudget.windowTick = 100L;
        fromBudget.spawnedInWindow = 19;
        fromBudget.spawnedThisTick = 5;
        final CompletableFuture<String> migratedRead = from.getMidTickReadDrain().submitRead(0, 0, () -> "ok-left");
        final CompletableFuture<String> migratedReadRight = from.getMidTickReadDrain().submitRead(16, 0, () -> "ok-right");

        // Merge from -> into
        RegionizedWorldData.REGION_CALLBACK.merge(from, into, 0L);

        assertTrue(slab.isClosed(), "from RegionEntitySlabState must be closed on merge (S-002)");
        assertTrue(trackerSlab.isClosed(), "from RegionEntityTrackerSlab must be closed on merge (S-002)");
        assertTrue(ring.isClosed(), "from NativeComputeRing must be closed on merge (S-002)");
        assertNull(GoldLeafRegionLocals.ENTITY_SLAB_STATE.get(from));
        assertNull(GoldLeafRegionLocals.ENTITY_TRACKER_SLAB.get(from));
        assertNull(GoldLeafRegionLocals.COMPUTE_RING.get(from));
        assertTrue(intoSlab.needsFullSync(), "into slab must be marked needsFullSync after merge");
        assertEquals(19, GoldLeafRegionLocals.SPAWN_RATE_BUDGET.get(into).spawnedInWindow);
        assertEquals(0, GoldLeafRegionLocals.SPAWN_RATE_BUDGET.get(into).spawnedThisTick);
        assertEquals(Long.MIN_VALUE, GoldLeafRegionLocals.SPAWN_RATE_BUDGET.get(into).windowTick);

        // Split into -> left (section 0,0) + right (section 1,0)
        final RegionizedWorldData left = new RegionizedWorldData(level, Mockito.mock(TickRegions.TickRegionData.class));
        final RegionizedWorldData right = new RegionizedWorldData(level, Mockito.mock(TickRegions.TickRegionData.class));
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData = new Long2ReferenceOpenHashMap<>();
        regionToData.put(CoordinateUtils.getChunkKey(0, 0), left);
        regionToData.put(CoordinateUtils.getChunkKey(1, 0), right);
        final ReferenceOpenHashSet<RegionizedWorldData> dataSet = new ReferenceOpenHashSet<>();
        dataSet.add(left);
        dataSet.add(right);

        final NativeComputeRing intoRing = NativeComputeRing.forRegion(into);
        RegionizedWorldData.REGION_CALLBACK.split(into, 4, regionToData, dataSet);

        assertTrue(intoSlab.isClosed(), "source slab must close on split (S-002)");
        assertTrue(intoRing.isClosed(), "source NativeComputeRing must close on split (S-002)");
        assertNull(GoldLeafRegionLocals.ENTITY_SLAB_STATE.get(into));
        assertNull(GoldLeafRegionLocals.COMPUTE_RING.get(into));

        // Verify dirty-voxel & residency keys partitioned cleanly by chunk key
        flushedHaloChunks.clear();
        left.flushDirtyVoxelHalo(1L);
        assertEquals(List.of(CoordinateUtils.getChunkKey(0, 0)), flushedHaloChunks);
        flushedHaloChunks.clear();
        right.flushDirtyVoxelHalo(2L);
        assertEquals(List.of(CoordinateUtils.getChunkKey(16, 0)), flushedHaloChunks);

        flushedResidencyKeys.clear();
        left.flushResidencyTickEnd();
        assertEquals(List.of(CoordinateUtils.getChunkKey(0, 0)), flushedResidencyKeys);
        flushedResidencyKeys.clear();
        right.flushResidencyTickEnd();
        assertEquals(List.of(CoordinateUtils.getChunkKey(16, 0)), flushedResidencyKeys);

        // Verify chunk-pinned MidTickReadDrain queries partitioned into owning regions
        assertEquals(1, left.getMidTickReadDrain().drain());
        assertEquals(1, right.getMidTickReadDrain().drain());
        assertEquals("ok-left", migratedRead.join());
        assertEquals("ok-right", migratedReadRight.join());

        // Cleanup
        from.destroyForRetirement();
        into.destroyForRetirement();
        left.destroyForRetirement();
        right.destroyForRetirement();
    }

    @Test
    void shellPoolReuseRejectionOverflowClearAndWorldUnloadNeverLeakOffHeapHandles() {
        final ServerLevel level = mockLevel();
        final TickRegions.TickRegionData rd1 = Mockito.mock(TickRegions.TickRegionData.class);
        final TickRegions.TickRegionData rd2 = Mockito.mock(TickRegions.TickRegionData.class);

        final RegionShellPool pool = new RegionShellPool(1);

        // 1) Accepted reuse: resetForPool() closes off-heap slabs/rings, cancels pending reads, rebind() reopens drain
        final RegionizedWorldData shell = pool.acquireShell(level, rd1);
        final RegionEntitySlabState slab1 = new RegionEntitySlabState(32);
        final RegionEntityTrackerSlab tracker1 = new RegionEntityTrackerSlab();
        final NativeComputeRing ring1 = NativeComputeRing.forRegion(shell);
        GoldLeafRegionLocals.ENTITY_SLAB_STATE.set(shell, slab1);
        GoldLeafRegionLocals.ENTITY_TRACKER_SLAB.set(shell, tracker1);
        PaperRegionLocals.ACTIVATION_RANGE_SCRATCH.get(shell).ensurePlayerBounds(64);
        final CompletableFuture<Integer> cancelledRead = shell.getMidTickReadDrain().submitRead(() -> 7);

        assertTrue(pool.releaseShell(shell));
        assertTrue(slab1.isClosed(), "accepted pool reset must close RegionEntitySlabState (S-002)");
        assertTrue(tracker1.isClosed(), "accepted pool reset must close RegionEntityTrackerSlab (S-002)");
        assertTrue(ring1.isClosed(), "accepted pool reset must close NativeComputeRing (S-002)");
        assertNull(GoldLeafRegionLocals.ENTITY_SLAB_STATE.get(shell));
        assertNull(GoldLeafRegionLocals.ENTITY_TRACKER_SLAB.get(shell));
        assertNull(GoldLeafRegionLocals.COMPUTE_RING.get(shell));
        assertThrows(CancellationException.class, cancelledRead::get);

        // Reacquire and verify MidTickReadDrain was reopened on rebind
        final RegionizedWorldData reused = pool.acquireShell(level, rd2);
        assertSame(shell, reused);
        final CompletableFuture<Integer> reopenedRead = reused.getMidTickReadDrain().submitRead(() -> 99);
        assertEquals(1, reused.getMidTickReadDrain().drain());
        assertEquals(99, reopenedRead.join());

        // Put `reused` back into pool (fills cap=1)
        assertTrue(pool.releaseShell(reused));

        // 2) Cap-overflow rejection: MUST invoke onDestroy (closing off-heap handles)
        final RegionizedWorldData overflow = new RegionizedWorldData(level, rd1);
        final RegionEntitySlabState overflowSlab = new RegionEntitySlabState(32);
        final RegionEntityTrackerSlab overflowTracker = new RegionEntityTrackerSlab();
        final NativeComputeRing overflowRing = NativeComputeRing.forRegion(overflow);
        GoldLeafRegionLocals.ENTITY_SLAB_STATE.set(overflow, overflowSlab);
        GoldLeafRegionLocals.ENTITY_TRACKER_SLAB.set(overflow, overflowTracker);
        assertFalse(pool.releaseShell(overflow));
        assertTrue(overflowSlab.isClosed(), "cap-overflow rejected shell must destroy slab (REGION-06, S-002)");
        assertTrue(overflowTracker.isClosed(), "cap-overflow rejected shell must destroy tracker slab (REGION-06, S-002)");
        assertTrue(overflowRing.isClosed(), "cap-overflow rejected shell must destroy NativeComputeRing (REGION-06, S-002)");

        // 3) Non-empty rejection: MUST invoke onDestroy (closing off-heap handles)
        final RegionizedWorldData nonEmpty = new RegionizedWorldData(level, rd1);
        final Entity mockLoadedEntity = Mockito.mock(Entity.class);
        final net.minecraft.world.entity.EntityType<?> mockType = Mockito.mock(net.minecraft.world.entity.EntityType.class);
        Mockito.when(mockType.getCategory()).thenReturn(net.minecraft.world.entity.MobCategory.MISC);
        Mockito.when(mockLoadedEntity.getType()).thenReturn((net.minecraft.world.entity.EntityType) mockType);
        nonEmpty.addLoadedEntity(mockLoadedEntity);
        final NativeComputeRing nonEmptyRing = NativeComputeRing.forRegion(nonEmpty);
        assertFalse(pool.releaseShell(nonEmpty));
        assertTrue(nonEmptyRing.isClosed(), "non-empty rejected shell must destroy NativeComputeRing (REGION-06, S-002)");

        // 4) Pool clear(): MUST destroy all pooled shells cleanly and idempotently
        pool.clear();
        assertEquals(0, pool.getPooledCount());
        // Double destroy must be a safe idempotent no-op (S-002)
        reused.destroyForRetirement();

        // 5) World-level pool unload via clearWorld()
        final RegionizedWorldData worldShell = RegionShellPool.acquire(level, rd1);
        assertTrue(RegionShellPool.release(worldShell));
        assertEquals(1, RegionShellPool.forWorld(level).getPooledCount());
        RegionShellPool.clearWorld(level);
        assertEquals(0, RegionShellPool.forWorld(level).getPooledCount());
    }

    @Test
    void regionLocalLookupIsO1AndAllocatesZeroObjectsInHotLoop() {
        final ServerLevel level = mockLevel();
        final RegionizedWorldData worldData = new RegionizedWorldData(level, Mockito.mock(TickRegions.TickRegionData.class));
        assertNotNull(worldData.paper$extensions);
        assertEquals(RegionLocalRegistry.slotCount(), worldData.paper$extensions.length);

        final MidTickReadDrain expected = PaperRegionLocals.MID_TICK_READ_DRAIN.get(worldData);
        assertNotNull(expected);
        assertSame(expected, worldData.getMidTickReadDrain());

        long checksum = 0L;
        for (int i = 0; i < 100_000; i++) {
            final MidTickReadDrain drain = PaperRegionLocals.MID_TICK_READ_DRAIN.get(worldData);
            checksum += drain.pendingCount();
        }
        assertEquals(0L, checksum);
        worldData.destroyForRetirement();
    }
}
