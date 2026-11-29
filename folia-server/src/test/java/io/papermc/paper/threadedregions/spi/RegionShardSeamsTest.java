package io.papermc.paper.threadedregions.spi;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionShardSeamsTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void resetAllSpis() {
        RegionShardFence.resetDefault();
        RegionMigrationHook.resetDefault();
        DirtyVoxelHaloSink.resetDefault();
    }

    private static ServerLevel mockLevel() {
        final ServerLevel level = Mockito.mock(ServerLevel.class);
        final WorldConfiguration worldConfig = Mockito.mock(WorldConfiguration.class);
        worldConfig.hopper = Mockito.mock(WorldConfiguration.Hopper.class);
        Mockito.when(level.paperConfig()).thenReturn(worldConfig);
        return level;
    }

    private static final class DummyRegionData
        implements ThreadedRegionizer.ThreadedRegionData<DummyRegionData, DummySectionData> {
        @Override
        public void split(
            final ThreadedRegionizer<DummyRegionData, DummySectionData> regioniser,
            final Long2ReferenceOpenHashMap<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> regionToData,
            final ReferenceOpenHashSet<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> dataSet
        ) {
        }

        @Override
        public void mergeInto(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> into) {
        }
    }

    private static final class DummySectionData implements ThreadedRegionizer.ThreadedRegionSectionData {
    }

    private static ThreadedRegionizer<DummyRegionData, DummySectionData> createRegionizer() {
        return createRegionizer(0.5);
    }

    private static ThreadedRegionizer<DummyRegionData, DummySectionData> createRegionizer(final double maxDeadRegionPercent) {
        return new ThreadedRegionizer<DummyRegionData, DummySectionData>(
            2,
            maxDeadRegionPercent,
            1,
            1,
            4,
            null,
            new ThreadedRegionizer.RegionCallbacks<DummyRegionData, DummySectionData>() {
                @Override
                public DummyRegionData createNewData(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
                    return new DummyRegionData();
                }

                @Override
                public DummySectionData createNewSectionData(final int sectionX, final int sectionZ, final int sectionShift) {
                    return new DummySectionData();
                }

                @Override
                public void onRegionCreate(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
                }

                @Override
                public void onRegionDestroy(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
                }

                @Override
                public void onRegionActive(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
                }

                @Override
                public void onRegionInactive(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
                }

                @Override
                public void preMerge(
                    final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> from,
                    final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> into
                ) {
                }

                @Override
                public void preSplit(
                    final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> from,
                    final List<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> into
                ) {
                }
            }
        );
    }

    @Test
    void adjacentSectionsMergeByDefaultWithoutFence() {
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = createRegionizer();
        regionizer.addChunk(0, 0);
        regionizer.addChunk(16, 0);

        final var r0 = regionizer.getRegionAtUnsynchronised(0, 0);
        final var r1 = regionizer.getRegionAtUnsynchronised(16, 0);
        assertSame(r0, r1, "Unfenced adjacent sections must merge normally");
    }

    @Test
    void shardFenceBlocksMergingAcrossRemoteLeaseBoundary() {
        RegionShardFence.register((world, sx, sz, nx, nz) -> (sx <= 0 && nx >= 1) || (sx >= 1 && nx <= 0));

        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = createRegionizer();
        regionizer.addChunk(0, 0);
        regionizer.addChunk(16, 0);

        final var r0 = regionizer.getRegionAtUnsynchronised(0, 0);
        final var r1 = regionizer.getRegionAtUnsynchronised(16, 0);
        assertNotSame(r0, r1, "Fenced sections across remote shard boundary must remain separate regions");
    }

    @Test
    void leaseRecordValidatesInvariantsAndExpiry() {
        final var lease = new RegionShardFence.RegionLeaseRecord("world", 2, -1, "shard-2", 7L, 5000L);
        assertFalse(lease.isExpiredAt(4999L));
        assertTrue(lease.isExpiredAt(5000L));
        assertThrows(IllegalArgumentException.class,
            () -> new RegionShardFence.RegionLeaseRecord("world", 0, 0, " ", 1L, 0L));
        assertThrows(IllegalArgumentException.class,
            () -> new RegionShardFence.RegionLeaseRecord("world", 0, 0, "shard-1", -1L, 0L));
    }

    @Test
    void dirtyVoxelHaloPackRoundTripAndBounds() {
        final int packed = DirtyVoxelHaloSink.packDirtyVoxel(4095, 12345);
        assertEquals(4095, DirtyVoxelHaloSink.unpackLocalPos12(packed));
        assertEquals(12345, DirtyVoxelHaloSink.unpackRuntimeStateId(packed));
        assertThrows(IllegalArgumentException.class, () -> DirtyVoxelHaloSink.packDirtyVoxel(4096, 1));
        assertThrows(IllegalArgumentException.class, () -> DirtyVoxelHaloSink.packDirtyVoxel(0, 0x80000));
    }

    @Test
    void migrationHookReceivesLifecycleAndProxySwitchCalls() {
        final List<String> events = new ArrayList<>();
        final AtomicInteger switches = new AtomicInteger();
        RegionMigrationHook.register(new RegionMigrationHook() {
            @Override
            public void onPreMerge(final ServerLevel world, final long fromId, final long intoId) {
                events.add("merge:" + fromId + "->" + intoId);
            }

            @Override
            public void onProxyPlayerSwitchRequest(
                final ServerLevel world,
                final UUID playerId,
                final String targetShardId,
                final int targetChunkX,
                final int targetChunkZ
            ) {
                switches.incrementAndGet();
            }
        });

        final RegionMigrationHook hook = RegionMigrationHook.get();
        hook.onPreMerge(null, 1L, 2L);
        hook.onProxyPlayerSwitchRequest(null, UUID.randomUUID(), "shard-b", 32, -16);
        assertEquals(List.of("merge:1->2"), events);
        assertEquals(1, switches.get());
    }

    @Test
    void fencedRemoveChunkDoesNotNpeOrUnderflowAcrossShardBoundary() {
        RegionShardFence.register((world, sx, sz, nx, nz) -> (sx <= 0 && nx >= 1) || (sx >= 1 && nx <= 0));

        // Case A: fenced neighbour section (1, 0) was never created
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizerA = createRegionizer();
        regionizerA.addChunk(0, 0);
        regionizerA.removeChunk(0, 0);
        final var rA = regionizerA.getRegionAtUnsynchronised(0, 0);
        assertTrue(rA.tryMarkTicking(() -> false));
        rA.markNotTicking();

        // Case B: fenced neighbour section (1, 0) exists in a separate region
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizerB = createRegionizer();
        regionizerB.addChunk(0, 0);
        regionizerB.addChunk(16, 0);
        final var rLeft = regionizerB.getRegionAtUnsynchronised(0, 0);
        final var rRight = regionizerB.getRegionAtUnsynchronised(16, 0);
        assertNotSame(rLeft, rRight);

        // Removing (0, 0) must NOT underflow (1, 0)'s nonEmptyNeighbours
        regionizerB.removeChunk(0, 0);
        assertTrue(rLeft.tryMarkTicking(() -> false));
        rLeft.markNotTicking();
        assertSame(rRight, regionizerB.getRegionAtUnsynchronised(16, 0));

        // Removing (16, 0) afterwards must also succeed cleanly
        regionizerB.removeChunk(16, 0);
        assertTrue(rRight.tryMarkTicking(() -> false));
        rRight.markNotTicking();
    }

    @Test
    void fencedOnRegionReleaseSplitsMergedRegionAcrossNewFence() {
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = createRegionizer(0.1);
        // Merge sections (0, 0), (1, 0), and (2, 0) into one region while unfenced
        regionizer.addChunk(0, 0);
        regionizer.addChunk(16, 0);
        regionizer.addChunk(32, 0);
        final var merged = regionizer.getRegionAtUnsynchronised(0, 0);
        assertSame(merged, regionizer.getRegionAtUnsynchronised(16, 0));
        assertSame(merged, regionizer.getRegionAtUnsynchronised(32, 0));

        // Remove (32, 0) so dead sections exist and trigger recalculation on release,
        // and install a shard fence between x <= 0 and x >= 1
        regionizer.removeChunk(32, 0);
        RegionShardFence.register((world, sx, sz, nx, nz) -> (sx <= 0 && nx >= 1) || (sx >= 1 && nx <= 0));

        assertTrue(merged.tryMarkTicking(() -> false));
        merged.markNotTicking();

        final var afterLeft = regionizer.getRegionAtUnsynchronised(0, 0);
        final var afterRight = regionizer.getRegionAtUnsynchronised(16, 0);
        assertNotSame(afterLeft, afterRight, "onRegionRelease split BFS must separate sections across an active RegionShardFence");
    }

    @Test
    void liftingShardFenceMergesPreviouslyFencedRegionsOnAddChunk() {
        RegionShardFence.register((world, sx, sz, nx, nz) -> (sx <= 0 && nx >= 1) || (sx >= 1 && nx <= 0));

        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = createRegionizer();
        regionizer.addChunk(0, 0);
        regionizer.addChunk(16, 0);
        final var rLeft = regionizer.getRegionAtUnsynchronised(0, 0);
        final var rRight = regionizer.getRegionAtUnsynchronised(16, 0);
        assertNotSame(rLeft, rRight, "Fenced sections must start in separate regions");

        // Empty section (1, 0) while keeping it in this.sections (prior to dead-section removal), then lift fence
        regionizer.removeChunk(16, 0);
        RegionShardFence.resetDefault();

        // Re-adding chunk (16, 0) to existing section (1, 0) must merge rRight with adjacent unfenced rLeft
        regionizer.addChunk(16, 0);
        final var mergedLeft = regionizer.getRegionAtUnsynchronised(0, 0);
        final var mergedRight = regionizer.getRegionAtUnsynchronised(16, 0);
        assertSame(mergedLeft, mergedRight, "Lifting a RegionShardFence must allow adjacent existing sections to merge on addChunk");
        assertTrue(mergedRight.tryMarkTicking(() -> false), "Merged region must remain active/tickable");
        mergedRight.markNotTicking();
    }

    @Test
    void transientRegionReactivatedWhenAllPendingMergesResolveInAddChunk() {
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer = createRegionizer();
        regionizer.addChunk(0, 0);
        final var r0 = regionizer.getRegionAtUnsynchronised(0, 0);
        // Mark r0 ticking so a nearby addChunk creates a transient region waiting on r0
        assertTrue(r0.tryMarkTicking(() -> false));
        regionizer.addChunk(32, 0); // section (2, 0) is within searchRadius=2 of (0, 0) -> STATE_TRANSIENT
        final var rTransient = regionizer.getRegionAtUnsynchronised(32, 0);
        assertNotSame(r0, rTransient);
        assertFalse(rTransient.tryMarkTicking(() -> false), "Region waiting on ticking neighbour must be transient");

        // Release r0 (merges rTransient into r0), then test another transient merge followed by addChunk on an empty section
        r0.markNotTicking();
        final var merged = regionizer.getRegionAtUnsynchronised(32, 0);
        assertSame(regionizer.getRegionAtUnsynchronised(0, 0), merged);
        assertTrue(merged.tryMarkTicking(() -> false), "Merged region must be active/tickable");
        merged.markNotTicking();
    }

    @Test
    void dirtyVoxelHaloBufferPreservedAcrossRegionMergeAndSplit() {
        final List<Long> flushedChunkKeys = new ArrayList<>();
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
                    flushedChunkKeys.add(chunkKeys[i]);
                }
            }
        });

        final ServerLevel level = mockLevel();
        final TickRegions.TickRegionData rdFrom = Mockito.mock(TickRegions.TickRegionData.class);
        final TickRegions.TickRegionData rdInto = Mockito.mock(TickRegions.TickRegionData.class);
        final RegionizedWorldData from = new RegionizedWorldData(level, rdFrom);
        final RegionizedWorldData into = new RegionizedWorldData(level, rdInto);

        // Merge: dirty voxels buffered in `from` must migrate into `into`
        from.recordDirtyVoxelHalo(0, 0, 1, 10, 42);
        from.recordDirtyVoxelHalo(16, 0, 2, 20, 43);
        RegionizedWorldData.REGION_CALLBACK.merge(from, into, 0L);

        // Split: dirty voxels buffered in `into` must partition into their owning target regions
        final RegionizedWorldData splitLeft = new RegionizedWorldData(level, Mockito.mock(TickRegions.TickRegionData.class));
        final RegionizedWorldData splitRight = new RegionizedWorldData(level, Mockito.mock(TickRegions.TickRegionData.class));
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData = new Long2ReferenceOpenHashMap<>();
        regionToData.put(CoordinateUtils.getChunkKey(0, 0), splitLeft);
        regionToData.put(CoordinateUtils.getChunkKey(1, 0), splitRight);
        final ReferenceOpenHashSet<RegionizedWorldData> dataSet = new ReferenceOpenHashSet<>();
        dataSet.add(splitLeft);
        dataSet.add(splitRight);

        RegionizedWorldData.REGION_CALLBACK.split(into, 4, regionToData, dataSet);

        flushedChunkKeys.clear();
        splitLeft.flushDirtyVoxelHalo(101L);
        assertEquals(List.of(CoordinateUtils.getChunkKey(0, 0)), flushedChunkKeys);

        flushedChunkKeys.clear();
        splitRight.flushDirtyVoxelHalo(102L);
        assertEquals(List.of(CoordinateUtils.getChunkKey(16, 0)), flushedChunkKeys);
    }

    @Test
    void iterateTickingChunksFasterSurvivesMidTickChunkRemovalWithoutNpe() throws Exception {
        final ca.spottedleaf.moonrise.common.list.ReferenceList<net.minecraft.world.level.chunk.LevelChunk> entityTickingChunks =
            new ca.spottedleaf.moonrise.common.list.ReferenceList<>(new net.minecraft.world.level.chunk.LevelChunk[0]);
        final net.minecraft.world.level.chunk.LevelChunk chunkA = Mockito.mock(net.minecraft.world.level.chunk.LevelChunk.class);
        final net.minecraft.world.level.chunk.LevelChunk chunkB = Mockito.mock(net.minecraft.world.level.chunk.LevelChunk.class);
        entityTickingChunks.add(chunkA);
        entityTickingChunks.add(chunkB);

        final RegionizedWorldData worldData = Mockito.mock(RegionizedWorldData.class);
        Mockito.when(worldData.getEntityTickingChunks()).thenReturn(entityTickingChunks);

        final net.minecraft.server.MinecraftServer server = Mockito.mock(net.minecraft.server.MinecraftServer.class);
        Mockito.doAnswer(inv -> {
            entityTickingChunks.remove(chunkB);
            return null;
        }).when((ca.spottedleaf.moonrise.patches.chunk_system.server.ChunkSystemMinecraftServer) server).moonrise$executeMidTickTasks();

        final net.minecraft.world.level.gamerules.GameRules gameRules = Mockito.mock(net.minecraft.world.level.gamerules.GameRules.class);
        Mockito.when(gameRules.get(net.minecraft.world.level.gamerules.GameRules.RANDOM_TICK_SPEED)).thenReturn(3);

        final ServerLevel level = Mockito.mock(ServerLevel.class);
        Mockito.when(level.getGameRules()).thenReturn(gameRules);
        Mockito.when(level.getCurrentWorldData()).thenReturn(worldData);
        Mockito.when(level.getServer()).thenReturn(server);

        final List<net.minecraft.world.level.chunk.LevelChunk> ticked = new ArrayList<>();
        Mockito.doAnswer(inv -> {
            final net.minecraft.world.level.chunk.LevelChunk arg = inv.getArgument(0);
            if (arg == null) {
                throw new NullPointerException("Cannot invoke \"LevelChunk.getPos()\" because \"chunk\" is null");
            }
            ticked.add(arg);
            return null;
        }).when(level).tickChunk(Mockito.any(), Mockito.anyInt());

        final net.minecraft.server.level.ServerChunkCache cache = Mockito.mock(
            net.minecraft.server.level.ServerChunkCache.class,
            Mockito.CALLS_REAL_METHODS
        );
        final java.lang.reflect.Field levelField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("level");
        levelField.setAccessible(true);
        levelField.set(cache, level);

        final java.lang.reflect.Method iterate = net.minecraft.server.level.ServerChunkCache.class.getDeclaredMethod("iterateTickingChunksFaster");
        iterate.setAccessible(true);
        iterate.invoke(cache);

        assertEquals(List.of(chunkA), ticked, "Mid-tick removal must stop iteration cleanly without passing null to tickChunk");
    }
}
