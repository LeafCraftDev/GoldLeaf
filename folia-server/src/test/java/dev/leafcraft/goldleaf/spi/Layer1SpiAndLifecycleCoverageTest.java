package dev.leafcraft.goldleaf.spi;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.DirectVisualStreamSpi;
import ca.spottedleaf.moonrise.spi.SectionLifecycleSpi;
import ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi;
import dev.leafcraft.goldleaf.compute.TicklessEntityScheduler;
import dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.network.DeferredChunkSectionCodec;
import dev.leafcraft.goldleaf.network.SharedBroadcastPacketEncoder;
import dev.leafcraft.goldleaf.storage.AutosaveLcaPackCoordinator;
import dev.leafcraft.goldleaf.storage.VramChunkTierCache;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.spi.PaperCompatStatusSpi.EntityStatusSnapshot;
import io.papermc.paper.spi.PaperCompatStatusSpi.RegionStatusDelta;
import io.papermc.paper.spi.PaperCompatStatusSpi.ServerMetricsSnapshot;
import io.papermc.paper.spi.PaperThreadingSpi;
import io.papermc.paper.spi.PaperVoxelArenaSpi;
import io.papermc.paper.spi.PaperWorldgenSpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit coverage for Layer 1 SPIs (default/no-provider and registered-provider paths),
 * ThreadLocal cleanup hooks ({@code S-002}), and {@link TickHazardMonitor} telemetry paths.
 */
final class Layer1SpiAndLifecycleCoverageTest {

    private PaperCompatStatusSpi.@Nullable Provider prevStatus;
    private PaperThreadingSpi.@Nullable Provider prevThreading;
    private boolean prevDeferUnloadedStubs;
    private boolean prevSimOnlyAdmission;
    private PaperVoxelArenaSpi.@Nullable Provider prevVoxel;
    private @Nullable SectionLifecycleSpi prevSection;
    private @Nullable DirectVisualStreamSpi prevStream;

    @BeforeEach
    void snapshotAndClearSpis() {
        this.prevStatus = PaperCompatStatusSpi.get();
        this.prevThreading = PaperThreadingSpi.get();
        this.prevDeferUnloadedStubs = PaperThreadingSpi.isDeferUnloadedRegionizerStubsEnabled();
        this.prevSimOnlyAdmission = PaperThreadingSpi.isSimulationOnlyRegionizerAdmissionEnabled();
        this.prevVoxel = PaperVoxelArenaSpi.get();
        this.prevSection = SectionLifecycleSpi.get();
        this.prevStream = DirectVisualStreamSpi.get();
        PaperCompatStatusSpi.resetDefault();
        PaperThreadingSpi.resetDefault();
        PaperVoxelArenaSpi.register(null);
        SectionLifecycleSpi.resetDefault();
        DirectVisualStreamSpi.resetDefault();
    }

    @AfterEach
    void resetAllSpis() {
        PaperCompatStatusSpi.register(this.prevStatus);
        PaperThreadingSpi.register(this.prevThreading);
        PaperThreadingSpi.setDeferUnloadedRegionizerStubsEnabled(this.prevDeferUnloadedStubs);
        PaperThreadingSpi.setSimulationOnlyRegionizerAdmissionEnabled(this.prevSimOnlyAdmission);
        PaperVoxelArenaSpi.register(this.prevVoxel);
        SectionLifecycleSpi.register(this.prevSection);
        DirectVisualStreamSpi.register(this.prevStream);
        while (PaperWorldgenSpi.isInWorldgenPostProcess()) {
            PaperWorldgenSpi.exitWorldgenPostProcess();
        }
    }

    @Test
    void paperCompatStatusSpiCoversDefaultAndProviderPaths() {
        final UUID id = UUID.randomUUID();
        final EntityStatusSnapshot snap = new EntityStatusSnapshot(
            id, "alice", "world", 1, 64, 2, 0f, 0f, 20.0, 20.0, 20, 0, 5, true, true, false, null, 100L
        );
        final RegionStatusDelta delta = new RegionStatusDelta(1L, "world", snap, false);

        // Unregistered defaults
        assertNull(PaperCompatStatusSpi.get());
        assertFalse(PaperCompatStatusSpi.isActive());
        PaperCompatStatusSpi.seedPlayerJoin(snap);
        PaperCompatStatusSpi.publishRegionStatusDelta(delta);
        PaperCompatStatusSpi.onPlayerQuit(id);
        assertEquals(0, PaperCompatStatusSpi.drainPendingDeltas());
        assertNull(PaperCompatStatusSpi.getEntityStatus(id));
        assertNull(PaperCompatStatusSpi.getEntityStatus(null));
        assertEquals(List.of(), PaperCompatStatusSpi.getOnlinePlayerIds());
        assertSame(ServerMetricsSnapshot.INITIAL, PaperCompatStatusSpi.getServerMetrics());
        PaperCompatStatusSpi.recordRegionTickMetrics(1L, "world", 1000L, 1, 4);
        PaperCompatStatusSpi.updateWorldTickableTileEntities("world", 1L, 3);
        assertEquals(0, PaperCompatStatusSpi.getWorldTickableTileEntities("world"));
        PaperCompatStatusSpi.updateForceLoadedChunk("world", 42L, true);
        assertFalse(PaperCompatStatusSpi.isChunkForceLoaded("world", 42L));
        assertEquals(0, PaperCompatStatusSpi.getForceLoadedChunks("world").length);

        // Registered provider
        final AtomicInteger calls = new AtomicInteger();
        final PaperCompatStatusSpi.Provider provider = new PaperCompatStatusSpi.Provider() {
            @Override
            public void seedPlayerJoin(final EntityStatusSnapshot initialSnapshot) {
                calls.incrementAndGet();
            }

            @Override
            public void publishRegionStatusDelta(final RegionStatusDelta d) {
                calls.incrementAndGet();
            }

            @Override
            public void onPlayerQuit(final UUID playerId) {
                calls.incrementAndGet();
            }

            @Override
            public int drainPendingDeltas() {
                return 7;
            }

            @Override
            public @Nullable EntityStatusSnapshot getEntityStatus(final UUID entityId) {
                return entityId.equals(id) ? snap : null;
            }

            @Override
            public List<UUID> getOnlinePlayerIds() {
                return List.of(id);
            }

            @Override
            public ServerMetricsSnapshot getServerMetrics() {
                return new ServerMetricsSnapshot(19.9, 19.8, 19.7, 12.5, 4, 999L);
            }

            @Override
            public void recordRegionTickMetrics(
                final long regionId,
                final String worldId,
                final long durationNanos,
                final int playerCount,
                final int chunkCount
            ) {
                calls.incrementAndGet();
            }

            @Override
            public void updateWorldTickableTileEntities(final String worldName, final long regionId, final int count) {
                calls.incrementAndGet();
            }

            @Override
            public int getWorldTickableTileEntities(final String worldName) {
                return 11;
            }

            @Override
            public void updateForceLoadedChunk(final String worldName, final long chunkKey, final boolean forceLoaded) {
                calls.incrementAndGet();
            }

            @Override
            public boolean isChunkForceLoaded(final String worldName, final long chunkKey) {
                return chunkKey == 42L;
            }

            @Override
            public long[] getForceLoadedChunks(final String worldName) {
                return new long[] {42L};
            }
        };
        PaperCompatStatusSpi.register(provider);
        assertSame(provider, PaperCompatStatusSpi.get());
        assertTrue(PaperCompatStatusSpi.isActive());
        PaperCompatStatusSpi.seedPlayerJoin(snap);
        PaperCompatStatusSpi.publishRegionStatusDelta(delta);
        PaperCompatStatusSpi.onPlayerQuit(id);
        assertEquals(7, PaperCompatStatusSpi.drainPendingDeltas());
        assertSame(snap, PaperCompatStatusSpi.getEntityStatus(id));
        assertNull(PaperCompatStatusSpi.getEntityStatus(null));
        assertEquals(List.of(id), PaperCompatStatusSpi.getOnlinePlayerIds());
        assertEquals(19.9, PaperCompatStatusSpi.getServerMetrics().tps1m());
        PaperCompatStatusSpi.recordRegionTickMetrics(1L, "world", 1000L, 1, 4);
        PaperCompatStatusSpi.updateWorldTickableTileEntities("world", 1L, 3);
        assertEquals(11, PaperCompatStatusSpi.getWorldTickableTileEntities("world"));
        PaperCompatStatusSpi.updateForceLoadedChunk("world", 42L, true);
        assertTrue(PaperCompatStatusSpi.isChunkForceLoaded("world", 42L));
        assertArrayEquals(new long[] {42L}, PaperCompatStatusSpi.getForceLoadedChunks("world"));
        assertEquals(6, calls.get());
    }

    @Test
    void paperThreadingAndVoxelArenaSpisCoverDefaultsAndProviders() {
        assertNull(PaperThreadingSpi.get());
        assertFalse(PaperThreadingSpi.isDeferUnloadedRegionizerStubsEnabled());
        PaperThreadingSpi.setDeferUnloadedRegionizerStubsEnabled(true);
        assertTrue(PaperThreadingSpi.isDeferUnloadedRegionizerStubsEnabled());
        assertFalse(PaperThreadingSpi.isSimulationOnlyRegionizerAdmissionEnabled());
        PaperThreadingSpi.setSimulationOnlyRegionizerAdmissionEnabled(true);
        assertTrue(PaperThreadingSpi.isSimulationOnlyRegionizerAdmissionEnabled());
        assertEquals(6, PaperThreadingSpi.resolveTickThreads(6));
        assertTrue(PaperThreadingSpi.resolveTickThreads(0) >= 1);
        assertEquals(3, PaperThreadingSpi.resolveWorldgenWorkerThreads(3));
        assertTrue(PaperThreadingSpi.resolveWorldgenWorkerThreads(0) >= 1);

        final ServerLevel mockLevel = mock(ServerLevel.class);
        final RegionizedWorldData mockWorldData = mock(RegionizedWorldData.class);
        final Entity mockEntity = mock(Entity.class);
        PaperThreadingSpi.releaseRegionShell(null);
        PaperThreadingSpi.releaseRegionShell(mockWorldData);
        verify(mockWorldData).destroyForRetirement();
        PaperThreadingSpi.clearRegionShells(null);
        PaperThreadingSpi.clearRegionShells(mockLevel);
        PaperThreadingSpi.onEntityTickingAdded(mockWorldData, mockEntity);
        PaperThreadingSpi.onEntityTickingRemoved(mockWorldData, mockEntity);

        final AtomicInteger threadingCalls = new AtomicInteger();
        final PaperThreadingSpi.Provider tProv = new PaperThreadingSpi.Provider() {
            @Override
            public void clearRegionShells(final ServerLevel world) {
                threadingCalls.incrementAndGet();
            }

            @Override
            public void onEntityTickingAdded(final RegionizedWorldData wd, final Entity e) {
                threadingCalls.incrementAndGet();
            }

            @Override
            public void onEntityTickingRemoved(final RegionizedWorldData wd, final Entity e) {
                threadingCalls.incrementAndGet();
            }
        };
        PaperThreadingSpi.register(tProv);
        assertSame(tProv, PaperThreadingSpi.get());
        assertEquals(4, PaperThreadingSpi.resolveTickThreads(4));
        assertEquals(2, PaperThreadingSpi.resolveWorldgenWorkerThreads(2));
        PaperThreadingSpi.releaseRegionShell(mockWorldData);
        PaperThreadingSpi.clearRegionShells(mockLevel);
        PaperThreadingSpi.onEntityTickingAdded(mockWorldData, mockEntity);
        PaperThreadingSpi.onEntityTickingRemoved(mockWorldData, mockEntity);
        assertEquals(3, threadingCalls.get());

        // PaperVoxelArenaSpi
        final PathNavigationRegion navRegion = mock(PathNavigationRegion.class);
        final Mob mob = mock(Mob.class);
        final LevelChunk chunk = mock(LevelChunk.class);
        assertNull(PaperVoxelArenaSpi.get());
        assertFalse(PaperVoxelArenaSpi.isEnabled());
        assertNull(PaperVoxelArenaSpi.tryFindWalkPath(navRegion, mob, BlockPos.ZERO, 16f, 1, 64));
        assertFalse(PaperVoxelArenaSpi.isEntityFluidFree(mockEntity));
        assertFalse(PaperVoxelArenaSpi.isEntityCollisionFree(mockEntity));
        PaperVoxelArenaSpi.onChunkUnloaded(mockLevel, chunk);
        PaperVoxelArenaSpi.shutdown();

        final AtomicInteger voxelCalls = new AtomicInteger();
        final PaperVoxelArenaSpi.Provider vProv = new PaperVoxelArenaSpi.Provider() {
            @Override
            public boolean isEnabled() {
                return true;
            }

            @Override
            public @Nullable Path tryFindWalkPath(
                final PathNavigationRegion region,
                final Mob m,
                final BlockPos target,
                final float maxRange,
                final int reachRange,
                final int maxVisitedNodes
            ) {
                voxelCalls.incrementAndGet();
                return null;
            }

            @Override
            public boolean isEntityFluidFree(final Entity e) {
                voxelCalls.incrementAndGet();
                return true;
            }

            @Override
            public boolean isEntityCollisionFree(final Entity e) {
                voxelCalls.incrementAndGet();
                return true;
            }

            @Override
            public void onChunkUnloaded(final ServerLevel world, final LevelChunk c) {
                voxelCalls.incrementAndGet();
            }

            @Override
            public void shutdown() {
                voxelCalls.incrementAndGet();
            }
        };
        PaperVoxelArenaSpi.register(vProv);
        assertSame(vProv, PaperVoxelArenaSpi.get());
        assertTrue(PaperVoxelArenaSpi.isEnabled());
        assertNull(PaperVoxelArenaSpi.tryFindWalkPath(navRegion, mob, BlockPos.ZERO, 16f, 1, 64));
        assertTrue(PaperVoxelArenaSpi.isEntityFluidFree(mockEntity));
        assertTrue(PaperVoxelArenaSpi.isEntityCollisionFree(mockEntity));
        PaperVoxelArenaSpi.onChunkUnloaded(mockLevel, chunk);
        PaperVoxelArenaSpi.shutdown();
        PaperVoxelArenaSpi.resetDefault();
        assertEquals(6, voxelCalls.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sectionLifecycleAndDirectVisualStreamSpisCoverAllStaticDispatchers() {
        final ServerLevel level = mock(ServerLevel.class);
        final LevelChunk chunk = mock(LevelChunk.class);
        final ServerPlayer player = mock(ServerPlayer.class);
        final ColdSectionBackingSpi<BlockState> backing = mock(ColdSectionBackingSpi.class);
        final SparseLcaChunkDescriptorSpi desc = mock(SparseLcaChunkDescriptorSpi.class);
        when(chunk.paper$getSparseDescriptor()).thenReturn(desc);

        // SectionLifecycleSpi unregistered
        assertNull(SectionLifecycleSpi.get());
        assertFalse(SectionLifecycleSpi.strictActiveLcaEnabled());
        SectionLifecycleSpi.notifyChunkDowngraded(level, chunk);
        SectionLifecycleSpi.notifyGeneratedChunkFull(level, chunk);
        SectionLifecycleSpi.notifyLoadedChunkFull(level, chunk);
        SectionLifecycleSpi.notifyChunkPromotedToTicking(level, chunk);
        SectionLifecycleSpi.notifyChunkUnloaded(level, null);
        SectionLifecycleSpi.notifyChunkUnloaded(level, chunk);
        verify(desc).releaseOffHeapResources();
        assertFalse(SectionLifecycleSpi.requestActiveOffHeapRepack(level, chunk, 0, 1, backing, false));

        // SectionLifecycleSpi registered (exercises default methods too)
        final AtomicInteger secCalls = new AtomicInteger();
        final SectionLifecycleSpi secSpi = new SectionLifecycleSpi() {
            @Override
            public void onChunkDowngraded(final ServerLevel world, final LevelChunk c) {
                secCalls.incrementAndGet();
            }

            @Override
            public void onGeneratedChunkFull(final ServerLevel world, final LevelChunk c) {
                secCalls.incrementAndGet();
            }
        };
        SectionLifecycleSpi.register(secSpi);
        assertSame(secSpi, SectionLifecycleSpi.get());
        assertFalse(SectionLifecycleSpi.strictActiveLcaEnabled());
        SectionLifecycleSpi.notifyChunkDowngraded(level, chunk);
        SectionLifecycleSpi.notifyGeneratedChunkFull(level, chunk);
        SectionLifecycleSpi.notifyLoadedChunkFull(level, chunk);
        SectionLifecycleSpi.notifyChunkPromotedToTicking(level, chunk);
        SectionLifecycleSpi.notifyChunkUnloaded(level, chunk);
        assertFalse(SectionLifecycleSpi.requestActiveOffHeapRepack(level, null, 0, 1, backing, false));
        assertFalse(SectionLifecycleSpi.requestActiveOffHeapRepack(level, chunk, 0, 1, null, false));
        assertFalse(SectionLifecycleSpi.requestActiveOffHeapRepack(level, chunk, 0, 1, backing, true));
        assertEquals(2, secCalls.get());

        // DirectVisualStreamSpi unregistered & registered
        assertNull(DirectVisualStreamSpi.get());
        assertFalse(DirectVisualStreamSpi.isDirectStreamingEnabled());
        assertEquals(
            DirectVisualStreamSpi.Presence.ABSENT,
            DirectVisualStreamSpi.queryPresenceNonBlocking(level, 1, 2)
        );
        assertFalse(DirectVisualStreamSpi.submitVisualStream(level, player, 1, 2, 1L, (k, d) -> {
        }, k -> {
        }));
        DirectVisualStreamSpi.notifyCancelPlayerStreams(null);
        DirectVisualStreamSpi.notifyCancelPlayerStreams(UUID.randomUUID());
        DirectVisualStreamSpi.notifyChunkMutated(123L);

        final AtomicInteger streamCalls = new AtomicInteger();
        final DirectVisualStreamSpi streamSpi = new DirectVisualStreamSpi() {
            @Override
            public boolean isEnabled() {
                return true;
            }

            @Override
            public Presence checkPresenceNonBlocking(final ServerLevel l, final int cx, final int cz) {
                return Presence.PRESENT;
            }

            @Override
            public boolean trySubmitVisualStream(
                final ServerLevel l,
                final ServerPlayer p,
                final int cx,
                final int cz,
                final long sessionGen,
                final java.util.function.BiConsumer<Long, Long> onSent,
                final java.util.function.LongConsumer onFallback
            ) {
                streamCalls.incrementAndGet();
                return true;
            }

            @Override
            public void cancelPlayerStreams(final UUID playerId) {
                streamCalls.incrementAndGet();
            }
        };
        DirectVisualStreamSpi.register(streamSpi);
        assertSame(streamSpi, DirectVisualStreamSpi.get());
        assertTrue(DirectVisualStreamSpi.isDirectStreamingEnabled());
        assertEquals(
            DirectVisualStreamSpi.Presence.PRESENT,
            DirectVisualStreamSpi.queryPresenceNonBlocking(level, 1, 2)
        );
        assertEquals(
            DirectVisualStreamSpi.Presence.ABSENT,
            DirectVisualStreamSpi.queryPresenceNonBlocking(null, 1, 2)
        );
        assertTrue(DirectVisualStreamSpi.submitVisualStream(level, player, 1, 2, 1L, (k, d) -> {
        }, k -> {
        }));
        assertFalse(DirectVisualStreamSpi.submitVisualStream(null, player, 1, 2, 1L, (k, d) -> {
        }, k -> {
        }));
        assertFalse(DirectVisualStreamSpi.submitVisualStream(level, null, 1, 2, 1L, (k, d) -> {
        }, k -> {
        }));
        DirectVisualStreamSpi.notifyCancelPlayerStreams(UUID.randomUUID());
        DirectVisualStreamSpi.notifyChunkMutated(123L);
        assertEquals(2, streamCalls.get());
    }

    @Test
    void threadLocalCleanupHooksAndWorldgenPostProcessDepthReleaseCleanly() {
        // PaperWorldgenSpi nested enter/exit removes ThreadLocal cleanly at depth 0
        assertFalse(PaperWorldgenSpi.isInWorldgenPostProcess());
        PaperWorldgenSpi.exitWorldgenPostProcess(); // safe no-op when absent
        PaperWorldgenSpi.enterWorldgenPostProcess();
        PaperWorldgenSpi.enterWorldgenPostProcess();
        assertTrue(PaperWorldgenSpi.isInWorldgenPostProcess());
        PaperWorldgenSpi.exitWorldgenPostProcess();
        assertTrue(PaperWorldgenSpi.isInWorldgenPostProcess());
        PaperWorldgenSpi.exitWorldgenPostProcess();
        assertFalse(PaperWorldgenSpi.isInWorldgenPostProcess());

        // QsbrReclaimer unregisterCurrentThread() works both when registered and unregistered
        QsbrReclaimer.unregisterCurrentThread();
        QsbrReclaimer.enterOnline();
        QsbrReclaimer.exitToQuiescent();
        QsbrReclaimer.unregisterCurrentThread();

        // ThreadLocal scratch cleanup hooks are idempotent and safe off-tick
        TicklessEntityScheduler.clearThreadLocalScratch();
        SharedBroadcastPacketEncoder.clearThreadLocalScratch();
        DeferredChunkSectionCodec.clearThreadLocalScratch();
        AutosaveLcaPackCoordinator.clearThreadLocalScratch();
        VramChunkTierCache.clearThreadLocalScratch();

        // TickHazardMonitor locality telemetry + reset counters
        TickHazardMonitor.recordLocalityImplicitRead("World#getBlockAt", "TestCaller");
        TickHazardMonitor.recordLocalityAutoRoutedMutation("Player#sendMessage", "TestCaller");
        assertTrue(NativeOffHeapAllocator.totalAllocations() >= 0L);
    }
}
