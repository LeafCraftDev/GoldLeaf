package dev.leafcraft.goldleaf.worldgen;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Multi-GPU wave-striping {@link TerrainGenerationAccelerator} that instantiates one
 * {@link IrOpenClTerrainAccelerator} per detected OpenCL GPU and routes every lifecycle stage for a
 * given chunk deterministically to the same device ({@code Math.floorMod(chunkX ^ chunkZ, N)}).
 *
 * <p>Deterministic per-chunk routing keeps primed biome/terrain caches, surface/carver completion
 * markers, and per-device {@code ActiveSlab} pools coherent without cross-device locking, while
 * evenly splitting contiguous chunk waves across all GPUs. Unhealthy delegates fail over cleanly to
 * a healthy sibling or CPU fallback ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-004, goldleaf-ADR-017, goldleaf-ADR-026, goldleaf-ADR-030
 * @trace S-001, S-002, S-004, S-005
 */
public final class MultiGpuTerrainAccelerator implements TerrainGenerationAccelerator, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(MultiGpuTerrainAccelerator.class);

    private final List<TerrainGenerationAccelerator> delegates;
    private final Predicate<TerrainGenerationAccelerator> healthCheck;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger continuationRr = new AtomicInteger(0);

    public MultiGpuTerrainAccelerator(final List<TerrainGenerationAccelerator> delegates) {
        this(delegates, MultiGpuTerrainAccelerator::defaultHealthy);
    }

    MultiGpuTerrainAccelerator(
        final List<TerrainGenerationAccelerator> delegates,
        final Predicate<TerrainGenerationAccelerator> healthCheck
    ) {
        Objects.requireNonNull(delegates, "delegates");
        if (delegates.isEmpty()) {
            throw new IllegalArgumentException("MultiGpuTerrainAccelerator requires at least one delegate");
        }
        final List<TerrainGenerationAccelerator> copy = new ArrayList<>(delegates.size());
        for (final TerrainGenerationAccelerator delegate : delegates) {
            copy.add(Objects.requireNonNull(delegate, "delegate"));
        }
        this.delegates = List.copyOf(copy);
        this.healthCheck = Objects.requireNonNull(healthCheck, "healthCheck");
    }

    public static MultiGpuTerrainAccelerator createForAllDevices(final Path cacheDir) {
        Objects.requireNonNull(cacheDir, "cacheDir");
        final int deviceCount = GoldLeafOpenClBridge.deviceCount();
        if (deviceCount <= 0) {
            throw new IllegalStateException("No OpenCL GPU devices available for MultiGpuTerrainAccelerator");
        }
        final List<TerrainGenerationAccelerator> accelerators = new ArrayList<>(deviceCount);
        try {
            for (int devIdx = 0; devIdx < deviceCount; devIdx++) {
                // Each device uses its own OpenClKernelCache instance (distinct live cl_kernel
                // handles per OpenCL context) backed by the shared on-disk .clbin cacheDir.
                accelerators.add(new IrOpenClTerrainAccelerator(new OpenClKernelCache(cacheDir), devIdx, deviceCount));
            }
            return new MultiGpuTerrainAccelerator(accelerators);
        } catch (final RuntimeException ex) {
            for (final TerrainGenerationAccelerator accel : accelerators) {
                if (accel instanceof AutoCloseable closeable) {
                    try {
                        closeable.close();
                    } catch (final Exception closeEx) {
                        ex.addSuppressed(closeEx);
                    }
                }
            }
            throw ex;
        }
    }

    private static boolean defaultHealthy(final TerrainGenerationAccelerator delegate) {
        if (delegate instanceof IrOpenClTerrainAccelerator openCl) {
            return openCl.isGpuReady();
        }
        return !delegate.isNoOp();
    }

    public int deviceCount() {
        return this.delegates.size();
    }

    public List<TerrainGenerationAccelerator> delegates() {
        return this.delegates;
    }

    public int routeDeviceIndex(final int chunkX, final int chunkZ) {
        return Math.floorMod(chunkX ^ chunkZ, this.delegates.size());
    }

    public boolean isGpuReady() {
        if (this.closed.get()) {
            return false;
        }
        for (final TerrainGenerationAccelerator delegate : this.delegates) {
            if (this.healthCheck.test(delegate)) {
                return true;
            }
        }
        return false;
    }

    private @Nullable TerrainGenerationAccelerator selectDelegate(final int chunkX, final int chunkZ) {
        if (this.closed.get()) {
            return null;
        }
        final int size = this.delegates.size();
        final int primary = routeDeviceIndex(chunkX, chunkZ);
        for (int offset = 0; offset < size; offset++) {
            final TerrainGenerationAccelerator candidate = this.delegates.get((primary + offset) % size);
            if (this.healthCheck.test(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private @Nullable TerrainGenerationAccelerator selectDelegate(final ChunkAccess chunk) {
        final ChunkPos pos = chunk.getPos();
        return selectDelegate(pos.x(), pos.z());
    }

    @Override
    public WaveResult accelerateBiomes(final WorldGenContext context, final List<BiomeTask> tasks) {
        if (tasks.isEmpty() || this.closed.get()) {
            return WaveResult.noneHandled(tasks.size());
        }
        if (tasks.size() == 1) {
            final BiomeTask task = tasks.get(0);
            final TerrainGenerationAccelerator delegate = selectDelegate(task.chunk());
            if (delegate == null) {
                return WaveResult.noneHandled(1);
            }
            return delegate.accelerateBiomes(context, tasks);
        }
        final Map<TerrainGenerationAccelerator, List<BiomeTask>> partitionedTasks = new IdentityHashMap<>(this.delegates.size());
        final Map<TerrainGenerationAccelerator, List<Integer>> partitionedIndices = new IdentityHashMap<>(this.delegates.size());
        for (int i = 0; i < tasks.size(); i++) {
            final BiomeTask task = tasks.get(i);
            final TerrainGenerationAccelerator delegate = selectDelegate(task.chunk());
            if (delegate == null) {
                continue;
            }
            partitionedTasks.computeIfAbsent(delegate, k -> new ArrayList<>()).add(task);
            partitionedIndices.computeIfAbsent(delegate, k -> new ArrayList<>()).add(i);
        }
        final boolean[] handled = new boolean[tasks.size()];
        long totalGpuNanos = 0L;
        long totalReadbackNanos = 0L;
        long totalHostNanos = 0L;
        for (final Map.Entry<TerrainGenerationAccelerator, List<BiomeTask>> entry : partitionedTasks.entrySet()) {
            final TerrainGenerationAccelerator delegate = entry.getKey();
            final List<BiomeTask> subTasks = entry.getValue();
            final List<Integer> origIndices = partitionedIndices.get(delegate);
            try {
                final WaveResult subResult = delegate.accelerateBiomes(context, subTasks);
                if (subResult != null) {
                    totalGpuNanos += subResult.gpuDispatchNanos();
                    totalReadbackNanos += subResult.readbackNanos();
                    totalHostNanos += subResult.hostCpuNanos();
                    for (int j = 0; j < origIndices.size(); j++) {
                        if (subResult.isHandled(j)) {
                            handled[origIndices.get(j)] = true;
                        }
                    }
                }
            } catch (final RuntimeException ex) {
                LOGGER.warn("[GoldLeaf-MultiGPU S-004] Delegate BIOMES batch failed for {} chunks; falling back to CPU", subTasks.size(), ex);
            }
        }
        return new WaveResult(handled, totalGpuNanos, totalReadbackNanos, totalHostNanos);
    }

    @Override
    public WaveResult accelerateTerrain(final @Nullable WorldGenContext context, final List<TerrainTask> tasks) {
        if (tasks.isEmpty() || this.closed.get()) {
            return WaveResult.noneHandled(tasks.size());
        }
        if (tasks.size() == 1) {
            final TerrainTask task = tasks.get(0);
            final TerrainGenerationAccelerator delegate = selectDelegate(task.chunk());
            if (delegate == null) {
                return WaveResult.noneHandled(1);
            }
            return delegate.accelerateTerrain(context, tasks);
        }
        final Map<TerrainGenerationAccelerator, List<TerrainTask>> partitionedTasks = new IdentityHashMap<>(this.delegates.size());
        final Map<TerrainGenerationAccelerator, List<Integer>> partitionedIndices = new IdentityHashMap<>(this.delegates.size());
        for (int i = 0; i < tasks.size(); i++) {
            final TerrainTask task = tasks.get(i);
            final TerrainGenerationAccelerator delegate = selectDelegate(task.chunk());
            if (delegate == null) {
                continue;
            }
            partitionedTasks.computeIfAbsent(delegate, k -> new ArrayList<>()).add(task);
            partitionedIndices.computeIfAbsent(delegate, k -> new ArrayList<>()).add(i);
        }
        final boolean[] handled = new boolean[tasks.size()];
        long totalGpuNanos = 0L;
        long totalReadbackNanos = 0L;
        long totalHostNanos = 0L;
        for (final Map.Entry<TerrainGenerationAccelerator, List<TerrainTask>> entry : partitionedTasks.entrySet()) {
            final TerrainGenerationAccelerator delegate = entry.getKey();
            final List<TerrainTask> subTasks = entry.getValue();
            final List<Integer> origIndices = partitionedIndices.get(delegate);
            try {
                final WaveResult subResult = delegate.accelerateTerrain(context, subTasks);
                if (subResult != null) {
                    totalGpuNanos += subResult.gpuDispatchNanos();
                    totalReadbackNanos += subResult.readbackNanos();
                    totalHostNanos += subResult.hostCpuNanos();
                    for (int j = 0; j < origIndices.size(); j++) {
                        if (subResult.isHandled(j)) {
                            handled[origIndices.get(j)] = true;
                        }
                    }
                }
            } catch (final RuntimeException ex) {
                LOGGER.warn("[GoldLeaf-MultiGPU S-004] Delegate TERRAIN batch failed for {} chunks; falling back to CPU", subTasks.size(), ex);
            }
        }
        return new WaveResult(handled, totalGpuNanos, totalReadbackNanos, totalHostNanos);
    }

    @Override
    public @Nullable CompletableFuture<Boolean> submitBiomeAsync(
        final WorldGenContext context,
        final BiomeTask task
    ) {
        final TerrainGenerationAccelerator delegate = selectDelegate(task.chunk());
        return delegate != null ? delegate.submitBiomeAsync(context, task) : null;
    }

    @Override
    public @Nullable CompletableFuture<Boolean> submitTerrainAsync(
        final @Nullable WorldGenContext context,
        final TerrainTask task
    ) {
        final TerrainGenerationAccelerator delegate = selectDelegate(task.chunk());
        return delegate != null ? delegate.submitTerrainAsync(context, task) : null;
    }

    @Override
    public void primeFreshChunkBiomes(final ServerLevel level, final ChunkAccess chunk) {
        final TerrainGenerationAccelerator delegate = selectDelegate(chunk);
        if (delegate != null) {
            delegate.primeFreshChunkBiomes(level, chunk);
        }
    }

    @Override
    public void primeFreshChunkBiomes(
        final ServerLevel level,
        final ChunkGenerator generator,
        final @Nullable StructureManager structureManager,
        final ChunkAccess chunk
    ) {
        final TerrainGenerationAccelerator delegate = selectDelegate(chunk);
        if (delegate != null) {
            delegate.primeFreshChunkBiomes(level, generator, structureManager, chunk);
        }
    }

    @Override
    public boolean isSurfaceAlreadyApplied(final ChunkAccess chunk) {
        if (this.closed.get()) {
            return false;
        }
        final int size = this.delegates.size();
        final int primary = routeDeviceIndex(chunk.getPos().x(), chunk.getPos().z());
        for (int offset = 0; offset < size; offset++) {
            if (this.delegates.get((primary + offset) % size).isSurfaceAlreadyApplied(chunk)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean isCarverAlreadyApplied(final ChunkAccess chunk) {
        if (this.closed.get()) {
            return false;
        }
        final int size = this.delegates.size();
        final int primary = routeDeviceIndex(chunk.getPos().x(), chunk.getPos().z());
        for (int offset = 0; offset < size; offset++) {
            if (this.delegates.get((primary + offset) % size).isCarverAlreadyApplied(chunk)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public io.papermc.paper.spi.PaperWorldgenSpi.@Nullable PrecomputedChunkLight tryComputeChunkLight(
        final ChunkAccess chunk,
        final Boolean[] emptySections,
        final boolean hasSkyLight
    ) {
        final TerrainGenerationAccelerator delegate = selectDelegate(chunk);
        return delegate != null ? delegate.tryComputeChunkLight(chunk, emptySections, hasSkyLight) : null;
    }

    @Override
    public @Nullable CompletableFuture<io.papermc.paper.spi.PaperWorldgenSpi.@Nullable PrecomputedChunkLight> tryComputeChunkLightAsync(
        final ChunkAccess chunk,
        final Boolean[] emptySections,
        final boolean hasSkyLight
    ) {
        final TerrainGenerationAccelerator delegate = selectDelegate(chunk);
        return delegate != null ? delegate.tryComputeChunkLightAsync(chunk, emptySections, hasSkyLight) : null;
    }

    public @Nullable Executor terrainContinuationExecutor() {
        if (this.closed.get()) {
            return null;
        }
        final int size = this.delegates.size();
        final int start = Math.floorMod(this.continuationRr.getAndIncrement(), size);
        for (int offset = 0; offset < size; offset++) {
            final TerrainGenerationAccelerator candidate = this.delegates.get((start + offset) % size);
            if (candidate instanceof IrOpenClTerrainAccelerator openCl && this.healthCheck.test(openCl)) {
                return openCl.terrainContinuationExecutor();
            }
        }
        return null;
    }

    public @Nullable GpuOrePlacementEngine orePlacementEngineFor(final int chunkX, final int chunkZ) {
        final TerrainGenerationAccelerator delegate = selectDelegate(chunkX, chunkZ);
        if (delegate instanceof IrOpenClTerrainAccelerator openCl) {
            return openCl.orePlacementEngine();
        }
        return null;
    }

    public void logTelemetrySummary(final String phase) {
        for (int i = 0; i < this.delegates.size(); i++) {
            final TerrainGenerationAccelerator delegate = this.delegates.get(i);
            if (delegate instanceof IrOpenClTerrainAccelerator openCl) {
                openCl.logTelemetrySummary(phase + "-gpu" + i);
            }
        }
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        for (int i = 0; i < this.delegates.size(); i++) {
            final TerrainGenerationAccelerator delegate = this.delegates.get(i);
            if (delegate instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (final Exception ex) {
                    LOGGER.warn("[GoldLeaf-MultiGPU S-004] Failed closing GPU delegate {}", i, ex);
                }
            }
        }
    }
}
