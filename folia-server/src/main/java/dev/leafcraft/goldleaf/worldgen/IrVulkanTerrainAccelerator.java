package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass;
import io.github.dailystruggle.bytecode.transpile.OpenClBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.VulkanSpirvBackendEmitter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Portable Vulkan Compute ({@code SPIR-V}) {@link TerrainGenerationAccelerator}
 * ({@code goldleaf-ADR-029} §3, {@code goldleaf-ADR-004}, {@code goldleaf-ADR-017}).
 *
 * <p>Lowers MC {@code 26.3+} {@link NoiseRouter#finalDensity()} graphs via
 * {@link DensityFunctionIrLowerer} and {@link VulkanSpirvBackendEmitter}
 * ({@link ConceptBackendEmitter.BatchLayout#SECTION_PALETTE_FILL_U2}) into Vulkan 1.1+ SPIR-V
 * compute pipelines cached atomically on disk by {@link VulkanSpirvKernelCache}. Coalesces chunks
 * through {@link WorldgenWaveCoalescer}, honors {@link HybridWorldgenDispatcher} sparse-wave
 * delegation to Tier 1 Native CPU (and unified-memory iGPU thresholds), and writes sections back
 * through {@link CompactSectionWritebackBufferPool} and {@link CompactSectionWritebackApplier}
 * off-tick ({@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-004, goldleaf-ADR-017, goldleaf-ADR-029
 * @trace S-001, S-002, S-004, S-005
 */
@NullMarked
public final class IrVulkanTerrainAccelerator implements TerrainGenerationAccelerator, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(IrVulkanTerrainAccelerator.class);

    public record CompiledVulkanKernel(
        String kernelKey,
        String glslSource,
        GoldLeafVulkanBridge.@Nullable CompiledPipeline pipeline
    ) {
        public boolean hasLivePipeline() {
            return this.pipeline != null && !this.pipeline.isClosed();
        }
    }

    public record DispatchStats(long gpuKernelNanos, long readbackNanos) {
    }

    private final VulkanSpirvKernelCache kernelCache;
    private final VulkanSpirvBackendEmitter spirvEmitter = new VulkanSpirvBackendEmitter();
    private final int deviceIndex;
    private final boolean gpuReady;
    private final ExecutorService compilerExecutor;
    private final ExecutorService waveDispatchExecutor;
    private final ExecutorService hostApplyExecutor;
    private final @Nullable ExecutorService nativeCpuSpilloverExecutor;
    private final int nativeCpuSpilloverThreadCount;
    private final WorldgenWaveCoalescer<TerrainTask, CompletableFuture<Boolean>> terrainWaveCoalescer;
    private final CompactSectionWritebackBufferPool writebackBufferPool;
    private final @Nullable NativeCpuTerrainAccelerator hybridCpuDelegate;
    private final OpenClFailureCircuitBreaker circuitBreaker = new OpenClFailureCircuitBreaker("vulkan-worldgen");
    private final ConcurrentHashMap<String, CompletableFuture<@Nullable CompiledVulkanKernel>> routerKernels =
        new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object originsBufferLock = new Object();
    private @Nullable ByteBuffer originsStagingBuffer;
    private int originsStagingCapSections;

    private final LongAdder vulkanAcceleratedChunks = new LongAdder();
    private final LongAdder hybridCpuChunks = new LongAdder();
    private final LongAdder cpuFallbackChunks = new LongAdder();
    private final LongAdder coalescedWaves = new LongAdder();
    private final LongAdder totalGpuKernelNanos = new LongAdder();
    private final LongAdder totalReadbackNanos = new LongAdder();
    private final LongAdder totalHostApplyNanos = new LongAdder();

    public IrVulkanTerrainAccelerator(final VulkanSpirvKernelCache kernelCache) {
        this(kernelCache, 0);
    }

    public IrVulkanTerrainAccelerator(final VulkanSpirvKernelCache kernelCache, final int deviceIndex) {
        this.kernelCache = Objects.requireNonNull(kernelCache, "kernelCache");
        this.deviceIndex = Math.max(0, deviceIndex);
        this.gpuReady = GoldLeafVulkanBridge.isAvailable()
            && this.deviceIndex < GoldLeafVulkanBridge.deviceCount();

        final GoldLeafConfig cfg = GoldLeafConfig.get();
        int waveMax = cfg != null && cfg.worldgen != null
            ? Math.max(1, Math.min(64, cfg.worldgen.waveMaxSize))
            : WorldgenWaveCoalescer.DEFAULT_MAX_WAVE_SIZE;
        long deadlineNs = cfg != null && cfg.worldgen != null
            ? TimeUnit.MILLISECONDS.toNanos(Math.max(1, Math.min(10, cfg.worldgen.waveFlushDeadlineMs)))
            : WorldgenWaveCoalescer.DEFAULT_FLUSH_DEADLINE_NANOS;
        if (this.gpuReady && GoldLeafVulkanBridge.deviceIsUnifiedMemory(this.deviceIndex)) {
            final int igpuMin = cfg != null && cfg.worldgen != null
                ? Math.max(1, cfg.worldgen.igpuMinWaveSize)
                : 2;
            waveMax = Math.max(igpuMin, Math.min(waveMax, 16));
            deadlineNs = Math.min(deadlineNs, TimeUnit.MILLISECONDS.toNanos(1L));
        }

        final int configuredApply = cfg != null && cfg.worldgen != null ? cfg.worldgen.applyPoolThreads : 0;
        final int applyThreads = WorldgenWorkerPacer.resolveHostApplyThreads(
            configuredApply,
            Runtime.getRuntime().availableProcessors(),
            1
        );

        this.compilerExecutor = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "GoldLeaf-Vulkan-Compiler-" + this.deviceIndex);
            t.setDaemon(true);
            return t;
        });
        this.waveDispatchExecutor = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "GoldLeaf-Vulkan-Wave-" + this.deviceIndex);
            t.setDaemon(true);
            return t;
        });
        final AtomicInteger applyTid = new AtomicInteger(1);
        this.hostApplyExecutor = Executors.newFixedThreadPool(applyThreads, r -> {
            final Thread t = new Thread(r, "GoldLeaf-Vulkan-Apply-" + this.deviceIndex + "-" + applyTid.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.writebackBufferPool = new CompactSectionWritebackBufferPool(8, Math.max(24, waveMax * 24));

        NativeCpuTerrainAccelerator cpuDel = null;
        if (cfg != null
            && cfg.worldgen != null
            && cfg.worldgen.nativeCpuEnabled
            && !NativeCpuWorldgenBridge.isDisabledByProperty()
            && NativeCpuWorldgenBridge.isAvailable()) {
            final Path nativeCacheDir = kernelCache.cacheDir().getParent() != null
                ? kernelCache.cacheDir().getParent().resolve("goldleaf-native-cpu")
                : kernelCache.cacheDir().resolve("native-cpu");
            cpuDel = new NativeCpuTerrainAccelerator(nativeCacheDir);
        }
        this.hybridCpuDelegate = cpuDel;
        if (cpuDel != null) {
            final int spilloverThreads = IrOpenClTerrainAccelerator.resolveTier1SpilloverThreadCount(cfg);
            this.nativeCpuSpilloverExecutor = IrOpenClTerrainAccelerator.createSharedTier1SpilloverExecutor(
                "GoldLeaf-Vulkan-Spillover-" + this.deviceIndex,
                spilloverThreads
            );
            this.nativeCpuSpilloverThreadCount = spilloverThreads;
        } else {
            this.nativeCpuSpilloverExecutor = null;
            this.nativeCpuSpilloverThreadCount = 0;
        }

        this.terrainWaveCoalescer = new WorldgenWaveCoalescer<>(
            waveMax,
            deadlineNs,
            (key, batch) -> dispatchTerrainWaveBatchAsync(batch),
            this.waveDispatchExecutor
        );
    }

    public boolean isGpuReady() {
        return this.gpuReady && !this.closed.get();
    }

    public int deviceIndex() {
        return this.deviceIndex;
    }

    public long vulkanAcceleratedChunks() {
        return this.vulkanAcceleratedChunks.sum();
    }

    public long hybridCpuChunks() {
        return this.hybridCpuChunks.sum();
    }

    public long cpuFallbackChunks() {
        return this.cpuFallbackChunks.sum();
    }

    public int nativeCpuSpilloverThreadCount() {
        return this.nativeCpuSpilloverThreadCount;
    }

    ExecutorService hostApplyExecutor() {
        return this.hostApplyExecutor;
    }

    @Nullable ExecutorService nativeCpuSpilloverExecutor() {
        return this.nativeCpuSpilloverExecutor;
    }

    public long coalescedWaves() {
        return this.coalescedWaves.sum();
    }

    @Override
    public ParityMode parityMode() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.worldgen != null
            ? ParityMode.fromConfig(cfg.worldgen.parityMode)
            : ParityMode.VANILLA_EXACT;
    }

    @Override
    public boolean isSurfaceAlreadyApplied(final @Nullable ChunkAccess chunk) {
        return chunk != null && this.hybridCpuDelegate != null && this.hybridCpuDelegate.isSurfaceAlreadyApplied(chunk);
    }

    @Override
    public WaveResult accelerateBiomes(final @Nullable WorldGenContext context, final List<BiomeTask> tasks) {
        if (this.hybridCpuDelegate != null && !tasks.isEmpty()) {
            return this.hybridCpuDelegate.accelerateBiomes(context, tasks);
        }
        return WaveResult.noneHandled(tasks.size());
    }

    @Override
    public WaveResult accelerateTerrain(final @Nullable WorldGenContext context, final List<TerrainTask> tasks) {
        final int n = tasks.size();
        if (n == 0) {
            return WaveResult.noneHandled(0);
        }
        if (!isGpuReady()) {
            this.cpuFallbackChunks.add(n);
            return delegateUnhandledTerrainToNativeCpu(context, tasks, new boolean[n]);
        }
        final List<CompletableFuture<CompletableFuture<Boolean>>> submitted = new ArrayList<>(n);
        final boolean[] eligible = new boolean[n];
        for (int i = 0; i < n; i++) {
            final TerrainTask task = tasks.get(i);
            if (!isEligibleForVulkanSectionFill(task)) {
                this.cpuFallbackChunks.increment();
                submitted.add(null);
                continue;
            }
            eligible[i] = true;
            final WorldgenWaveCoalescer.WaveKey key = new WorldgenWaveCoalescer.WaveKey(
                task.level().dimension().identifier().toString(),
                System.identityHashCode(task.randomState())
            );
            submitted.add(this.terrainWaveCoalescer.submit(key, task));
        }

        final boolean[] handled = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (!eligible[i]) {
                continue;
            }
            try {
                final CompletableFuture<Boolean> inner = submitted.get(i).join();
                handled[i] = Boolean.TRUE.equals(inner != null ? inner.join() : Boolean.FALSE);
            } catch (final RuntimeException ex) {
                LOGGER.warn("[GoldLeaf-Vulkan S-004] Vulkan terrain wave await failed; falling back to CPU", ex);
                this.cpuFallbackChunks.increment();
                handled[i] = false;
            }
        }
        return delegateUnhandledTerrainToNativeCpu(context, tasks, handled);
    }

    private WaveResult delegateUnhandledTerrainToNativeCpu(
        final @Nullable WorldGenContext context,
        final List<TerrainTask> tasks,
        final boolean[] handled
    ) {
        final NativeCpuTerrainAccelerator cpuDelegate = this.hybridCpuDelegate;
        if (cpuDelegate == null || this.closed.get()) {
            return new WaveResult(handled, 0L, 0L, 0L);
        }
        final List<TerrainTask> unhandled = new ArrayList<>();
        final int[] origIdx = new int[tasks.size()];
        int count = 0;
        for (int i = 0; i < tasks.size(); i++) {
            if (!handled[i]) {
                unhandled.add(tasks.get(i));
                origIdx[count++] = i;
            }
        }
        if (count == 0) {
            return new WaveResult(handled, 0L, 0L, 0L);
        }
        try {
            final WaveResult cpuRes = cpuDelegate.accelerateTerrain(context, unhandled);
            for (int j = 0; j < count; j++) {
                if (cpuRes.isHandled(j)) {
                    handled[origIdx[j]] = true;
                    this.hybridCpuChunks.increment();
                }
            }
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Vulkan S-004] Tier-1 Native CPU TERRAIN fallback failed for {} chunks", count, ex);
        }
        return new WaveResult(handled, 0L, 0L, 0L);
    }

    static boolean isEligibleForVulkanSectionFill(final TerrainTask task) {
        if (!task.blender().isEmpty()) {
            return false;
        }
        if (task.settings().aquifers().isPresent()) {
            return false;
        }
        if (task.beardifier() != null && task.beardifier() != Beardifier.EMPTY) {
            return false;
        }
        final DensityVolume volume = task.volume();
        if (volume.sizeX() != 16 || volume.sizeZ() != 16 || volume.sizeY() <= 0 || (volume.sizeY() & 15) != 0) {
            return false;
        }
        return volume.stepBlockX() == 1 && volume.stepBlockY() == 1 && volume.stepBlockZ() == 1;
    }

    private List<CompletableFuture<Boolean>> dispatchTerrainWaveBatchAsync(final List<TerrainTask> batch) {
        final int n = batch.size();
        final List<CompletableFuture<Boolean>> results = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            results.add(CompletableFuture.completedFuture(Boolean.FALSE));
        }
        if (n == 0 || !isGpuReady()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }

        final ExecutorService spillover = this.nativeCpuSpilloverExecutor;
        if (this.hybridCpuDelegate != null && spillover != null) {
            final HybridWorldgenDispatcher.DispatchDecision decision = HybridWorldgenDispatcher.decide(
                HybridWorldgenDispatcher.Policy.fromConfig(),
                n,
                true,
                GoldLeafVulkanBridge.deviceIsUnifiedMemory(this.deviceIndex),
                this.terrainWaveCoalescer.inFlightWaves() > 1,
                true
            );
            if (decision.tier() == HybridWorldgenDispatcher.ExecutionTier.TIER_1_NATIVE_CPU) {
                final NativeCpuTerrainAccelerator cpuDelegate = this.hybridCpuDelegate;
                return dispatchHybridCpuTerrainWaveAsync(
                    batch,
                    task -> cpuDelegate.accelerateTerrain(null, List.of(task)).isHandled(0),
                    task -> task.chunk().getPos(),
                    spillover,
                    this.closed,
                    this.hybridCpuChunks
                );
            }
        }

        final TerrainTask first = batch.get(0);
        if (first.settings().aquifers().isPresent()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        final ParityMode mode = parityMode();
        final CompletableFuture<@Nullable CompiledVulkanKernel> kernelFuture =
            getOrScheduleRouterKernelFuture(first, mode);
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final boolean requireAccel = cfg != null && cfg.worldgen != null && cfg.worldgen.requireAccelerator;
        if (!kernelFuture.isDone() && !requireAccel) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        final CompiledVulkanKernel compiled = kernelFuture.join();
        if (compiled == null || !compiled.hasLivePipeline()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        return dispatchTerrainWaveWithKernelAsync(batch, compiled);
    }

    static <T> List<CompletableFuture<Boolean>> dispatchHybridCpuTerrainWaveAsync(
        final List<T> hybridTasks,
        final java.util.function.Predicate<T> taskRunner,
        final java.util.function.Function<T, net.minecraft.world.level.ChunkPos> chunkPosExtractor,
        final ExecutorService workerExecutor,
        final AtomicBoolean closedFlag,
        final LongAdder hybridChunkCounter
    ) {
        final int n = hybridTasks.size();
        final List<CompletableFuture<Boolean>> futures = new ArrayList<>(n);
        if (closedFlag.get() || workerExecutor.isShutdown()) {
            for (int i = 0; i < n; i++) {
                futures.add(CompletableFuture.completedFuture(Boolean.FALSE));
            }
            return futures;
        }
        for (int i = 0; i < n; i++) {
            final T task = hybridTasks.get(i);
            final CompletableFuture<Boolean> fut = new CompletableFuture<>();
            futures.add(fut);
            try {
                workerExecutor.execute(() -> {
                    if (closedFlag.get()) {
                        fut.complete(Boolean.FALSE);
                        return;
                    }
                    try {
                        final boolean handled = taskRunner.test(task);
                        if (handled) {
                            hybridChunkCounter.increment();
                        }
                        fut.complete(handled);
                    } catch (final Throwable t) {
                        if (t instanceof Error fatalError) {
                            fut.completeExceptionally(fatalError);
                            return;
                        }
                        LOGGER.warn(
                            "[GoldLeaf-Vulkan S-004] Async Tier-1 Native CPU hybrid TERRAIN task failed for chunk {}",
                            chunkPosExtractor.apply(task),
                            t
                        );
                        fut.complete(Boolean.FALSE);
                    }
                });
            } catch (final RejectedExecutionException ex) {
                if (!closedFlag.get()) {
                    LOGGER.warn(
                        "[GoldLeaf-Vulkan S-004] nativeCpuSpilloverExecutor rejected Tier-1 Native CPU hybrid TERRAIN task for chunk {}",
                        chunkPosExtractor.apply(task),
                        ex
                    );
                }
                fut.complete(Boolean.FALSE);
            }
        }
        return futures;
    }

    private List<CompletableFuture<Boolean>> dispatchTerrainWaveWithKernelAsync(
        final List<TerrainTask> batch,
        final CompiledVulkanKernel compiled
    ) {
        final int n = batch.size();
        final List<CompletableFuture<Boolean>> results = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            results.add(CompletableFuture.completedFuture(Boolean.FALSE));
        }
        final TerrainTask first = batch.get(0);
        final NoiseGeneratorSettings settings = first.settings();
        final DensityVolume firstVol = first.volume();
        final int sectionCount = firstVol.sizeY() >>> 4;
        final int seaLevel = settings.seaLevel();
        final int deepFluidY = Math.min(-54, seaLevel);

        final List<Integer> eligibleIndices = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final TerrainTask task = batch.get(i);
            final DensityVolume vol = task.volume();
            if (isEligibleForVulkanSectionFill(task)
                && (vol.sizeY() >>> 4) == sectionCount
                && task.settings().seaLevel() == seaLevel) {
                eligibleIndices.add(i);
            }
        }
        if (eligibleIndices.isEmpty()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }

        final int waveSize = eligibleIndices.size();
        final int[] originsXyz4 = new int[waveSize * 4];
        for (int k = 0; k < waveSize; k++) {
            final DensityVolume vol = batch.get(eligibleIndices.get(k)).volume();
            originsXyz4[k * 4] = vol.minBlockX();
            originsXyz4[k * 4 + 1] = vol.minBlockY();
            originsXyz4[k * 4 + 2] = vol.minBlockZ();
            originsXyz4[k * 4 + 3] = 0;
        }

        if (!this.circuitBreaker.tryAcquireGpu()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        final CompactSectionWritebackBufferPool.PooledWaveLease lease =
            this.writebackBufferPool.acquire(waveSize * sectionCount, waveSize);
        final DispatchStats stats;
        try {
            stats = executeSectionPaletteFillBatch(
                compiled,
                originsXyz4,
                waveSize,
                sectionCount,
                seaLevel,
                deepFluidY,
                lease.buffer()
            );
            this.circuitBreaker.recordSuccess();
        } catch (final RuntimeException ex) {
            lease.releaseAll();
            if (!this.circuitBreaker.recordFailure("vulkan-terrain-wave", ex)) {
                LOGGER.warn("[GoldLeaf-Vulkan S-004] Vulkan wave dispatch failed for {} chunks; falling back to CPU", waveSize, ex);
            }
            this.cpuFallbackChunks.add(n);
            return results;
        }

        this.coalescedWaves.increment();
        this.vulkanAcceleratedChunks.add(waveSize);
        if (waveSize < n) {
            this.cpuFallbackChunks.add(n - waveSize);
        }
        this.totalGpuKernelNanos.add(stats.gpuKernelNanos());
        this.totalReadbackNanos.add(stats.readbackNanos());

        final CompactSectionWritebackBuffer dmaBuffer = lease.buffer();
        for (int k = 0; k < waveSize; k++) {
            final int chunkIndexInWave = k;
            final int origIdx = eligibleIndices.get(k);
            final TerrainTask task = batch.get(origIdx);
            final DensityVolume vol = task.volume();
            final CompletableFuture<Boolean> chunkFuture = new CompletableFuture<>();
            results.set(origIdx, chunkFuture);
            try {
                this.hostApplyExecutor.execute(() -> {
                    final long applyStart = System.nanoTime();
                    try {
                        CompactSectionWritebackApplier.applyToChunk(
                            dmaBuffer,
                            chunkIndexInWave,
                            sectionCount,
                            vol.minBlockY(),
                            task.chunk(),
                            Blocks.AIR.defaultBlockState(),
                            task.settings().defaultBlock(),
                            task.settings().defaultFluid(),
                            Blocks.LAVA.defaultBlockState()
                        );
                        this.totalHostApplyNanos.add(System.nanoTime() - applyStart);
                        chunkFuture.complete(Boolean.TRUE);
                    } catch (final Throwable ex) {
                        if (ex instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn(
                            "[GoldLeaf-Vulkan S-004] Vulkan terrain hostApply failed for chunk {}; falling back to CPU",
                            task.chunk().getPos(),
                            ex
                        );
                        this.cpuFallbackChunks.increment();
                        chunkFuture.complete(Boolean.FALSE);
                    } finally {
                        lease.releaseChunk();
                    }
                });
            } catch (final RejectedExecutionException ex) {
                lease.releaseChunk();
                this.cpuFallbackChunks.increment();
                chunkFuture.complete(Boolean.FALSE);
            }
        }
        return results;
    }

    /**
     * Compiles a {@link BytecodeConceptIr.ConceptModule} into a Vulkan {@code SECTION_PALETTE_FILL_U2}
     * SPIR-V pipeline via {@link VulkanSpirvBackendEmitter} and {@link VulkanSpirvKernelCache}.
     */
    public @Nullable CompiledVulkanKernel compileSectionFillModule(
        final BytecodeConceptIr.ConceptModule lifted,
        final String kernelKey,
        final ParityMode mode
    ) {
        return compileSectionFillModule(lifted, null, kernelKey, mode);
    }

    public @Nullable CompiledVulkanKernel compileSectionFillModule(
        final BytecodeConceptIr.ConceptModule lifted,
        final OpenClBackendEmitter.@Nullable CoarseInterpSpec coarseSpec,
        final String kernelKey,
        final ParityMode mode
    ) {
        Objects.requireNonNull(lifted, "lifted");
        Objects.requireNonNull(kernelKey, "kernelKey");
        Objects.requireNonNull(mode, "mode");
        final ConceptBackendEmitter.GpuExactArithmeticMode arithmeticMode = selectArithmeticMode(mode);
        final ConceptBackendEmitter.EmitOptions emitOptions = ConceptBackendEmitter.EmitOptions.of(
            arithmeticMode,
            ConceptBackendEmitter.BatchLayout.SECTION_PALETTE_FILL_U2
        );
        final BytecodeConceptIr.ConceptModule optimized = ConceptOptimizerPass.optimize(lifted, emitOptions);
        final ConceptBackendEmitter.TranspiledArtifact artifact = this.spirvEmitter.emit(optimized, emitOptions, coarseSpec);
        final GoldLeafVulkanBridge.CompiledPipeline pipeline =
            this.kernelCache.getOrCompile(this.deviceIndex, kernelKey, artifact.sourceCode());
        if (pipeline == null) {
            return null;
        }
        return new CompiledVulkanKernel(kernelKey, artifact.sourceCode(), pipeline);
    }

    /**
     * Executes a {@code SECTION_PALETTE_FILL_U2} Vulkan Compute wave and writes both the 2-bit
     * section words and workgroup-reduced 8-byte section metadata directly into {@code outBuffer}.
     */
    public DispatchStats executeSectionPaletteFillBatch(
        final CompiledVulkanKernel compiled,
        final int[] chunkOriginsXyz4,
        final int waveSize,
        final int sectionCount,
        final int seaLevel,
        final int deepFluidY,
        final CompactSectionWritebackBuffer outBuffer
    ) {
        Objects.requireNonNull(compiled, "compiled");
        Objects.requireNonNull(chunkOriginsXyz4, "chunkOriginsXyz4");
        Objects.requireNonNull(outBuffer, "outBuffer");
        final GoldLeafVulkanBridge.CompiledPipeline pipeline = compiled.pipeline();
        if (pipeline == null || pipeline.isClosed()) {
            throw new IllegalStateException("Vulkan pipeline is unavailable or closed");
        }
        if (waveSize <= 0 || sectionCount <= 0) {
            throw new IllegalArgumentException("waveSize and sectionCount must be > 0");
        }
        if (chunkOriginsXyz4.length < waveSize * 4) {
            throw new IllegalArgumentException("chunkOriginsXyz4 length < waveSize * 4");
        }
        final int totalSections = Math.multiplyExact(waveSize, sectionCount);
        outBuffer.ensureCapacity(waveSize, sectionCount);

        final int inBytes = Math.multiplyExact(totalSections, 16);
        final int outBytes = Math.multiplyExact(totalSections, CompactSectionWritebackBuffer.WORD_BYTES_PER_SECTION);
        final int metaBytes = Math.multiplyExact(totalSections, AbstractCompactWritebackBuffer.META_BYTES_PER_SECTION);
        final int[] pc = new int[16];
        pc[3] = totalSections;
        pc[4] = seaLevel;
        pc[5] = deepFluidY;
        pc[6] = 1; // enable GPU workgroup-reduced 8-byte section metadata into AuxBuf

        final long[] timings = new long[2];
        synchronized (this.originsBufferLock) {
            final ByteBuffer inBuf = ensureOriginsStagingBufferLocked(totalSections);
            final IntBuffer intView = inBuf.asIntBuffer();
            int pos = 0;
            for (int c = 0; c < waveSize; c++) {
                final int ox = chunkOriginsXyz4[c * 4];
                final int baseY = chunkOriginsXyz4[c * 4 + 1];
                final int oz = chunkOriginsXyz4[c * 4 + 2];
                for (int s = 0; s < sectionCount; s++) {
                    intView.put(pos++, ox);
                    intView.put(pos++, baseY + (s << 4));
                    intView.put(pos++, oz);
                    intView.put(pos++, 0);
                }
            }
            final int rc = pipeline.dispatch(
                inBuf,
                inBytes,
                outBuffer.wordsDirectBuffer(),
                outBytes,
                outBuffer.metaDirectBuffer(),
                metaBytes,
                pc,
                totalSections,
                1,
                1,
                timings
            );
            if (rc != 0) {
                throw new IllegalStateException(
                    "Vulkan SECTION_PALETTE_FILL_U2 dispatch failed (rc=" + rc + ", err=" + GoldLeafVulkanBridge.lastError() + ")"
                );
            }
        }
        return new DispatchStats(timings[0], timings[1]);
    }

    private ByteBuffer ensureOriginsStagingBufferLocked(final int requiredSections) {
        if (this.originsStagingBuffer == null || this.originsStagingCapSections < requiredSections) {
            final int cap = Math.max(requiredSections, 256);
            this.originsStagingBuffer = ByteBuffer.allocateDirect(cap * 16).order(ByteOrder.LITTLE_ENDIAN);
            this.originsStagingCapSections = cap;
        }
        return this.originsStagingBuffer;
    }

    static String routerKernelCacheKey(
        final String dimId,
        final long seed,
        final NoiseGeneratorSettings settings,
        final ParityMode mode,
        final boolean macroNoise
    ) {
        return dimId + ":" + seed
            + ":" + System.identityHashCode(settings)
            + ":" + settings.hashCode()
            + ":" + mode.name() + ":vk_u2:" + (macroNoise ? "m13" : "full");
    }

    private CompletableFuture<@Nullable CompiledVulkanKernel> getOrScheduleRouterKernelFuture(
        final TerrainTask sampleTask,
        final ParityMode mode
    ) {
        final NoiseRouter router = sampleTask.noiseRouter();
        final String dimId = sampleTask.level().dimension().identifier().toString();
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final boolean macroNoise = cfg != null && cfg.worldgen != null && cfg.worldgen.macroNoiseOctaves;
        final String routerKey = routerKernelCacheKey(
            dimId,
            sampleTask.level().getSeed(),
            sampleTask.settings(),
            mode,
            macroNoise
        );
        return this.routerKernels.computeIfAbsent(
            routerKey,
            ignored -> CompletableFuture.supplyAsync(() -> {
                final DensityFunction.CompileContext compileCtx = sampleTask.randomState().paper$compileContext();
                final String moduleName = "vk_" + VulkanSpirvKernelCache.sanitizeKey(dimId) + "_terrain";
                final DensityFunctionIrLowerer.SplitLoweringResult lowered = DensityFunctionIrLowerer.lowerSplitForSectionFill(
                    router.finalDensity(),
                    compileCtx,
                    moduleName,
                    macroNoise,
                    false
                );
                if (!lowered.isSupported() || lowered.module() == null) {
                    LOGGER.warn(
                        "[GoldLeaf-Vulkan S-004] DensityFunctionIrLowerer declined dimension '{}': {}",
                        dimId,
                        lowered.unsupportedReason()
                    );
                    return null;
                }
                return compileSectionFillModule(lowered.module(), lowered.coarseSpec(), routerKey, mode);
            }, this.compilerExecutor).exceptionally(ex -> {
                LOGGER.warn("[GoldLeaf-Vulkan S-004] Async Vulkan terrain kernel compile failed for '{}'", dimId, ex);
                return null;
            })
        );
    }

    ConceptBackendEmitter.GpuExactArithmeticMode selectArithmeticMode(final ParityMode parityMode) {
        return switch (parityMode) {
            case FAST -> ConceptBackendEmitter.GpuExactArithmeticMode.DOWNCAST_FP32;
            case VANILLA_EXACT -> (this.gpuReady && GoldLeafVulkanBridge.deviceSupportsInt64(this.deviceIndex))
                ? ConceptBackendEmitter.GpuExactArithmeticMode.INT64_Q32_FP32
                : ConceptBackendEmitter.GpuExactArithmeticMode.DOWNCAST_FP32;
            case VANILLA_EXACT_FP64 -> {
                if (this.gpuReady && GoldLeafVulkanBridge.deviceSupportsFp64(this.deviceIndex)) {
                    yield ConceptBackendEmitter.GpuExactArithmeticMode.NATIVE_FP64;
                }
                yield (this.gpuReady && GoldLeafVulkanBridge.deviceSupportsInt64(this.deviceIndex))
                    ? ConceptBackendEmitter.GpuExactArithmeticMode.INT64_Q32_FP32
                    : ConceptBackendEmitter.GpuExactArithmeticMode.DOWNCAST_FP32;
            }
        };
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        try {
            this.terrainWaveCoalescer.close();
        } finally {
            this.waveDispatchExecutor.shutdownNow();
            this.hostApplyExecutor.shutdownNow();
            if (this.nativeCpuSpilloverExecutor != null) {
                this.nativeCpuSpilloverExecutor.shutdownNow();
            }
            this.compilerExecutor.shutdownNow();
            awaitExecutorTermination(this.waveDispatchExecutor, 250L);
            awaitExecutorTermination(this.hostApplyExecutor, 250L);
            if (this.nativeCpuSpilloverExecutor != null) {
                awaitExecutorTermination(this.nativeCpuSpilloverExecutor, 250L);
            }
            awaitExecutorTermination(this.compilerExecutor, 250L);
            if (this.hybridCpuDelegate != null) {
                this.hybridCpuDelegate.close();
            }
            this.writebackBufferPool.close();
            this.kernelCache.close();
            synchronized (this.originsBufferLock) {
                this.originsStagingBuffer = null;
                this.originsStagingCapSections = 0;
            }
        }
    }

    private static void awaitExecutorTermination(final ExecutorService executor, final long timeoutMs) {
        try {
            executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
