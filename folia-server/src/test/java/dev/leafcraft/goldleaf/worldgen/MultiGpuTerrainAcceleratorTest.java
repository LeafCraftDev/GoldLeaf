package dev.leafcraft.goldleaf.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.bukkit.support.environment.VanillaFeature;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Unit tests for {@link MultiGpuTerrainAccelerator} deterministic chunk striping, batch merging,
 * unhealthy-device failover ({@code S-004}), clean teardown ({@code S-002}), and config validation.
 */
@VanillaFeature
final class MultiGpuTerrainAcceleratorTest {

    @Test
    void routesSingleChunkLifecycleCoherentlyToSameDelegate() {
        final RecordingDelegate gpu0 = new RecordingDelegate(0);
        final RecordingDelegate gpu1 = new RecordingDelegate(1);
        try (MultiGpuTerrainAccelerator multi = new MultiGpuTerrainAccelerator(
            List.of(gpu0, gpu1),
            d -> ((RecordingDelegate) d).healthy.get()
        )) {
            assertEquals(2, multi.deviceCount());
            assertTrue(multi.isGpuReady());

            final ServerLevel level = mock(ServerLevel.class);
            final WorldGenContext ctx = mock(WorldGenContext.class);
            final ChunkGenerator gen = mock(ChunkGenerator.class);
            final NoiseBasedChunkGenerator noiseGen = mock(NoiseBasedChunkGenerator.class);
            final DensityVolume volume = mock(DensityVolume.class);
            final NoiseRouter router = mock(NoiseRouter.class);
            final NoiseGeneratorSettings settings = mock(NoiseGeneratorSettings.class);
            final RandomState randomState = mock(RandomState.class);
            final Blender blender = mock(Blender.class);
            final StructureManager structureManager = mock(StructureManager.class);

            final int[][] coords = { {0, 0}, {1, 0}, {-3, 4}, {-7, -9}, {12, -5}, {13, 14} };
            for (final int[] xz : coords) {
                final ChunkAccess chunk = mockChunk(xz[0], xz[1]);
                final int expectedDev = multi.routeDeviceIndex(xz[0], xz[1]);
                final RecordingDelegate expected = expectedDev == 0 ? gpu0 : gpu1;
                final RecordingDelegate other = expectedDev == 0 ? gpu1 : gpu0;

                multi.primeFreshChunkBiomes(level, gen, structureManager, chunk);
                assertTrue(expected.primedChunks.contains(chunk));
                assertFalse(other.primedChunks.contains(chunk));

                final CompletableFuture<Boolean> biomeFut = multi.submitBiomeAsync(
                    ctx,
                    new TerrainGenerationAccelerator.BiomeTask(level, gen, randomState, blender, structureManager, chunk)
                );
                assertNotNull(biomeFut);
                assertTrue(biomeFut.join());
                assertTrue(expected.biomeChunks.contains(chunk));
                assertFalse(other.biomeChunks.contains(chunk));

                final CompletableFuture<Boolean> terrainFut = multi.submitTerrainAsync(
                    ctx,
                    new TerrainGenerationAccelerator.TerrainTask(
                        level, noiseGen, volume, router, settings, randomState, null, blender, chunk
                    )
                );
                assertNotNull(terrainFut);
                assertTrue(terrainFut.join());
                assertTrue(expected.terrainChunks.contains(chunk));
                assertFalse(other.terrainChunks.contains(chunk));

                assertTrue(multi.isSurfaceAlreadyApplied(chunk));
                assertFalse(multi.isSurfaceAlreadyApplied(chunk));
                assertTrue(multi.isCarverAlreadyApplied(chunk));
                assertFalse(multi.isCarverAlreadyApplied(chunk));
            }
        }
    }

    @Test
    void partitionsTerrainBatchEvenlyAcrossDevicesAndMergesWaveResult() {
        final RecordingDelegate gpu0 = new RecordingDelegate(0);
        final RecordingDelegate gpu1 = new RecordingDelegate(1);
        try (MultiGpuTerrainAccelerator multi = new MultiGpuTerrainAccelerator(
            List.of(gpu0, gpu1),
            d -> ((RecordingDelegate) d).healthy.get()
        )) {
            final ServerLevel level = mock(ServerLevel.class);
            final NoiseBasedChunkGenerator noiseGen = mock(NoiseBasedChunkGenerator.class);
            final DensityVolume volume = mock(DensityVolume.class);
            final NoiseRouter router = mock(NoiseRouter.class);
            final NoiseGeneratorSettings settings = mock(NoiseGeneratorSettings.class);
            final RandomState randomState = mock(RandomState.class);
            final Blender blender = mock(Blender.class);

            final List<TerrainGenerationAccelerator.TerrainTask> batch = new ArrayList<>();
            for (int x = 0; x < 8; x++) {
                for (int z = 0; z < 4; z++) {
                    batch.add(new TerrainGenerationAccelerator.TerrainTask(
                        level, noiseGen, volume, router, settings, randomState, null, blender, mockChunk(x, z)
                    ));
                }
            }

            final TerrainGenerationAccelerator.WaveResult result = multi.accelerateTerrain(null, batch);
            assertEquals(32, result.handledCount());
            assertEquals(16, gpu0.terrainChunks.size());
            assertEquals(16, gpu1.terrainChunks.size());
            assertEquals(200L, result.gpuDispatchNanos());
            assertEquals(40L, result.readbackNanos());
            assertEquals(60L, result.hostCpuNanos());
        }
    }

    @Test
    void failsOverToHealthySiblingWhenPrimaryBecomesUnhealthy() {
        final RecordingDelegate gpu0 = new RecordingDelegate(0);
        final RecordingDelegate gpu1 = new RecordingDelegate(1);
        try (MultiGpuTerrainAccelerator multi = new MultiGpuTerrainAccelerator(
            List.of(gpu0, gpu1),
            d -> ((RecordingDelegate) d).healthy.get()
        )) {
            gpu0.healthy.set(false);
            assertTrue(multi.isGpuReady());

            final ServerLevel level = mock(ServerLevel.class);
            final NoiseBasedChunkGenerator noiseGen = mock(NoiseBasedChunkGenerator.class);
            final DensityVolume volume = mock(DensityVolume.class);
            final NoiseRouter router = mock(NoiseRouter.class);
            final NoiseGeneratorSettings settings = mock(NoiseGeneratorSettings.class);
            final RandomState randomState = mock(RandomState.class);
            final Blender blender = mock(Blender.class);

            // Chunk (0, 0) hashes to GPU 0, which is unhealthy -> must fail over to GPU 1.
            final ChunkAccess chunk = mockChunk(0, 0);
            assertEquals(0, multi.routeDeviceIndex(0, 0));
            final TerrainGenerationAccelerator.TerrainTask task = new TerrainGenerationAccelerator.TerrainTask(
                level, noiseGen, volume, router, settings, randomState, null, blender, chunk
            );
            final TerrainGenerationAccelerator.WaveResult res = multi.accelerateTerrain(null, List.of(task));
            assertEquals(1, res.handledCount());
            assertTrue(gpu0.terrainChunks.isEmpty());
            assertTrue(gpu1.terrainChunks.contains(chunk));
            assertTrue(multi.isSurfaceAlreadyApplied(chunk));

            // Both unhealthy -> fail soft to CPU fallback without throwing.
            gpu1.healthy.set(false);
            assertFalse(multi.isGpuReady());
            final TerrainGenerationAccelerator.WaveResult fallback = multi.accelerateTerrain(null, List.of(task));
            assertEquals(0, fallback.handledCount());
            assertNull(multi.submitTerrainAsync(null, task));
        }
    }

    @Test
    void closeClosesAllDelegatesOnceAndDisablesDispatch() {
        final RecordingDelegate gpu0 = new RecordingDelegate(0);
        final RecordingDelegate gpu1 = new RecordingDelegate(1);
        final MultiGpuTerrainAccelerator multi = new MultiGpuTerrainAccelerator(
            List.of(gpu0, gpu1),
            d -> ((RecordingDelegate) d).healthy.get()
        );
        multi.close();
        multi.close();
        assertEquals(1, gpu0.closeCount.get());
        assertEquals(1, gpu1.closeCount.get());
        assertFalse(multi.isGpuReady());
        assertEquals(0, multi.accelerateTerrain(null, List.of()).handledCount());
    }

    @Test
    void routesDeclinedAndUnhealthyGpuTasksToTier1NativeCpuFallbackAndClosesOwnedOnce() {
        final RecordingDelegate gpu0 = new RecordingDelegate(0);
        final RecordingDelegate gpu1 = new RecordingDelegate(1);
        final RecordingDelegate cpuFallback = new RecordingDelegate(99);
        gpu0.declineAll.set(true);
        gpu1.healthy.set(false);

        final MultiGpuTerrainAccelerator multi = new MultiGpuTerrainAccelerator(
            List.of(gpu0, gpu1),
            d -> ((RecordingDelegate) d).healthy.get(),
            cpuFallback,
            true
        );

        final ServerLevel level = mock(ServerLevel.class);
        final WorldGenContext ctx = mock(WorldGenContext.class);
        final ChunkGenerator gen = mock(ChunkGenerator.class);
        final NoiseBasedChunkGenerator noiseGen = mock(NoiseBasedChunkGenerator.class);
        final DensityVolume volume = mock(DensityVolume.class);
        final NoiseRouter router = mock(NoiseRouter.class);
        final NoiseGeneratorSettings settings = mock(NoiseGeneratorSettings.class);
        final RandomState randomState = mock(RandomState.class);
        final Blender blender = mock(Blender.class);
        final StructureManager structureManager = mock(StructureManager.class);

        final ChunkAccess declinedChunk = mockChunk(0, 0);
        final ChunkAccess batchChunk = mockChunk(1, 0);

        final TerrainGenerationAccelerator.TerrainTask declinedTask = new TerrainGenerationAccelerator.TerrainTask(
            level, noiseGen, volume, router, settings, randomState, null, blender, declinedChunk
        );
        final CompletableFuture<Boolean> asyncRes = multi.submitTerrainAsync(ctx, declinedTask);
        assertNotNull(asyncRes);
        assertTrue(asyncRes.join(), "GPU-declined async terrain task must route to Tier-1 CPU fallback");
        assertTrue(cpuFallback.terrainChunks.contains(declinedChunk));
        assertTrue(multi.isSurfaceAlreadyApplied(declinedChunk));

        final TerrainGenerationAccelerator.BiomeTask biomeTask = new TerrainGenerationAccelerator.BiomeTask(
            level, gen, randomState, blender, structureManager, declinedChunk
        );
        final CompletableFuture<Boolean> biomeRes = multi.submitBiomeAsync(ctx, biomeTask);
        assertNotNull(biomeRes);
        assertTrue(biomeRes.join(), "GPU-declined async biome task must route to Tier-1 CPU fallback");
        assertTrue(cpuFallback.biomeChunks.contains(declinedChunk));

        gpu0.healthy.set(false);
        final TerrainGenerationAccelerator.TerrainTask allDownTask = new TerrainGenerationAccelerator.TerrainTask(
            level, noiseGen, volume, router, settings, randomState, null, blender, batchChunk
        );
        final TerrainGenerationAccelerator.WaveResult wave = multi.accelerateTerrain(ctx, List.of(declinedTask, allDownTask));
        assertEquals(2, wave.handledCount(), "All-GPU-unhealthy batch must fall back to Tier-1 CPU delegate");
        assertTrue(cpuFallback.terrainChunks.contains(batchChunk));

        multi.close();
        multi.close();
        assertEquals(1, gpu0.closeCount.get());
        assertEquals(1, gpu1.closeCount.get());
        assertEquals(1, cpuFallback.closeCount.get(), "Owned fallback CPU delegate must close exactly once (S-002)");
    }

    @Test
    void closeDrainsSharedSpilloverExecutorAfterDelegatesAndBeforeFallbackCpuClose() {
        final java.util.List<String> events = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final java.util.concurrent.ExecutorService sharedSpillover =
            IrOpenClTerrainAccelerator.createSharedTier1SpilloverExecutor("goldleaf-multi-test-spillover", 2);
        final RecordingDelegate gpu0 = new RecordingDelegate(0, () -> {
            assertFalse(sharedSpillover.isShutdown(), "Spillover executor must remain open while GPU delegate closes");
            events.add("gpu0");
        });
        final RecordingDelegate cpuFallback = new RecordingDelegate(99, () -> {
            assertTrue(sharedSpillover.isShutdown(), "Spillover executor must be shut down before NativeCpu FFM Arena closes (S-002)");
            events.add("cpu");
        });
        final MultiGpuTerrainAccelerator multi = new MultiGpuTerrainAccelerator(
            List.of(gpu0),
            d -> true,
            cpuFallback,
            true,
            sharedSpillover,
            true,
            2
        );
        assertEquals(2, multi.sharedSpilloverThreadCount());
        assertTrue(multi.sharedSpilloverExecutor() == sharedSpillover);

        multi.close();
        multi.close();
        assertTrue(sharedSpillover.isShutdown());
        assertEquals(List.of("gpu0", "cpu"), events);
    }

    @Test
    void configValidatesOpenClMultiGpuAndDeviceIndex(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertTrue(defaults.worldgen.openclMultiGpuEnabled);
        assertEquals(-1, defaults.worldgen.openclDeviceIndex);

        final Path validFile = tempDir.resolve("goldleaf-valid.yml");
        java.nio.file.Files.writeString(
            validFile,
            """
            worldgen:
              opencl-multi-gpu-enabled: false
              opencl-device-index: 0
            """
        );
        final GoldLeafConfig valid = GoldLeafConfig.load(validFile);
        assertFalse(valid.worldgen.openclMultiGpuEnabled);
        assertEquals(0, valid.worldgen.openclDeviceIndex);

        final Path invalidFile = tempDir.resolve("goldleaf-invalid.yml");
        java.nio.file.Files.writeString(
            invalidFile,
            """
            worldgen:
              opencl-device-index: -2
            """
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(invalidFile));
    }

    private static ChunkAccess mockChunk(final int x, final int z) {
        final ChunkAccess chunk = mock(ChunkAccess.class);
        when(chunk.getPos()).thenReturn(new ChunkPos(x, z));
        return chunk;
    }

    private static final class RecordingDelegate implements TerrainGenerationAccelerator, AutoCloseable {
        final int id;
        final @Nullable Runnable onClose;
        final AtomicBoolean healthy = new AtomicBoolean(true);
        final AtomicBoolean declineAll = new AtomicBoolean(false);
        final AtomicInteger closeCount = new AtomicInteger(0);
        final Set<ChunkAccess> primedChunks = Collections.synchronizedSet(new HashSet<>());
        final Set<ChunkAccess> biomeChunks = Collections.synchronizedSet(new HashSet<>());
        final Set<ChunkAccess> terrainChunks = Collections.synchronizedSet(new HashSet<>());
        final Set<ChunkAccess> surfaceMarkers = Collections.synchronizedSet(new HashSet<>());
        final Set<ChunkAccess> carverMarkers = Collections.synchronizedSet(new HashSet<>());

        RecordingDelegate(final int id) {
            this(id, null);
        }

        RecordingDelegate(final int id, final @Nullable Runnable onClose) {
            this.id = id;
            this.onClose = onClose;
        }

        @Override
        public WaveResult accelerateBiomes(final WorldGenContext context, final List<BiomeTask> tasks) {
            if (this.declineAll.get()) {
                return WaveResult.noneHandled(tasks.size());
            }
            for (final BiomeTask t : tasks) {
                this.biomeChunks.add(t.chunk());
            }
            return WaveResult.allHandled(tasks.size(), 50L, 10L, 15L);
        }

        @Override
        public WaveResult accelerateTerrain(final @Nullable WorldGenContext context, final List<TerrainTask> tasks) {
            if (this.declineAll.get()) {
                return WaveResult.noneHandled(tasks.size());
            }
            for (final TerrainTask t : tasks) {
                this.terrainChunks.add(t.chunk());
                this.surfaceMarkers.add(t.chunk());
                this.carverMarkers.add(t.chunk());
            }
            return WaveResult.allHandled(tasks.size(), 100L, 20L, 30L);
        }

        @Override
        public CompletableFuture<Boolean> submitBiomeAsync(final WorldGenContext context, final BiomeTask task) {
            if (this.declineAll.get()) {
                return CompletableFuture.completedFuture(Boolean.FALSE);
            }
            this.biomeChunks.add(task.chunk());
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        @Override
        public CompletableFuture<Boolean> submitTerrainAsync(final @Nullable WorldGenContext context, final TerrainTask task) {
            if (this.declineAll.get()) {
                return CompletableFuture.completedFuture(Boolean.FALSE);
            }
            this.terrainChunks.add(task.chunk());
            this.surfaceMarkers.add(task.chunk());
            this.carverMarkers.add(task.chunk());
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        @Override
        public void primeFreshChunkBiomes(final ServerLevel level, final ChunkAccess chunk) {
            this.primedChunks.add(chunk);
        }

        @Override
        public boolean isSurfaceAlreadyApplied(final ChunkAccess chunk) {
            return this.surfaceMarkers.remove(chunk);
        }

        @Override
        public boolean isCarverAlreadyApplied(final ChunkAccess chunk) {
            return this.carverMarkers.remove(chunk);
        }

        @Override
        public void close() {
            this.closeCount.incrementAndGet();
            if (this.onClose != null) {
                this.onClose.run();
            }
        }
    }
}
