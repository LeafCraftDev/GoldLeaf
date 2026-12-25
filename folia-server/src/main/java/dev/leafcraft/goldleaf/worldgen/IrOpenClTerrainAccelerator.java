package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.config.HardwareEnvelope;
import dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr;
import io.github.dailystruggle.bytecode.transpile.BytecodeSsaLifter;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass;
import io.github.dailystruggle.bytecode.transpile.OpenClBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.WorldgenKernelSwapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import net.minecraft.SharedConstants;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Native GoldLeaf {@link TerrainGenerationAccelerator} backed by {@code :bytecode-api}'s Tier-1
 * SSA IR lifter ({@link BytecodeSsaLifter} / {@link ConceptOptimizerPass} /
 * {@link OpenClBackendEmitter}) and {@link GoldLeafOpenClBridge} + {@link OpenClKernelCache}
 * ({@code goldleaf-ADR-004}).
 *
 * <p>Replaces the retired external {@code LeafGen} plugin's reflective interception and hand-authored
 * {@code FN_*} stampers with a directly testable, single-pipeline IR-to-OpenCL compiler targeting
 * MC {@code 26.3}'s chunk-local {@code DensityVolume} flat {@code float[]} layout.</p>
 *
 * <p><b>Off-tick lift/compile isolation ({@code [DSN-3]} / {@code S-005}):</b> All IR lifting,
 * optimization, OpenCL source emission, and {@code clBuildProgram} calls run exclusively on a
 * dedicated bounded daemon executor ({@code goldleaf-ir-opencl-compiler}), never on Minecraft main
 * or Folia region tick threads.</p>
 *
 * @governedBy goldleaf-ADR-004, leafgen-ADR-008
 * @trace S-002, S-004, S-005
 */
public final class IrOpenClTerrainAccelerator implements TerrainGenerationAccelerator, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(IrOpenClTerrainAccelerator.class);
    private static final String DEFAULT_BUILD_OPTS_STRICT = "-cl-std=CL1.2";
    private static final String DEFAULT_BUILD_OPTS_FP32 = "-cl-std=CL1.2 -cl-mad-enable -cl-no-signed-zeros -cl-finite-math-only";

    private final OpenClKernelCache kernelCache;
    private final OpenClBackendEmitter openClEmitter;
    private final ExecutorService compilerExecutor;
    private final ExecutorService waveDispatchExecutor;
    private final ExecutorService biomeDispatchExecutor;
    private final ExecutorService hostApplyExecutor;
    private final @Nullable ExecutorService nativeCpuSpilloverExecutor;
    private final boolean ownsNativeCpuSpilloverExecutor;
    private final int nativeCpuSpilloverThreadCount;
    private final ExecutorService terrainContinuationExecutor;
    private final CompactSectionWritebackBufferPool writebackBufferPool;
    private final GpuOrePlacementEngine orePlacementEngine;
    private final GpuLightEngine lightEngine;
    private record PreparedTerrainTask(
        TerrainTask task,
        @Nullable byte[] packedBiomesHalo,
        @Nullable int[] packedCarvingMask
    ) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof PreparedTerrainTask other)) {
                return false;
            }
            return Objects.equals(this.task, other.task)
                && Arrays.equals(this.packedBiomesHalo, other.packedBiomesHalo)
                && Arrays.equals(this.packedCarvingMask, other.packedCarvingMask);
        }

        @Override
        public int hashCode() {
            int result = Objects.hashCode(this.task);
            result = 31 * result + Arrays.hashCode(this.packedBiomesHalo);
            return 31 * result + Arrays.hashCode(this.packedCarvingMask);
        }

        @Override
        public String toString() {
            return "PreparedTerrainTask[task=" + this.task
                + ", packedBiomesHalo=" + Arrays.toString(this.packedBiomesHalo)
                + ", packedCarvingMask=" + Arrays.toString(this.packedCarvingMask) + "]";
        }
    }

    private static final class VanillaWaveScratch {
        int[] originsXyz4 = new int[0];
        byte[] biomesHalo = new byte[0];
        float[] prelimCorners4 = new float[0];
        int[] beardMeta2 = new int[0];
        int[] beardItems8 = new int[0];
        int[] carverMeta = new int[0];
        int[][] chunkCarverMasks = new int[0][];
        boolean[] carverEligible = new boolean[0];
        int[] carverMasksFlat = new int[0];
        byte[] outChunkFlags = new byte[0];
        int[] outCarverCounts = new int[0];
        byte[] outCoreBiomes = new byte[0];
    }

    private static final ThreadLocal<VanillaWaveScratch> VANILLA_WAVE_SCRATCH =
        ThreadLocal.withInitial(VanillaWaveScratch::new);

    static final int MAX_PRIMED_BIOME_ENTRIES = 8192;
    static final int MAX_PRIMED_TERRAIN_ENTRIES = 2048;

    record PrimedBiomeKey(String levelId, long chunkKey) {}

    record BiomeCoordRequest(
        ServerLevel level,
        NoiseBasedChunkGenerator generator,
        RandomState randomState,
        ChunkPos pos,
        int minY,
        int height
    ) {}

    sealed interface PrimedBiomePayload permits RTreeBiomePayload, Climate6BiomePayload {}

    record RTreeBiomePayload(
        byte[] biomeIds,
        int quartSizeY,
        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] palette
    ) implements PrimedBiomePayload {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof RTreeBiomePayload other)) {
                return false;
            }
            return this.quartSizeY == other.quartSizeY
                && Arrays.equals(this.biomeIds, other.biomeIds)
                && Arrays.equals(this.palette, other.palette);
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(this.quartSizeY);
            result = 31 * result + Arrays.hashCode(this.biomeIds);
            return 31 * result + Arrays.hashCode(this.palette);
        }

        @Override
        public String toString() {
            return "RTreeBiomePayload[biomeIds=" + Arrays.toString(this.biomeIds)
                + ", quartSizeY=" + this.quartSizeY
                + ", palette=" + Arrays.toString(this.palette) + "]";
        }
    }

    record Climate6BiomePayload(
        float[] climateInterleaved6,
        int quartSizeY,
        MultiNoiseBiomeSource multiNoise
    ) implements PrimedBiomePayload {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof Climate6BiomePayload other)) {
                return false;
            }
            return this.quartSizeY == other.quartSizeY
                && Objects.equals(this.multiNoise, other.multiNoise)
                && Arrays.equals(this.climateInterleaved6, other.climateInterleaved6);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.quartSizeY, this.multiNoise);
            return 31 * result + Arrays.hashCode(this.climateInterleaved6);
        }

        @Override
        public String toString() {
            return "Climate6BiomePayload[climateInterleaved6=" + Arrays.toString(this.climateInterleaved6)
                + ", quartSizeY=" + this.quartSizeY
                + ", multiNoise=" + this.multiNoise + "]";
        }
    }

    /**
     * Strictly bounded, {@code ChunkAccess}-free FIFO cache for proactively primed GPU biome
     * futures ({@code S-002}). Cancelled chunks that never reach {@code ChunkStatus.BIOMES} are
     * automatically evicted once the cap is exceeded, keeping peak payload memory bounded.
     */
    static final class PrimedBiomeCache<T> {
        private final int maxEntries;
        private final java.util.function.@Nullable Consumer<CompletableFuture<@Nullable T>> onEvict;
        private final ConcurrentHashMap<PrimedBiomeKey, CompletableFuture<@Nullable T>> entries = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<PrimedBiomeKey> fifoOrder = new ConcurrentLinkedQueue<>();
        private final AtomicInteger approxSize = new AtomicInteger(0);
        private final LongAdder evicted = new LongAdder();

        PrimedBiomeCache(final int maxEntries) {
            this(maxEntries, null);
        }

        PrimedBiomeCache(
            final int maxEntries,
            final java.util.function.@Nullable Consumer<CompletableFuture<@Nullable T>> onEvict
        ) {
            if (maxEntries <= 0) {
                throw new IllegalArgumentException("maxEntries must be positive: " + maxEntries);
            }
            this.maxEntries = maxEntries;
            this.onEvict = onEvict;
        }

        boolean containsKey(final PrimedBiomeKey key) {
            return this.entries.containsKey(key);
        }

        boolean putIfAbsent(final PrimedBiomeKey key, final CompletableFuture<@Nullable T> future) {
            if (this.entries.putIfAbsent(key, future) != null) {
                return false;
            }
            this.fifoOrder.add(key);
            int size = this.approxSize.incrementAndGet();
            int steps = 0;
            while (size > this.maxEntries && steps++ < 16) {
                final PrimedBiomeKey oldest = this.fifoOrder.poll();
                if (oldest == null) {
                    break;
                }
                final CompletableFuture<@Nullable T> removed = this.entries.remove(oldest);
                if (removed != null) {
                    this.evicted.increment();
                    size = this.approxSize.decrementAndGet();
                    if (this.onEvict != null) {
                        this.onEvict.accept(removed);
                    }
                }
            }
            return true;
        }

        @Nullable CompletableFuture<@Nullable T> remove(final PrimedBiomeKey key) {
            final CompletableFuture<@Nullable T> removed = this.entries.remove(key);
            if (removed != null) {
                this.approxSize.decrementAndGet();
            }
            return removed;
        }

        int size() {
            return this.entries.size();
        }

        long evictedCount() {
            return this.evicted.sum();
        }

        void clear() {
            if (this.onEvict != null) {
                for (final PrimedBiomeKey key : this.entries.keySet()) {
                    final CompletableFuture<@Nullable T> removed = this.entries.remove(key);
                    if (removed != null) {
                        this.onEvict.accept(removed);
                    }
                }
            }
            this.entries.clear();
            this.fifoOrder.clear();
            this.approxSize.set(0);
        }
    }

    private record FusedPrimeRequest(
        ServerLevel level,
        NoiseBasedChunkGenerator generator,
        NoiseGeneratorSettings settings,
        RandomState randomState,
        ChunkPos pos,
        int minY,
        int height,
        Beardifier beardifier,
        float prelim00,
        float prelim10,
        float prelim01,
        float prelim11,
        CompiledVanillaSurfaceKernel compiled,
        CompletableFuture<@Nullable PrimedBiomePayload> biomeFuture,
        CompletableFuture<@Nullable PrimedFusedTerrainEntry> terrainFuture
    ) {}

    private final class PrimedFusedWaveHandle {
        final CompactVanillaSurfaceWritebackBuffer waveBuffer;
        final net.minecraft.world.level.block.state.BlockState[] palette;
        final int minY;
        final int sizeY;
        final int sectionCount;
        final boolean useGpuCarver;
        final boolean useGpuFeatures;
        final boolean useVramLight;
        final byte[] outChunkFlags;
        final int @Nullable [] outCarverEvents;
        final int @Nullable [] outCarverCounts;
        final int @Nullable [] outVramLightMeta2;
        final AtomicInteger remaining;

        PrimedFusedWaveHandle(
            final CompactVanillaSurfaceWritebackBuffer waveBuffer,
            final net.minecraft.world.level.block.state.BlockState[] palette,
            final int minY,
            final int sizeY,
            final int sectionCount,
            final boolean useGpuCarver,
            final boolean useGpuFeatures,
            final boolean useVramLight,
            final byte[] outChunkFlags,
            final int @Nullable [] outCarverEvents,
            final int @Nullable [] outCarverCounts,
            final int @Nullable [] outVramLightMeta2,
            final int waveSize
        ) {
            this.waveBuffer = waveBuffer;
            this.palette = palette;
            this.minY = minY;
            this.sizeY = sizeY;
            this.sectionCount = sectionCount;
            this.useGpuCarver = useGpuCarver;
            this.useGpuFeatures = useGpuFeatures;
            this.useVramLight = useVramLight;
            this.outChunkFlags = outChunkFlags;
            this.outCarverEvents = outCarverEvents;
            this.outCarverCounts = outCarverCounts;
            this.outVramLightMeta2 = outVramLightMeta2;
            this.remaining = new AtomicInteger(waveSize);
        }

        void releaseOne() {
            if (this.remaining.decrementAndGet() == 0) {
                this.waveBuffer.clearActiveSlab();
                if (IrOpenClTerrainAccelerator.this.vanillaSurfaceBufferPool.size() < 32) {
                    IrOpenClTerrainAccelerator.this.vanillaSurfaceBufferPool.offerFirst(this.waveBuffer);
                }
            }
        }
    }

    private static final class PrimedFusedTerrainEntry {
        final PrimedFusedWaveHandle handle;
        final int batchIdx;
        final boolean carverEligible;
        final AtomicBoolean released = new AtomicBoolean(false);

        PrimedFusedTerrainEntry(
            final PrimedFusedWaveHandle handle,
            final int batchIdx,
            final boolean carverEligible
        ) {
            this.handle = handle;
            this.batchIdx = batchIdx;
            this.carverEligible = carverEligible;
        }

        void release() {
            if (this.released.compareAndSet(false, true)) {
                this.handle.releaseOne();
            }
        }
    }

    private final WorldgenWaveCoalescer<PreparedTerrainTask, CompletableFuture<Boolean>> terrainWaveCoalescer;
    private final WorldgenWaveCoalescer<BiomeCoordRequest, @Nullable PrimedBiomePayload> biomeWaveCoalescer;
    private final WorldgenWaveCoalescer<FusedPrimeRequest, Boolean> fusedPrimeWaveCoalescer;
    private final PrimedBiomeCache<PrimedBiomePayload> primedBiomeCache = new PrimedBiomeCache<>(MAX_PRIMED_BIOME_ENTRIES);
    private final PrimedBiomeCache<PrimedFusedTerrainEntry> primedTerrainCache = new PrimedBiomeCache<>(
        MAX_PRIMED_TERRAIN_ENTRIES,
        fut -> fut.whenComplete((entry, err) -> {
            if (entry != null) {
                entry.release();
            }
        })
    );
    private final LongAdder biomePrimedSubmitted = new LongAdder();
    private final LongAdder biomePrimedHitsReady = new LongAdder();
    private final LongAdder biomePrimedHitsInFlight = new LongAdder();
    private final LongAdder fusedPrimeSubmitted = new LongAdder();
    private final LongAdder fusedPrimeTerrainHitsReady = new LongAdder();
    private final LongAdder fusedPrimeTerrainHitsInFlight = new LongAdder();
    private final int deviceIndex;
    private final ConcurrentHashMap<String, CompletableFuture<CompiledDensityKernel>> inFlightCompiles = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<@Nullable CompiledDensityKernel>> routerSectionFillKernels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<@Nullable CompiledDensityKernel>> routerSurfaceFillKernels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<@Nullable CompiledVanillaSurfaceKernel>> routerVanillaSurfaceKernels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<@Nullable CompiledDensityKernel>> routerBiomeKernels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<@Nullable CompiledBiomeRTreeKernel>> routerBiomeRTreeKernels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Float> prelimCornerCache = new ConcurrentHashMap<>(4096);
    private static final int[] EMPTY_CARVING_MASK = new int[0];
    private final ConcurrentLinkedDeque<CompactSurfaceWritebackBuffer> surfaceBufferPool = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<CompactVanillaSurfaceWritebackBuffer> vanillaSurfaceBufferPool = new ConcurrentLinkedDeque<>();
    private final Set<ChunkAccess> surfaceAppliedChunks = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<ChunkAccess> carverAppliedChunks = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final LongAdder gpuCarvedChunks = new LongAdder();
    private final LongAdder carverOverflowFallbackChunks = new LongAdder();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final LongAdder coalescedWaves = new LongAdder();
    private final LongAdder gpuAcceleratedChunks = new LongAdder();
    static final int COMPACT_WAVE_MIN_CHECKOUT_BYTES = 128 * 1024;
    static final int COMPACT_WAVE_EST_BYTES_PER_SECTION = 256;

    private final LongAdder cpuFallbackChunks = new LongAdder();
    private final LongAdder gpuWaveOffHeapSpills = new LongAdder();
    private final LongAdder gpuCompactStreamRetries = new LongAdder();
    private final LongAdder surfaceSpecialFallbackChunks = new LongAdder();
    private final LongAdder totalGpuKernelNanos = new LongAdder();
    private final LongAdder totalReadbackNanos = new LongAdder();
    private final LongAdder totalHostApplyNanos = new LongAdder();
    private final OpenClFailureCircuitBreaker gpuCircuitBreaker = new OpenClFailureCircuitBreaker("worldgen");
    private final @Nullable NativeCpuTerrainAccelerator hybridCpuDelegate;
    private final boolean ownsHybridCpuDelegate;
    private final LongAdder hybridCpuTerrainChunks = new LongAdder();
    private final LongAdder nativeCpuFallbackChunks = new LongAdder();

    public OpenClFailureCircuitBreaker gpuCircuitBreaker() {
        return this.gpuCircuitBreaker;
    }

    public long hybridCpuTerrainChunks() {
        return this.hybridCpuTerrainChunks.sum();
    }

    public long nativeCpuFallbackChunks() {
        return this.nativeCpuFallbackChunks.sum();
    }

    static Path resolveNativeCpuCacheDir(final Path openClCacheDir) {
        final Path normalized = Objects.requireNonNull(openClCacheDir, "openClCacheDir").toAbsolutePath().normalize();
        return normalized.getParent() != null
            ? normalized.getParent().resolve("goldleaf-native-cpu")
            : normalized.resolve("native-cpu");
    }

    static @Nullable NativeCpuTerrainAccelerator createSharedNativeCpuDelegate(final Path openClCacheDir) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final boolean nativeCpuEnabled = cfg == null || cfg.worldgen == null || cfg.worldgen.nativeCpuEnabled;
        final boolean aotEnabled = cfg != null && cfg.worldgen != null && cfg.worldgen.nativeCpuAotCompile;
        if (!nativeCpuEnabled
            || NativeCpuWorldgenBridge.isDisabledByProperty()
            || (!NativeCpuWorldgenBridge.isAvailable() && !aotEnabled)) {
            return null;
        }
        return new NativeCpuTerrainAccelerator(resolveNativeCpuCacheDir(openClCacheDir));
    }

    static int resolveTier1SpilloverThreadCount(final @Nullable GoldLeafConfig cfg) {
        final int configured = cfg != null && cfg.worldgen != null ? cfg.worldgen.nativeCpuSpilloverThreads : 0;
        return WorldgenWorkerPacer.resolveTier1SpilloverThreads(configured, cfg, HardwareEnvelope.detect());
    }

    static ExecutorService createSharedTier1SpilloverExecutor(final String threadPrefix, final int threadCount) {
        final int threads = Math.max(1, Math.min(64, threadCount));
        final int spilloverPriority = Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1);
        final AtomicInteger spilloverThreadIds = new AtomicInteger(1);
        return Executors.newFixedThreadPool(threads, runnable -> {
            final Thread t = new Thread(runnable, threadPrefix + "-" + spilloverThreadIds.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(spilloverPriority);
            return t;
        });
    }

    public long gpuWaveOffHeapSpills() {
        return this.gpuWaveOffHeapSpills.sum();
    }

    public long gpuCompactStreamRetries() {
        return this.gpuCompactStreamRetries.sum();
    }

    /**
     * Estimates the contiguous {@code ActiveSlab} tail capacity to require at checkout for a
     * compacted GPU DMA wave ({@code goldleaf-ADR-053}). Uses ~11x Overworld average headroom
     * ({@code 256 B/section}, floor {@code 128 KiB}, ceiling {@code worstCaseBytes}) so 8 MiB
     * slabs pack to 95-98% instead of retiring half-empty on 24-64 chunk waves.
     */
    static int estimateCompactWaveCheckoutBytes(
        final int waveSize,
        final int sectionCount,
        final int worstCaseBytes
    ) {
        if (worstCaseBytes <= 0) {
            return 0;
        }
        if (worstCaseBytes <= COMPACT_WAVE_MIN_CHECKOUT_BYTES) {
            return worstCaseBytes;
        }
        final long estimated = (long) Math.max(1, waveSize)
            * (long) Math.max(1, sectionCount)
            * COMPACT_WAVE_EST_BYTES_PER_SECTION;
        return (int) Math.max(COMPACT_WAVE_MIN_CHECKOUT_BYTES, Math.min(worstCaseBytes, estimated));
    }

    /**
     * Computes the guaranteed-larger slab checkout size for the bounded single retry after
     * {@link GoldLeafOpenClBridge#ERR_COMPACT_STREAM_TOO_SMALL}, strictly exceeding
     * {@code currentBudgetBytes} so the undersized slab stays available for smaller waves while
     * bounding the request by {@code worstCaseBytes}.
     */
    static int computeCompactOverflowRetryBytes(
        final int neededBytes,
        final int currentBudgetBytes,
        final int worstCaseBytes
    ) {
        if (worstCaseBytes <= 0) {
            return 0;
        }
        if (neededBytes <= 0 || neededBytes > worstCaseBytes) {
            return worstCaseBytes;
        }
        final long minTarget = Math.max((long) neededBytes + 4096L, (long) Math.max(0, currentBudgetBytes) + 4096L);
        return (int) Math.min(worstCaseBytes, minTarget);
    }

    public int nativeCpuSpilloverThreadCount() {
        return this.nativeCpuSpilloverThreadCount;
    }

    public IrOpenClTerrainAccelerator(final Path cacheDir) {
        this(new OpenClKernelCache(cacheDir), 0, 1, null, null, 0);
    }

    public IrOpenClTerrainAccelerator(final OpenClKernelCache kernelCache, final int deviceIndex) {
        this(kernelCache, deviceIndex, 1, null, null, 0);
    }

    public IrOpenClTerrainAccelerator(
        final OpenClKernelCache kernelCache,
        final int deviceIndex,
        final int totalDeviceCount
    ) {
        this(kernelCache, deviceIndex, totalDeviceCount, null, null, 0);
    }

    IrOpenClTerrainAccelerator(
        final OpenClKernelCache kernelCache,
        final int deviceIndex,
        final int totalDeviceCount,
        final @Nullable NativeCpuTerrainAccelerator sharedCpuDelegate
    ) {
        this(kernelCache, deviceIndex, totalDeviceCount, sharedCpuDelegate, null, 0);
    }

    IrOpenClTerrainAccelerator(
        final OpenClKernelCache kernelCache,
        final int deviceIndex,
        final int totalDeviceCount,
        final @Nullable NativeCpuTerrainAccelerator sharedCpuDelegate,
        final @Nullable ExecutorService sharedSpilloverExecutor,
        final int sharedSpilloverThreadCount
    ) {
        this.kernelCache = Objects.requireNonNull(kernelCache, "kernelCache");
        this.deviceIndex = deviceIndex;
        final int safeDeviceCount = Math.max(1, totalDeviceCount);
        final String gpuTag = safeDeviceCount > 1 ? "-gpu" + deviceIndex : "";
        this.openClEmitter = new OpenClBackendEmitter();
        final int bgPriority = Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2);
        final int gpuDispatchPriority = Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1);
        final AtomicInteger threadIds = new AtomicInteger(1);
        // Single compiler thread per GPU: g_compile_mutex already serializes clBuildProgram, and 1 thread avoids
        // multi-arena glibc RSS inflation inside libnvidia-nvvm (goldleaf-ADR-017, goldleaf-ADR-037, S-002).
        this.compilerExecutor = Executors.newSingleThreadExecutor(runnable -> {
            final Thread t = new Thread(runnable, "goldleaf-ir-opencl-compiler" + gpuTag + "-" + threadIds.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(bgPriority);
            return t;
        });
        final AtomicInteger waveThreadIds = new AtomicInteger(1);
        this.waveDispatchExecutor = Executors.newFixedThreadPool(4, runnable -> {
            final Thread t = new Thread(runnable, "goldleaf-opencl-wave-dispatch" + gpuTag + "-" + waveThreadIds.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(gpuDispatchPriority);
            return t;
        });
        this.biomeDispatchExecutor = Executors.newSingleThreadExecutor(runnable -> {
            final Thread t = new Thread(runnable, "goldleaf-opencl-biome-dispatch" + gpuTag);
            t.setDaemon(true);
            t.setPriority(gpuDispatchPriority);
            return t;
        });
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int configuredApplyThreads = cfg != null && cfg.worldgen != null ? cfg.worldgen.applyPoolThreads : 0;
        final int applyThreads = WorldgenWorkerPacer.resolveHostApplyThreads(
            configuredApplyThreads,
            Runtime.getRuntime().availableProcessors(),
            safeDeviceCount
        );
        final AtomicInteger applyThreadIds = new AtomicInteger(1);
        this.hostApplyExecutor = Executors.newFixedThreadPool(applyThreads, runnable -> {
            final Thread t = new Thread(runnable, "goldleaf-opencl-host-apply" + gpuTag + "-" + applyThreadIds.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(gpuDispatchPriority);
            return t;
        });
        final int continuationThreads = Math.max(4, Runtime.getRuntime().availableProcessors() / (2 * safeDeviceCount));
        final AtomicInteger contThreadIds = new AtomicInteger(1);
        this.terrainContinuationExecutor = Executors.newFixedThreadPool(continuationThreads, runnable -> {
            final Thread t = new Thread(runnable, "goldleaf-terrain-continuation" + gpuTag + "-" + contThreadIds.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(gpuDispatchPriority);
            return t;
        });
        this.writebackBufferPool = new CompactSectionWritebackBufferPool();
        this.orePlacementEngine = new GpuOrePlacementEngine(this.kernelCache, this.deviceIndex, this.compilerExecutor);
        this.lightEngine = new GpuLightEngine(this.deviceIndex, this.kernelCache);
        this.lightEngine.warmCompileAsync();
        if (sharedCpuDelegate != null) {
            this.hybridCpuDelegate = sharedCpuDelegate;
            this.ownsHybridCpuDelegate = false;
        } else {
            final NativeCpuTerrainAccelerator created = createSharedNativeCpuDelegate(this.kernelCache.cacheDir());
            this.hybridCpuDelegate = created;
            this.ownsHybridCpuDelegate = created != null;
        }
        if (this.hybridCpuDelegate != null) {
            if (sharedSpilloverExecutor != null) {
                this.nativeCpuSpilloverExecutor = sharedSpilloverExecutor;
                this.ownsNativeCpuSpilloverExecutor = false;
                this.nativeCpuSpilloverThreadCount = sharedSpilloverThreadCount > 0
                    ? sharedSpilloverThreadCount
                    : resolveTier1SpilloverThreadCount(cfg);
            } else {
                final int spilloverThreads = resolveTier1SpilloverThreadCount(cfg);
                this.nativeCpuSpilloverExecutor = createSharedTier1SpilloverExecutor(
                    "goldleaf-tier1-spillover" + gpuTag,
                    spilloverThreads
                );
                this.ownsNativeCpuSpilloverExecutor = true;
                this.nativeCpuSpilloverThreadCount = spilloverThreads;
            }
        } else {
            this.nativeCpuSpilloverExecutor = null;
            this.ownsNativeCpuSpilloverExecutor = false;
            this.nativeCpuSpilloverThreadCount = 0;
        }
        final boolean unifiedIgpu = GoldLeafOpenClBridge.isInitializedAndAvailable()
            && GoldLeafOpenClBridge.deviceIsUnifiedMemory(this.deviceIndex);
        final int configuredWaveMax = cfg != null && cfg.worldgen != null
            ? Math.max(1, Math.min(64, cfg.worldgen.waveMaxSize))
            : WorldgenWaveCoalescer.DEFAULT_MAX_WAVE_SIZE;
        final int waveMax = unifiedIgpu
            ? Math.min(configuredWaveMax, Math.max(4, cfg != null && cfg.worldgen != null ? cfg.worldgen.igpuMinWaveSize * 4 : 8))
            : configuredWaveMax;
        final long configuredDeadlineNs = cfg != null && cfg.worldgen != null
            ? TimeUnit.MILLISECONDS.toNanos(Math.max(1, Math.min(10, cfg.worldgen.waveFlushDeadlineMs)))
            : WorldgenWaveCoalescer.DEFAULT_FLUSH_DEADLINE_NANOS;
        final long deadlineNs = unifiedIgpu
            ? Math.min(configuredDeadlineNs, TimeUnit.MILLISECONDS.toNanos(1L))
            : configuredDeadlineNs;
        this.terrainWaveCoalescer = new WorldgenWaveCoalescer<>(
            waveMax,
            deadlineNs,
            (key, batch) -> this.dispatchPreparedTerrainWaveBatchAsync(batch),
            this.waveDispatchExecutor
        );
        this.biomeWaveCoalescer = new WorldgenWaveCoalescer<>(
            waveMax,
            deadlineNs,
            (key, batch) -> this.dispatchBiomeWaveBatchAsync(batch),
            this.biomeDispatchExecutor
        );
        this.fusedPrimeWaveCoalescer = new WorldgenWaveCoalescer<>(
            waveMax,
            deadlineNs,
            (key, batch) -> this.dispatchFusedPrimeWaveBatchAsync(batch),
            this.waveDispatchExecutor
        );
    }

    CompactSectionWritebackBufferPool writebackBufferPool() {
        return this.writebackBufferPool;
    }

    ExecutorService hostApplyExecutor() {
        return this.hostApplyExecutor;
    }

    @Nullable ExecutorService nativeCpuSpilloverExecutor() {
        return this.nativeCpuSpilloverExecutor;
    }

    public ExecutorService terrainContinuationExecutor() {
        return this.terrainContinuationExecutor;
    }

    public GpuOrePlacementEngine orePlacementEngine() {
        return this.orePlacementEngine;
    }

    public GpuLightEngine lightEngine() {
        return this.lightEngine;
    }

    @Override
    public io.papermc.paper.spi.PaperWorldgenSpi.@Nullable PrecomputedChunkLight tryComputeChunkLight(
        final ChunkAccess chunk,
        final Boolean[] emptySections,
        final boolean hasSkyLight
    ) {
        if (this.vramLightStageActive) {
            return null;
        }
        return this.lightEngine.computeChunkLight(chunk, emptySections, hasSkyLight);
    }

    @Override
    public @Nullable CompletableFuture<io.papermc.paper.spi.PaperWorldgenSpi.@Nullable PrecomputedChunkLight> tryComputeChunkLightAsync(
        final ChunkAccess chunk,
        final Boolean[] emptySections,
        final boolean hasSkyLight
    ) {
        if (this.vramLightStageActive) {
            return null;
        }
        return this.lightEngine.submitChunkLightAsync(chunk, emptySections, hasSkyLight, this.hostApplyExecutor);
    }

    private final LongAdder vramLightAttachedChunks = new LongAdder();
    private volatile boolean vramLightStageActive;

    public OpenClKernelCache kernelCache() {
        return this.kernelCache;
    }

    public boolean isGpuReady() {
        return !this.closed.get() && GoldLeafOpenClBridge.isAvailable() && this.deviceIndex < GoldLeafOpenClBridge.deviceCount();
    }

    static boolean isGpuSurfaceActive(final ParityMode mode, final @Nullable GoldLeafConfig cfg) {
        return cfg != null && cfg.worldgen != null && cfg.worldgen.gpuSurfaceEnabled;
    }

    void markSurfaceApplied(final ChunkAccess chunk) {
        if (chunk != null) {
            this.surfaceAppliedChunks.add(chunk);
        }
    }

    @Override
    public boolean isSurfaceAlreadyApplied(final @Nullable ChunkAccess chunk) {
        if (chunk == null) {
            return false;
        }
        return this.surfaceAppliedChunks.remove(chunk)
            || (this.hybridCpuDelegate != null && this.hybridCpuDelegate.isSurfaceAlreadyApplied(chunk));
    }

    void markCarverApplied(final ChunkAccess chunk) {
        if (chunk != null) {
            this.carverAppliedChunks.add(chunk);
        }
    }

    @Override
    public boolean isCarverAlreadyApplied(final ChunkAccess chunk) {
        return chunk != null && this.carverAppliedChunks.remove(chunk);
    }

    /**
     * Primary GoldLeaf frontend ({@code goldleaf-ADR-017}): directly lowers an MC {@code 26.3}
     * {@link DensityFunction} AST into a {@link OpenClBackendEmitter.DensityVolumeProgram} without
     * ASM bytecode scanning. Returns {@code null} (fail-closed) when the tree contains an
     * unsupported custom node.
     */
    public OpenClBackendEmitter.@Nullable DensityVolumeProgram lowerDensityFunctionProgram(
        final DensityFunction root,
        final DensityFunction.@Nullable CompileContext compileContext,
        final String moduleName,
        final ParityMode parityMode,
        final boolean assumeAlignedCoarseGrid
    ) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(parityMode, "parityMode");
        final DensityFunctionIrLowerer.LoweringResult lowered = DensityFunctionIrLowerer.lower(
            root,
            compileContext,
            moduleName,
            assumeAlignedCoarseGrid
        );
        if (!lowered.isSupported() || lowered.module() == null) {
            LOGGER.debug("[GoldLeaf-OpenCL] DensityFunction '{}' fell back to CPU: {}", moduleName, lowered.unsupportedReason());
            return null;
        }
        return optimizeAndEmit(lowered.module(), parityMode);
    }

    /**
     * Lowers 6 climate {@link DensityFunction}s ({@code temperature, vegetation, continents,
     * erosion, depth, ridges}) into a single fused 6-channel {@code eval_biome_climate6_batch}
     * OpenCL program with shared noise LUT deduplication.
     */
    public OpenClBackendEmitter.@Nullable DensityVolumeProgram lowerFusedBiomeClimateProgram(
        final List<DensityFunction> climate6,
        final DensityFunction.@Nullable CompileContext compileContext,
        final String baseModuleName,
        final ParityMode parityMode
    ) {
        Objects.requireNonNull(climate6, "climate6");
        Objects.requireNonNull(baseModuleName, "baseModuleName");
        Objects.requireNonNull(parityMode, "parityMode");
        if (climate6.size() != 6) {
            throw new IllegalArgumentException("Expected 6 climate functions, got " + climate6.size());
        }
        final String[] names = {"temp", "veg", "cont", "eros", "depth", "ridges"};
        final ConceptBackendEmitter.GpuExactArithmeticMode arithmeticMode = selectArithmeticMode(parityMode);
        final ConceptBackendEmitter.EmitOptions emitOptions = ConceptBackendEmitter.EmitOptions.of(
            arithmeticMode,
            ConceptBackendEmitter.BatchLayout.DENSITY_VOLUME_BATCH_F32
        );
        final DensityFunctionIrLowerer.LoweringResult lowered = DensityFunctionIrLowerer.lowerSharedBiomeClimate6(
            climate6,
            compileContext,
            baseModuleName + "shared6",
            true
        );
        if (!lowered.isSupported() || lowered.module() == null) {
            LOGGER.debug("[GoldLeaf-OpenCL] Shared 6-channel climate '{}' not GPU-lowerable: {}", baseModuleName, lowered.unsupportedReason());
            return null;
        }
        // Keep gl_perlin_3d non-inlined so multi-noise datapacks share one Perlin helper across all 6 channels.
        final ConceptOptimizerPass.OptimizationConfig nonInlineOpt =
            new ConceptOptimizerPass.OptimizationConfig(false, true, true, false, true);
        final BytecodeConceptIr.ConceptModule optimized = ConceptOptimizerPass.optimize(lowered.module(), nonInlineOpt);
        return this.openClEmitter.emitFusedBiomeClimate6SharedModule(optimized, emitOptions);
    }

    /**
     * Executes a compiled fused 6-channel {@code eval_biome_climate6_batch} kernel on GPU in one
     * dispatch and one interleaved {@code float[batchCount * volumeSize * 6]} readback.
     */
    public DispatchStats executeBiomeClimate6Batch(
        final CompiledDensityKernel kernel,
        final int[] originsXyz4,
        final int batchCount,
        final int sizeX,
        final int sizeY,
        final int sizeZ,
        final int stepX,
        final int stepY,
        final int stepZ,
        final float[] outInterleaved6
    ) {
        Objects.requireNonNull(kernel, "kernel");
        final GoldLeafOpenClBridge.CompiledKernel gpuKernel = kernel.gpuKernel();
        if (gpuKernel == null || gpuKernel.isClosed()) {
            throw new IllegalStateException("GPU kernel is unavailable for digest " + kernel.program().kernelDigestSha256());
        }
        final long[] timings = new long[2];
        final int err = gpuKernel.dispatchBiomeClimate6Batch(
            originsXyz4,
            batchCount,
            sizeX,
            sizeY,
            sizeZ,
            stepX,
            stepY,
            stepZ,
            outInterleaved6,
            timings
        );
        if (err != 0) {
            throw new IllegalStateException(
                "OpenCL dispatchBiomeClimate6Batch failed (err=" + err + ", kernel=" + kernel.program().kernelName() + ")"
            );
        }
        return new DispatchStats(timings[0], timings[1]);
    }

    /**
     * Lowers an MC {@code 26.3} {@link DensityFunction} AST into a fused
     * {@code fill_section_palette_batch_u2} OpenCL program that computes density, classifies each
     * voxel into 2-bit palette codes, packs {@code (ly << 8) | (lz << 4) | lx} words
     * ({@code 1,024 B/section}), and reduces per-section uniformity/count headers
     * ({@code 8 B/section}) directly on GPU ({@code goldleaf-ADR-017}).
     */
    public OpenClBackendEmitter.@Nullable DensityVolumeProgram lowerSectionPaletteFillProgram(
        final DensityFunction root,
        final DensityFunction.@Nullable CompileContext compileContext,
        final String moduleName,
        final ParityMode parityMode,
        final boolean assumeAlignedCoarseGrid
    ) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(parityMode, "parityMode");
        final DensityFunctionIrLowerer.SplitLoweringResult lowered = DensityFunctionIrLowerer.lowerSplitForSectionFill(
            root,
            compileContext,
            moduleName
        );
        if (!lowered.isSupported() || lowered.module() == null) {
            LOGGER.debug("[GoldLeaf-OpenCL] DensityFunction '{}' fell back to CPU (section-fill): {}", moduleName, lowered.unsupportedReason());
            return null;
        }
        return optimizeAndEmitSectionFill(lowered.module(), lowered.coarseSpec(), parityMode);
    }

    /**
     * Optional secondary frontend: lifts a static 3D density method from {@code ownerClass} bytecode
     * into a {@link OpenClBackendEmitter.DensityVolumeProgram} without requiring a GPU device.
     */
    public OpenClBackendEmitter.DensityVolumeProgram liftStaticMethodProgram(
        final Class<?> ownerClass,
        final String methodName,
        final ParityMode parityMode
    ) throws IOException {
        Objects.requireNonNull(ownerClass, "ownerClass");
        Objects.requireNonNull(methodName, "methodName");
        Objects.requireNonNull(parityMode, "parityMode");
        final List<byte[]> classBytes = WorldgenKernelSwapper.pullClassBytes(ownerClass);
        final BytecodeConceptIr.ConceptModule lifted = BytecodeSsaLifter.liftModule(
            classBytes,
            ownerClass.getName(),
            methodName
        );
        return optimizeAndEmit(lifted, parityMode);
    }

    /**
     * Lifts a live stateful Java density/noise object graph (e.g. a {@code DensityFunction} or
     * custom datapack router instance) via {@link BytecodeSsaLifter#liftInstanceGraph} into a
     * {@link OpenClBackendEmitter.DensityVolumeProgram}.
     */
    public OpenClBackendEmitter.DensityVolumeProgram liftLiveInstanceProgram(
        final Object rootInstance,
        final String entryMethodName,
        final String entryDescriptor,
        final ParityMode parityMode
    ) {
        Objects.requireNonNull(rootInstance, "rootInstance");
        Objects.requireNonNull(entryMethodName, "entryMethodName");
        Objects.requireNonNull(entryDescriptor, "entryDescriptor");
        Objects.requireNonNull(parityMode, "parityMode");
        final BytecodeConceptIr.ConceptModule lifted = BytecodeSsaLifter.liftInstanceGraph(
            rootInstance,
            entryMethodName,
            entryDescriptor
        );
        return optimizeAndEmit(lifted, parityMode);
    }

    /**
     * Compiles (or loads from JAR/disk cache) a lifted {@link OpenClBackendEmitter.DensityVolumeProgram}
     * asynchronously on the dedicated compiler worker pool ({@code [DSN-3]} / {@code S-005}).
     */
    public CompletableFuture<CompiledDensityKernel> compileProgramAsync(
        final OpenClBackendEmitter.DensityVolumeProgram program,
        final ParityMode parityMode
    ) {
        Objects.requireNonNull(program, "program");
        Objects.requireNonNull(parityMode, "parityMode");
        if (this.closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("IrOpenClTerrainAccelerator is closed"));
        }
        final String compileKey = program.kernelDigestSha256() + ":" + parityMode.name();
        return this.inFlightCompiles.computeIfAbsent(compileKey, ignored ->
            CompletableFuture.supplyAsync(() -> compileProgramBlocking(program, parityMode), this.compilerExecutor)
        );
    }

    /**
     * Compiles (or loads from cache) a lifted program on the calling worker thread. Intended for
     * background worker threads and direct unit tests (never call from region tick threads).
     */
    public CompiledDensityKernel compileProgramBlocking(
        final OpenClBackendEmitter.DensityVolumeProgram program,
        final ParityMode parityMode
    ) {
        Objects.requireNonNull(program, "program");
        Objects.requireNonNull(parityMode, "parityMode");
        if (!isGpuReady()) {
            return new CompiledDensityKernel(program, parityMode, null);
        }
        final String buildOpts = parityMode == ParityMode.FAST
            ? DEFAULT_BUILD_OPTS_FP32
            : DEFAULT_BUILD_OPTS_STRICT;
        final GoldLeafOpenClBridge.CompiledKernel gpuKernel = this.kernelCache.getOrCompile(
            this.deviceIndex,
            program,
            buildOpts
        );
        return new CompiledDensityKernel(program, parityMode, gpuKernel);
    }

    /**
     * Executes a compiled {@code DensityVolume} kernel on GPU for {@code batchCount} volumes laid
     * out in MC {@code 26.3} {@code (lx + lz * sizeX) * sizeY + ly} order.
     */
    public DispatchStats executeDensityVolumeBatch(
        final CompiledDensityKernel kernel,
        final int[] originsXyz4,
        final int batchCount,
        final int sizeX,
        final int sizeY,
        final int sizeZ,
        final int stepX,
        final int stepY,
        final int stepZ,
        final float[] outValues
    ) {
        Objects.requireNonNull(kernel, "kernel");
        final GoldLeafOpenClBridge.CompiledKernel gpuKernel = kernel.gpuKernel();
        if (gpuKernel == null || gpuKernel.isClosed()) {
            throw new IllegalStateException("GPU kernel is unavailable for digest " + kernel.program().kernelDigestSha256());
        }
        final long[] timings = new long[2];
        final int err = gpuKernel.dispatchDensityVolumeBatch(
            originsXyz4,
            batchCount,
            sizeX,
            sizeY,
            sizeZ,
            stepX,
            stepY,
            stepZ,
            outValues,
            timings
        );
        if (err != 0) {
            throw new IllegalStateException(
                "OpenCL dispatchDensityVolumeBatch failed (err=" + err + ", kernel=" + kernel.program().kernelName() + ")"
            );
        }
        return new DispatchStats(timings[0], timings[1]);
    }

    /**
     * Executes a compiled {@code fill_section_palette_batch_u2} kernel on GPU for
     * {@code batchCount} chunks of {@code sectionCount} {@code 16x16x16} sections, writing packed
     * 2-bit palette words and per-section metadata directly into the reusable off-heap
     * {@link CompactSectionWritebackBuffer}.
     */
    public DispatchStats executeSectionPaletteFillBatch(
        final CompiledDensityKernel kernel,
        final int[] originsXyz4,
        final int batchCount,
        final int sectionCount,
        final int seaLevel,
        final int deepFluidY,
        final CompactSectionWritebackBuffer outBuffer
    ) {
        Objects.requireNonNull(kernel, "kernel");
        Objects.requireNonNull(outBuffer, "outBuffer");
        final GoldLeafOpenClBridge.CompiledKernel gpuKernel = kernel.gpuKernel();
        if (gpuKernel == null || gpuKernel.isClosed()) {
            throw new IllegalStateException("GPU kernel is unavailable for digest " + kernel.program().kernelDigestSha256());
        }
        outBuffer.ensureCapacity(batchCount, sectionCount);
        final long[] timings = new long[2];
        final int err = gpuKernel.dispatchSectionPaletteFillBatch(
            originsXyz4,
            batchCount,
            sectionCount,
            seaLevel,
            deepFluidY,
            outBuffer.wordsDirectBuffer(),
            outBuffer.metaDirectBuffer(),
            timings
        );
        if (err != 0) {
            throw new IllegalStateException(
                "OpenCL dispatchSectionPaletteFillBatch failed (err=" + err + ", kernel=" + kernel.program().kernelName() + ")"
            );
        }
        return new DispatchStats(timings[0], timings[1]);
    }

    /**
     * Lowers an MC {@code 26.3} {@link DensityFunction} AST into a fused 4-bit
     * {@code fill_surface_palette_batch_u4} OpenCL program combining density evaluation and
     * column-parallel surface stratification ({@code goldleaf-ADR-017}).
     */
    public OpenClBackendEmitter.@Nullable DensityVolumeProgram lowerFusedSurfaceFillProgram(
        final DensityFunction root,
        final DensityFunction.@Nullable CompileContext compileContext,
        final String moduleName,
        final ParityMode parityMode
    ) {
        final DensityFunctionIrLowerer.SplitLoweringResult split = DensityFunctionIrLowerer.lowerSplitForSectionFill(
            root,
            compileContext,
            moduleName
        );
        if (!split.isSupported() || split.module() == null) {
            LOGGER.debug("[GoldLeaf-OpenCL] DensityFunction '{}' fell back to CPU (surface-fill): {}", moduleName, split.unsupportedReason());
            return null;
        }
        final OpenClBackendEmitter.DensityVolumeProgram densityProg = optimizeAndEmitSectionFill(
            split.module(),
            split.coarseSpec(),
            parityMode
        );
        final String fusedSource = CompactSurfaceWritebackApplier.buildFusedSurfaceKernelSource(
            densityProg,
            split.coarseSpec()
        );
        final String digestTag = split.coarseSpec() != null ? ":surface4bit:coarse" : ":surface4bit:dense";
        final String digest = sha256Hex(densityProg.kernelDigestSha256() + digestTag);
        return new OpenClBackendEmitter.DensityVolumeProgram(
            CompactSurfaceWritebackApplier.SURFACE_KERNEL_NAME,
            fusedSource,
            digest,
            densityProg.spilledLutWords(),
            densityProg.usedConstantBytes(),
            densityProg.spilledLutCount(),
            densityProg.deduplicatedLutCount()
        );
    }

    /**
     * Executes a compiled fused 4-bit {@code fill_surface_palette_batch_u4} kernel on GPU using
     * the 2-slot native DMA ring, writing directly into {@code outBuffer}.
     */
    public DispatchStats executeSurfaceSectionFill4BitBatch(
        final CompiledDensityKernel kernel,
        final int[] originsXyz4,
        final int batchCount,
        final int sectionCount,
        final int seaLevel,
        final int deepFluidY,
        final int minBlockY,
        final CompactSurfaceWritebackBuffer outBuffer
    ) {
        Objects.requireNonNull(kernel, "kernel");
        Objects.requireNonNull(outBuffer, "outBuffer");
        final GoldLeafOpenClBridge.CompiledKernel gpuKernel = kernel.gpuKernel();
        if (gpuKernel == null || gpuKernel.isClosed()) {
            throw new IllegalStateException("GPU kernel is unavailable for digest " + kernel.program().kernelDigestSha256());
        }
        outBuffer.ensureCapacity(batchCount, sectionCount);
        final long[] timings = new long[2];
        final int err = gpuKernel.dispatchSurfaceSectionFill4BitBatch(
            originsXyz4,
            batchCount,
            sectionCount,
            seaLevel,
            deepFluidY,
            minBlockY,
            outBuffer.wordsDirectBuffer(),
            outBuffer.metaDirectBuffer(),
            timings
        );
        if (err != 0) {
            throw new IllegalStateException(
                "OpenCL dispatchSurfaceSectionFill4BitBatch failed (err=" + err + ", kernel=" + kernel.program().kernelName() + ")"
            );
        }
        return new DispatchStats(timings[0], timings[1]);
    }

    private static String sha256Hex(final String input) {
        try {
            final java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            final byte[] digest = md.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder(digest.length * 2);
            for (final byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (final java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * End-to-end zero-translation GPU terrain wave: dispatches {@code fill_section_palette_batch_u2}
     * into the caller-owned off-heap {@code scratchBuffer}, converts each chunk directly into a
     * spec-compliant {@code LCA-ICD-3.0} ({@code mode 10} FlatBitPack) {@code RawChunkFrameSnapshot}
     * via {@link CompactLcaChunkFrameBuilder}, and installs it directly into {@code residencyCache}
     * without hydrating {@code LevelChunkSection} or {@code PalettedContainer}
     * ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-017}).
     */
    public LcaWaveDispatchResult executeSectionPaletteFillToLcaCache(
        final CompiledDensityKernel kernel,
        final int[] originsXyz4,
        final long[] chunkKeys,
        final int batchCount,
        final int minSectionY,
        final int sectionCount,
        final int seaLevel,
        final int deepFluidY,
        final int dataVersion,
        final int[] runtimeStateIds4,
        final boolean computeHeightmaps,
        final CompactSectionWritebackBuffer scratchBuffer,
        final LcaChunkResidencyCache residencyCache
    ) {
        Objects.requireNonNull(chunkKeys, "chunkKeys");
        Objects.requireNonNull(residencyCache, "residencyCache");
        if (chunkKeys.length < batchCount) {
            throw new IllegalArgumentException("chunkKeys.length (" + chunkKeys.length + ") < batchCount (" + batchCount + ")");
        }
        final DispatchStats dispatchStats = executeSectionPaletteFillBatch(
            kernel,
            originsXyz4,
            batchCount,
            sectionCount,
            seaLevel,
            deepFluidY,
            scratchBuffer
        );
        final CompactLcaChunkFrameBuilder.BuildResult[] results = new CompactLcaChunkFrameBuilder.BuildResult[batchCount];
        long totalLcaBytes = 0L;
        for (int b = 0; b < batchCount; b++) {
            final int chunkX = originsXyz4[b * 4] >> 4;
            final int chunkZ = originsXyz4[b * 4 + 2] >> 4;
            final CompactLcaChunkFrameBuilder.BuildResult built = CompactLcaChunkFrameBuilder.buildChunkFrame(
                scratchBuffer,
                b,
                chunkX,
                chunkZ,
                minSectionY,
                sectionCount,
                dataVersion,
                runtimeStateIds4,
                computeHeightmaps
            );
            residencyCache.installBaseFrame(chunkKeys[b], built.snapshot());
            results[b] = built;
            totalLcaBytes += built.frameByteLength();
        }
        return new LcaWaveDispatchResult(dispatchStats, results, totalLcaBytes);
    }

    @Override
    public void primeFreshChunkBiomes(
        final ServerLevel level,
        final ChunkGenerator generator,
        final net.minecraft.world.level.@Nullable StructureManager structureManager,
        final ChunkAccess chunk
    ) {
        if (this.closed.get() || !isGpuReady() || level == null || generator == null || chunk == null) {
            return;
        }
        // Pause speculative GPU fused-terrain priming under JVM heap pressure so primed payloads
        // do not accumulate ahead of CPU FEATURES (on-demand submitTerrainAsync still runs normally).
        if (dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure.isHeapAboveSoftRatio()) {
            return;
        }
        try {
            if (generator instanceof NoiseBasedChunkGenerator nbGenerator
                && nbGenerator.getBiomeSource() instanceof MultiNoiseBiomeSource
                && !chunk.isUpgrading()) {
                final ChunkPos pos = chunk.getPos();
                final int minY = chunk.getMinY();
                final int height = chunk.getHeight();
                if (!SharedConstants.debugVoidTerrain(pos) && height > 0 && (height & 15) == 0) {
                    final ParityMode mode = parityMode();
                    if (!isGpuSurfaceActive(mode, GoldLeafConfig.get())) {
                        final NoiseGeneratorSettings settings = nbGenerator.generatorSettings().value();
                        final net.minecraft.world.level.levelgen.NoiseSettings clampedNs =
                            settings.noiseSettings().clampToHeightAccessor(chunk);
                        if (clampedNs.minY() == minY && clampedNs.height() == height) {
                            final RandomState randomState = level.getChunkSource().randomState();
                            final String dimId = level.dimension().identifier().toString();
                            final String vanillaKey = dimId + ":" + randomState.seed()
                                + ":" + System.identityHashCode(settings)
                                + ":" + settings.hashCode()
                                + ":" + mode.name() + ":vanilla_surface_u8_2pass";
                            final CompletableFuture<@Nullable CompiledVanillaSurfaceKernel> kernelFut =
                                this.routerVanillaSurfaceKernels.get(vanillaKey);
                            final CompiledVanillaSurfaceKernel compiled =
                                (kernelFut != null && kernelFut.isDone() && !kernelFut.isCompletedExceptionally())
                                    ? kernelFut.getNow(null)
                                    : null;
                            if (compiled != null
                                && compiled.hasLiveVramStageProgram()
                                && compiled.vramStageProgram().hasBiomesHalo()
                                && compiled.hasLiveBiomeHaloStage()
                                && (!compiled.hasLiveCarverKernel() || compiled.hasLiveCarverMaskKernel())) {
                                final PrimedBiomeKey primeKey = new PrimedBiomeKey(dimId, chunk.coordinateKey);
                                if (this.primedBiomeCache.containsKey(primeKey) || this.primedTerrainCache.containsKey(primeKey)) {
                                    return;
                                }
                                // Build exact Beardifier directly from chunk.getAllReferences() + STRUCTURE_STARTS
                                // (avoiding WorldGenRegion's STRUCTURE_REFERENCES self-lookup guard before status promotion).
                                final Beardifier beardifier = buildBeardifierFromChunkReferences(structureManager, chunk);
                                if (beardifier == null) {
                                    primeFreshChunkBiomes(level, chunk);
                                    return;
                                }
                                final int minX = pos.getMinBlockX();
                                final int minZ = pos.getMinBlockZ();
                                final long seedSalt = randomState.seed() * 0x9E3779B97F4A7C15L;
                                final var prelimSampler = randomState.getSampler(settings.noiseRouter().chunkSurfaceLevel());
                                final float p00 = getOrSamplePrelimCorner(prelimSampler, seedSalt, minX, minZ);
                                final float p10 = getOrSamplePrelimCorner(prelimSampler, seedSalt, minX + 16, minZ);
                                final float p01 = getOrSamplePrelimCorner(prelimSampler, seedSalt, minX, minZ + 16);
                                final float p11 = getOrSamplePrelimCorner(prelimSampler, seedSalt, minX + 16, minZ + 16);
                                final CompletableFuture<@Nullable PrimedBiomePayload> biomeFuture = new CompletableFuture<>();
                                final CompletableFuture<@Nullable PrimedFusedTerrainEntry> terrainFuture = new CompletableFuture<>();
                                if (!this.primedBiomeCache.putIfAbsent(primeKey, biomeFuture)) {
                                    return;
                                }
                                if (!this.primedTerrainCache.putIfAbsent(primeKey, terrainFuture)) {
                                    this.primedBiomeCache.remove(primeKey);
                                    biomeFuture.complete(null);
                                    return;
                                }
                                final FusedPrimeRequest req = new FusedPrimeRequest(
                                    level,
                                    nbGenerator,
                                    settings,
                                    randomState,
                                    pos,
                                    minY,
                                    height,
                                    beardifier,
                                    p00,
                                    p10,
                                    p01,
                                    p11,
                                    compiled,
                                    biomeFuture,
                                    terrainFuture
                                );
                                final WorldgenWaveCoalescer.WaveKey waveKey = new WorldgenWaveCoalescer.WaveKey(
                                    dimId + "#fused",
                                    System.identityHashCode(settings)
                                );
                                final CompletableFuture<Boolean> submitFut = this.fusedPrimeWaveCoalescer.submit(waveKey, req);
                                submitFut.whenComplete((ok, err) -> {
                                    if (err != null || !Boolean.TRUE.equals(ok)) {
                                        biomeFuture.complete(null);
                                        terrainFuture.complete(null);
                                    }
                                });
                                this.biomePrimedSubmitted.increment();
                                this.fusedPrimeSubmitted.increment();
                                return;
                            }
                        }
                    }
                }
            }
        } catch (final Throwable ex) {
            if (ex instanceof Error err) {
                throw err;
            }
            LOGGER.warn("[GoldLeaf-OpenCL S-004] Failed fused BIOMES+TERRAIN GPU prime for fresh chunk {}; falling back to biome-only prime", chunk.getPos(), ex);
        }
        primeFreshChunkBiomes(level, chunk);
    }

    private static @Nullable Beardifier buildBeardifierFromChunkReferences(
        final net.minecraft.world.level.@Nullable StructureManager structureManager,
        final ChunkAccess chunk
    ) {
        final var allRefs = chunk.getAllReferences();
        if (allRefs.isEmpty()) {
            return Beardifier.EMPTY;
        }
        List<net.minecraft.world.level.levelgen.structure.StructureStart> structureStarts = null;
        for (final var refEntry : allRefs.entrySet()) {
            final var refs = refEntry.getValue();
            if (refs.isEmpty()) {
                continue;
            }
            final var structure = refEntry.getKey();
            if (structure.terrainAdaptation() == net.minecraft.world.level.levelgen.structure.TerrainAdjustment.NONE) {
                continue;
            }
            if (structureManager == null) {
                return null;
            }
            if (structureStarts == null) {
                structureStarts = new ArrayList<>();
            }
            structureManager.fillStartsForStructure(structure, refs, structureStarts::add);
        }
        if (structureStarts == null || structureStarts.isEmpty()) {
            return Beardifier.EMPTY;
        }
        final ChunkPos chunkPos = chunk.getPos();
        final int chunkStartBlockX = chunkPos.getMinBlockX();
        final int chunkStartBlockZ = chunkPos.getMinBlockZ();
        final List<Beardifier.Rigid> rigids = new ArrayList<>();
        final List<net.minecraft.world.level.levelgen.structure.pools.JigsawJunction> junctions = new ArrayList<>();
        net.minecraft.world.level.levelgen.structure.BoundingBox anyPieceBoundingBox = null;
        for (final var start : structureStarts) {
            final var terrainAdjustment = start.getStructure().terrainAdaptation();
            for (final var piece : start.getPieces()) {
                if (piece.isCloseToChunk(chunkPos, Beardifier.BEARD_KERNEL_RADIUS)) {
                    if (piece instanceof net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece poolPiece) {
                        if (poolPiece.getElement().getProjection()
                            == net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool.Projection.RIGID) {
                            rigids.add(new Beardifier.Rigid(
                                poolPiece.getBoundingBox(),
                                terrainAdjustment,
                                poolPiece.getGroundLevelDelta()
                            ));
                            anyPieceBoundingBox = anyPieceBoundingBox == null
                                ? piece.getBoundingBox()
                                : net.minecraft.world.level.levelgen.structure.BoundingBox.encapsulating(anyPieceBoundingBox, piece.getBoundingBox());
                        }
                        for (final var junction : poolPiece.getJunctions()) {
                            final int jx = junction.getSourceX();
                            final int jz = junction.getSourceZ();
                            if (jx > chunkStartBlockX - Beardifier.BEARD_KERNEL_RADIUS
                                && jz > chunkStartBlockZ - Beardifier.BEARD_KERNEL_RADIUS
                                && jx < chunkStartBlockX + 15 + Beardifier.BEARD_KERNEL_RADIUS
                                && jz < chunkStartBlockZ + 15 + Beardifier.BEARD_KERNEL_RADIUS) {
                                junctions.add(junction);
                                final var jBox = new net.minecraft.world.level.levelgen.structure.BoundingBox(
                                    new net.minecraft.core.BlockPos(jx, junction.getSourceGroundY(), jz)
                                );
                                anyPieceBoundingBox = anyPieceBoundingBox == null
                                    ? jBox
                                    : net.minecraft.world.level.levelgen.structure.BoundingBox.encapsulating(anyPieceBoundingBox, jBox);
                            }
                        }
                    } else {
                        rigids.add(new Beardifier.Rigid(piece.getBoundingBox(), terrainAdjustment, 0));
                        anyPieceBoundingBox = anyPieceBoundingBox == null
                            ? piece.getBoundingBox()
                            : net.minecraft.world.level.levelgen.structure.BoundingBox.encapsulating(anyPieceBoundingBox, piece.getBoundingBox());
                    }
                }
            }
        }
        if (anyPieceBoundingBox == null) {
            return Beardifier.EMPTY;
        }
        return new Beardifier(List.copyOf(rigids), List.copyOf(junctions), anyPieceBoundingBox.inflatedBy(24));
    }

    @Override
    public void primeFreshChunkBiomes(final ServerLevel level, final ChunkAccess chunk) {
        if (this.closed.get() || !isGpuReady() || level == null || chunk == null) {
            return;
        }
        if (dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure.isHeapAboveSoftRatio()) {
            return;
        }
        try {
            final ChunkGenerator generator = level.getChunkSource().getGenerator();
            if (!(generator instanceof NoiseBasedChunkGenerator nbGenerator)) {
                return;
            }
            if (!(nbGenerator.getBiomeSource() instanceof MultiNoiseBiomeSource)) {
                return;
            }
            final ChunkPos pos = chunk.getPos();
            if (SharedConstants.debugVoidTerrain(pos)) {
                return;
            }
            final int height = chunk.getHeight();
            if (height <= 0 || (height & 3) != 0) {
                return;
            }
            final String dimId = level.dimension().identifier().toString();
            final PrimedBiomeKey primeKey = new PrimedBiomeKey(dimId, chunk.coordinateKey);
            if (this.primedBiomeCache.containsKey(primeKey)) {
                return;
            }
            final BiomeCoordRequest req = new BiomeCoordRequest(
                level,
                nbGenerator,
                level.getChunkSource().randomState(),
                pos,
                chunk.getMinY(),
                height
            );
            final WorldgenWaveCoalescer.WaveKey waveKey = new WorldgenWaveCoalescer.WaveKey(
                dimId + "#biomes",
                System.identityHashCode(nbGenerator.generatorSettings().value().noiseRouter())
            );
            final CompletableFuture<@Nullable PrimedBiomePayload> future = this.biomeWaveCoalescer.submit(waveKey, req);
            if (this.primedBiomeCache.putIfAbsent(primeKey, future)) {
                this.biomePrimedSubmitted.increment();
            }
        } catch (final Throwable ex) {
            if (ex instanceof Error err) {
                throw err;
            }
            LOGGER.warn("[GoldLeaf-OpenCL S-004] Failed to prime GPU biomes for fresh chunk {}", chunk.getPos(), ex);
        }
    }

    long biomePrimedSubmitted() {
        return this.biomePrimedSubmitted.sum();
    }

    long biomePrimedHitsReady() {
        return this.biomePrimedHitsReady.sum();
    }

    long biomePrimedHitsInFlight() {
        return this.biomePrimedHitsInFlight.sum();
    }

    long biomePrimedEvicted() {
        return this.primedBiomeCache.evictedCount();
    }

    @Override
    public CompletableFuture<Boolean> submitBiomeAsync(final WorldGenContext context, final BiomeTask task) {
        return withNativeCpuBiomeFallback(context, task, submitBiomeAsyncGpuOnly(context, task));
    }

    private CompletableFuture<Boolean> submitBiomeAsyncGpuOnly(final WorldGenContext context, final BiomeTask task) {
        if (!isGpuReady() || !isEligibleForGpuBiomes(task)) {
            this.cpuFallbackChunks.increment();
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        final NoiseBasedChunkGenerator nbGenerator = (NoiseBasedChunkGenerator) task.generator();
        final String dimId = task.level().dimension().identifier().toString();
        final PrimedBiomeKey primeKey = new PrimedBiomeKey(dimId, task.chunk().coordinateKey);
        final CompletableFuture<@Nullable PrimedBiomePayload> primed = this.primedBiomeCache.remove(primeKey);
        if (primed != null) {
            if (primed.isDone()) {
                this.biomePrimedHitsReady.increment();
                final PrimedBiomePayload payload;
                try {
                    payload = primed.getNow(null);
                } catch (final Throwable ex) {
                    if (ex instanceof Error err) {
                        throw err;
                    }
                    LOGGER.warn("[GoldLeaf-OpenCL S-004] Primed GPU biome future failed for chunk {}; falling back to CPU", task.chunk().getPos(), ex);
                    this.cpuFallbackChunks.increment();
                    return CompletableFuture.completedFuture(Boolean.FALSE);
                }
                return CompletableFuture.completedFuture(applyPrimedBiomePayload(task.chunk(), payload));
            }
            this.biomePrimedHitsInFlight.increment();
            return attachBiomeApplyContinuation(task.chunk(), primed);
        }
        final WorldgenWaveCoalescer.WaveKey key = new WorldgenWaveCoalescer.WaveKey(
            dimId + "#biomes",
            System.identityHashCode(nbGenerator.generatorSettings().value().noiseRouter())
        );
        final BiomeCoordRequest req = new BiomeCoordRequest(
            task.level(),
            nbGenerator,
            task.randomState(),
            task.chunk().getPos(),
            task.chunk().getMinY(),
            task.chunk().getHeight()
        );
        return attachBiomeApplyContinuation(task.chunk(), this.biomeWaveCoalescer.submit(key, req));
    }

    private CompletableFuture<Boolean> attachBiomeApplyContinuation(
        final ChunkAccess chunk,
        final CompletableFuture<@Nullable PrimedBiomePayload> payloadFuture
    ) {
        try {
            return payloadFuture.handleAsync((payload, err) -> {
                if (err != null) {
                    LOGGER.warn("[GoldLeaf-OpenCL S-004] Async GPU biome wave failed for chunk {}; falling back to CPU", chunk.getPos(), err);
                    this.cpuFallbackChunks.increment();
                    return Boolean.FALSE;
                }
                return applyPrimedBiomePayload(chunk, payload);
            }, this.hostApplyExecutor);
        } catch (final RejectedExecutionException ex) {
            LOGGER.warn("[GoldLeaf-OpenCL S-004] hostApplyExecutor rejected biome chunk {}; falling back to CPU", chunk.getPos(), ex);
            this.cpuFallbackChunks.increment();
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
    }

    private boolean applyPrimedBiomePayload(
        final ChunkAccess chunk,
        final @Nullable PrimedBiomePayload payload
    ) {
        if (payload == null) {
            return false;
        }
        final long applyStart = System.nanoTime();
        try {
            final int minQuartX = QuartPos.fromBlock(chunk.getPos().getMinBlockX());
            final int minQuartY = QuartPos.fromBlock(chunk.getMinY());
            final int minQuartZ = QuartPos.fromBlock(chunk.getPos().getMinBlockZ());
            if (payload instanceof RTreeBiomePayload rtree) {
                final byte[] outBiomeIds = rtree.biomeIds();
                final int quartSizeY = rtree.quartSizeY();
                final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] palette = rtree.palette();
                final int secCount = chunk.getSectionsCount();
                final BiomeResolver resolver = (quartX, quartY, quartZ) -> {
                    final int lx = quartX - minQuartX;
                    final int ly = quartY - minQuartY;
                    final int lz = quartZ - minQuartZ;
                    final int id = outBiomeIds[(lx + lz * 4) * quartSizeY + ly] & 0xFF;
                    return palette[id];
                };
                for (int s = 0; s < secCount; s++) {
                    final int lyBase = s << 2;
                    final int firstId = outBiomeIds[lyBase] & 0xFF;
                    boolean uniform = true;
                    for (int xz = 0; xz < 16 && uniform; xz++) {
                        final int colOff = xz * quartSizeY + lyBase;
                        if ((outBiomeIds[colOff] & 0xFF) != firstId
                            || (outBiomeIds[colOff + 1] & 0xFF) != firstId
                            || (outBiomeIds[colOff + 2] & 0xFF) != firstId
                            || (outBiomeIds[colOff + 3] & 0xFF) != firstId) {
                            uniform = false;
                        }
                    }
                    final net.minecraft.world.level.chunk.LevelChunkSection sec = chunk.getSection(s);
                    if (uniform) {
                        sec.paper$installUniformBiomeSection(palette[firstId]);
                    } else {
                        sec.fillBiomesFromNoise(resolver, minQuartX, minQuartY + lyBase, minQuartZ);
                    }
                }
            } else if (payload instanceof Climate6BiomePayload climate6) {
                final float[] interleaved = climate6.climateInterleaved6();
                final int quartSizeY = climate6.quartSizeY();
                final MultiNoiseBiomeSource multiNoise = climate6.multiNoise();
                final BiomeResolver resolver = (quartX, quartY, quartZ) -> {
                    final int lx = quartX - minQuartX;
                    final int ly = quartY - minQuartY;
                    final int lz = quartZ - minQuartZ;
                    final int off = ((lx + lz * 4) * quartSizeY + ly) * 6;
                    return multiNoise.getNoiseBiome(
                        Climate.target(
                            interleaved[off],
                            interleaved[off + 1],
                            interleaved[off + 2],
                            interleaved[off + 3],
                            interleaved[off + 4],
                            interleaved[off + 5]
                        )
                    );
                };
                chunk.fillBiomesFromNoise(resolver);
            } else {
                return false;
            }
            this.totalHostApplyNanos.add(System.nanoTime() - applyStart);
            return true;
        } catch (final Throwable ex) {
            if (ex instanceof Error err) {
                throw err;
            }
            LOGGER.warn("[GoldLeaf-OpenCL S-004] Biome payload apply failed for chunk {}; falling back to CPU", chunk.getPos(), ex);
            this.cpuFallbackChunks.increment();
            return false;
        }
    }

    @Override
    public WaveResult accelerateBiomes(final WorldGenContext context, final List<BiomeTask> tasks) {
        if (tasks.isEmpty()) {
            return WaveResult.noneHandled(0);
        }
        if (!isGpuReady()) {
            this.cpuFallbackChunks.add(tasks.size());
            return delegateUnhandledBiomesToNativeCpu(context, tasks, new boolean[tasks.size()]);
        }
        if (tasks.size() == 1) {
            final Boolean handled = submitBiomeAsync(context, tasks.get(0)).join();
            final boolean[] flags = new boolean[] {Boolean.TRUE.equals(handled)};
            return new WaveResult(flags, 0L, 0L, 0L);
        }
        final List<BiomeCoordRequest> requests = new ArrayList<>(tasks.size());
        final int[] origIndices = new int[tasks.size()];
        int eligibleCount = 0;
        for (int i = 0; i < tasks.size(); i++) {
            final BiomeTask task = tasks.get(i);
            if (isEligibleForGpuBiomes(task)) {
                final NoiseBasedChunkGenerator nbGenerator = (NoiseBasedChunkGenerator) task.generator();
                requests.add(new BiomeCoordRequest(
                    task.level(),
                    nbGenerator,
                    task.randomState(),
                    task.chunk().getPos(),
                    task.chunk().getMinY(),
                    task.chunk().getHeight()
                ));
                origIndices[eligibleCount++] = i;
            }
        }
        final boolean[] flags = new boolean[tasks.size()];
        if (requests.isEmpty()) {
            this.cpuFallbackChunks.add(tasks.size());
            return delegateUnhandledBiomesToNativeCpu(context, tasks, flags);
        }
        final List<@Nullable PrimedBiomePayload> payloads = dispatchBiomeWaveBatchAsync(requests);
        for (int i = 0; i < eligibleCount; i++) {
            final PrimedBiomePayload payload = i < payloads.size() ? payloads.get(i) : null;
            flags[origIndices[i]] = applyPrimedBiomePayload(tasks.get(origIndices[i]).chunk(), payload);
        }
        return delegateUnhandledBiomesToNativeCpu(context, tasks, flags);
    }

    private boolean isEligibleForGpuBiomes(final BiomeTask task) {
        if (!(task.generator() instanceof NoiseBasedChunkGenerator nbGenerator)) {
            return false;
        }
        if (!(nbGenerator.getBiomeSource() instanceof MultiNoiseBiomeSource)) {
            return false;
        }
        if (!task.blender().isEmpty()) {
            return false;
        }
        final int height = task.chunk().getHeight();
        return height > 0 && (height & 3) == 0;
    }

    private List<@Nullable PrimedBiomePayload> dispatchBiomeWaveBatchAsync(final List<BiomeCoordRequest> batch) {
        final int n = batch.size();
        final List<@Nullable PrimedBiomePayload> results = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            results.add(null);
        }
        if (n == 0 || !isGpuReady()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }

        final BiomeCoordRequest first = batch.get(0);
        final ParityMode mode = parityMode();
        final CompiledBiomeRTreeKernel rtreeCompiled = getOrScheduleBiomeRTreeKernel(first, mode);
        if (rtreeCompiled != null && rtreeCompiled.kernel().hasLiveGpuKernel()) {
            return dispatchBiomeRTreeWaveBatchAsync(batch, rtreeCompiled);
        }
        final CompiledDensityKernel compiled = getOrScheduleBiomeKernel(first, mode);
        if (compiled == null || !compiled.hasLiveGpuKernel()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }

        final int firstHeight = first.height();
        final int quartSizeY = QuartPos.fromBlock(firstHeight);
        final List<Integer> eligibleIndices = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final BiomeCoordRequest req = batch.get(i);
            if (req.height() == firstHeight && req.generator().getBiomeSource() instanceof MultiNoiseBiomeSource) {
                eligibleIndices.add(i);
            }
        }
        if (eligibleIndices.isEmpty()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }

        final int waveSize = eligibleIndices.size();
        final int[] originsXyz4 = new int[waveSize * 4];
        for (int b = 0; b < waveSize; b++) {
            final BiomeCoordRequest req = batch.get(eligibleIndices.get(b));
            originsXyz4[b * 4] = req.pos().getMinBlockX();
            originsXyz4[b * 4 + 1] = req.minY();
            originsXyz4[b * 4 + 2] = req.pos().getMinBlockZ();
            originsXyz4[b * 4 + 3] = 0;
        }

        final int quartPerChunk = 4 * quartSizeY * 4;
        if (!this.gpuCircuitBreaker.tryAcquireGpu()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        final float[] climateInterleaved6 = new float[waveSize * quartPerChunk * 6];
        final DispatchStats stats;
        try {
            stats = executeBiomeClimate6Batch(
                compiled,
                originsXyz4,
                waveSize,
                4,
                quartSizeY,
                4,
                4,
                4,
                4,
                climateInterleaved6
            );
            this.gpuCircuitBreaker.recordSuccess();
        } catch (final RuntimeException ex) {
            if (!this.gpuCircuitBreaker.recordFailure("biome-climate6-wave", ex)) {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Fused GPU biome wave dispatch failed for {} chunks; falling back to CPU", waveSize, ex);
            }
            this.cpuFallbackChunks.add(n);
            return results;
        }

        this.coalescedWaves.increment();
        this.gpuAcceleratedChunks.add(waveSize);
        if (waveSize < n) {
            this.cpuFallbackChunks.add(n - waveSize);
        }
        this.totalGpuKernelNanos.add(stats.gpuKernelNanos());
        this.totalReadbackNanos.add(stats.readbackNanos());

        final int floatsPerChunk = quartPerChunk * 6;
        for (int b = 0; b < waveSize; b++) {
            final int origIdx = eligibleIndices.get(b);
            final BiomeCoordRequest req = batch.get(origIdx);
            final int base = b * floatsPerChunk;
            final float[] chunkClimate = Arrays.copyOfRange(climateInterleaved6, base, base + floatsPerChunk);
            results.set(origIdx, new Climate6BiomePayload(
                chunkClimate,
                quartSizeY,
                (MultiNoiseBiomeSource) req.generator().getBiomeSource()
            ));
        }
        return results;
    }

    private @Nullable CompiledDensityKernel getOrScheduleBiomeKernel(
        final BiomeCoordRequest sampleTask,
        final ParityMode mode
    ) {
        final NoiseBasedChunkGenerator nbGenerator = sampleTask.generator();
        final NoiseRouter router = nbGenerator.generatorSettings().value().noiseRouter();
        final String dimId = sampleTask.level().dimension().identifier().toString();
        final String routerKey = dimId + ":" + sampleTask.level().getSeed()
            + ":" + System.identityHashCode(router) + ":" + mode.name() + ":biomes6";
        final CompletableFuture<@Nullable CompiledDensityKernel> future = this.routerBiomeKernels.computeIfAbsent(
            routerKey,
            ignored -> CompletableFuture.supplyAsync(() -> {
                final DensityFunction.CompileContext compileCtx = sampleTask.randomState().paper$compileContext();
                final String baseName = "goldleaf_" + dimId.replace(':', '_').replace('/', '_') + "_biome_";
                final List<DensityFunction> climate6 = List.of(
                    router.temperature(),
                    router.vegetation(),
                    router.continents(),
                    router.erosion(),
                    router.depth(),
                    router.ridges()
                );
                final OpenClBackendEmitter.DensityVolumeProgram program = lowerFusedBiomeClimateProgram(
                    climate6,
                    compileCtx,
                    baseName,
                    mode
                );
                if (program == null) {
                    return null;
                }
                return compileProgramBlocking(program, mode);
            }, this.compilerExecutor).exceptionally(ex -> {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Async fused biome climate kernel compile failed for dimension '{}'", dimId, ex);
                return null;
            })
        );
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final boolean requireAccel = cfg != null && cfg.worldgen != null && cfg.worldgen.requireAccelerator;
        if (!future.isDone() && !requireAccel) {
            return null;
        }
        return future.join();
    }

    public DispatchStats executeBiomeRTreeBatch(
        final CompiledDensityKernel kernel,
        final int[] originsXyz4,
        final int batchCount,
        final int sizeX,
        final int sizeY,
        final int sizeZ,
        final int stepX,
        final int stepY,
        final int stepZ,
        final byte[] outBiomeIds
    ) {
        Objects.requireNonNull(kernel, "kernel");
        if (!kernel.hasLiveGpuKernel()) {
            throw new IllegalStateException("CompiledDensityKernel has no live OpenCL GPU handle");
        }
        final long[] timings = new long[2];
        final int err = kernel.gpuKernel().dispatchBiomeRTreeBatch(
            originsXyz4, batchCount, sizeX, sizeY, sizeZ, stepX, stepY, stepZ, outBiomeIds, timings
        );
        if (err != 0) {
            throw new IllegalStateException("OpenCL eval_biome_rtree_batch dispatch failed with error code " + err);
        }
        return new DispatchStats(timings[0], timings[1]);
    }

    private List<@Nullable PrimedBiomePayload> dispatchBiomeRTreeWaveBatchAsync(
        final List<BiomeCoordRequest> batch,
        final CompiledBiomeRTreeKernel compiled
    ) {
        final int n = batch.size();
        final List<@Nullable PrimedBiomePayload> results = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            results.add(null);
        }
        final BiomeCoordRequest first = batch.get(0);
        final int firstHeight = first.height();
        final int quartSizeY = QuartPos.fromBlock(firstHeight);
        final List<Integer> eligibleIndices = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final BiomeCoordRequest req = batch.get(i);
            if (req.height() == firstHeight) {
                eligibleIndices.add(i);
            }
        }
        if (eligibleIndices.isEmpty()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }

        final int waveSize = eligibleIndices.size();
        final int[] originsXyz4 = new int[waveSize * 4];
        for (int b = 0; b < waveSize; b++) {
            final BiomeCoordRequest req = batch.get(eligibleIndices.get(b));
            originsXyz4[b * 4] = req.pos().getMinBlockX();
            originsXyz4[b * 4 + 1] = req.minY();
            originsXyz4[b * 4 + 2] = req.pos().getMinBlockZ();
            originsXyz4[b * 4 + 3] = 0;
        }

        final int quartPerChunk = 4 * quartSizeY * 4;
        if (!this.gpuCircuitBreaker.tryAcquireGpu()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        final byte[] outBiomeIds = new byte[waveSize * quartPerChunk];
        final DispatchStats stats;
        try {
            stats = executeBiomeRTreeBatch(
                compiled.kernel(),
                originsXyz4,
                waveSize,
                4,
                quartSizeY,
                4,
                4,
                4,
                4,
                outBiomeIds
            );
            this.gpuCircuitBreaker.recordSuccess();
        } catch (final RuntimeException ex) {
            if (!this.gpuCircuitBreaker.recordFailure("biome-rtree-wave", ex)) {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] GPU biome R-tree wave dispatch failed for {} chunks; falling back to CPU", waveSize, ex);
            }
            this.cpuFallbackChunks.add(n);
            return results;
        }

        this.coalescedWaves.increment();
        this.gpuAcceleratedChunks.add(waveSize);
        if (waveSize < n) {
            this.cpuFallbackChunks.add(n - waveSize);
        }
        this.totalGpuKernelNanos.add(stats.gpuKernelNanos());
        this.totalReadbackNanos.add(stats.readbackNanos());

        final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] palette = compiled.biomePalette();
        for (int b = 0; b < waveSize; b++) {
            final int origIdx = eligibleIndices.get(b);
            final int base = b * quartPerChunk;
            final byte[] chunkBiomeIds = Arrays.copyOfRange(outBiomeIds, base, base + quartPerChunk);
            results.set(origIdx, new RTreeBiomePayload(chunkBiomeIds, quartSizeY, palette));
        }
        return results;
    }

    static final int MAX_GPU_RTREE_NODES = 65536;

    private @Nullable CompiledBiomeRTreeKernel getOrScheduleBiomeRTreeKernel(
        final BiomeCoordRequest sampleTask,
        final ParityMode mode
    ) {
        final NoiseBasedChunkGenerator nbGenerator = sampleTask.generator();
        if (!(nbGenerator.getBiomeSource() instanceof MultiNoiseBiomeSource multiNoise)) {
            return null;
        }
        final NoiseRouter router = nbGenerator.generatorSettings().value().noiseRouter();
        final String dimId = sampleTask.level().dimension().identifier().toString();
        final String routerKey = dimId + ":" + sampleTask.level().getSeed()
            + ":" + System.identityHashCode(router)
            + ":" + System.identityHashCode(multiNoise)
            + ":" + mode.name() + ":biomes_rtree";
        final CompletableFuture<@Nullable CompiledBiomeRTreeKernel> future = this.routerBiomeRTreeKernels.computeIfAbsent(
            routerKey,
            ignored -> CompletableFuture.supplyAsync(() -> {
                final GpuBiomeRTree.FlattenedRTree flattened = GpuBiomeRTree.flatten(multiNoise);
                if (flattened == null || flattened.nodeCount() > MAX_GPU_RTREE_NODES) {
                    return null;
                }
                final DensityFunction.CompileContext compileCtx = sampleTask.randomState().paper$compileContext();
                final String baseName = "goldleaf_" + dimId.replace(':', '_').replace('/', '_') + "_biome_";
                final List<DensityFunction> climate6 = List.of(
                    router.temperature(),
                    router.vegetation(),
                    router.continents(),
                    router.erosion(),
                    router.depth(),
                    router.ridges()
                );
                final OpenClBackendEmitter.DensityVolumeProgram climate6Prog = lowerFusedBiomeClimateProgram(
                    climate6,
                    compileCtx,
                    baseName,
                    mode
                );
                if (climate6Prog == null) {
                    return null;
                }
                final GpuBiomeRTree.FusedBiomeRTreeProgram fused = GpuBiomeRTree.buildFusedProgram(climate6Prog, flattened);
                if (fused == null) {
                    return null;
                }
                final CompiledDensityKernel compiled = compileProgramBlocking(fused.program(), mode);
                if (!compiled.hasLiveGpuKernel()) {
                    return null;
                }
                LOGGER.info(
                    "[GoldLeaf-OpenCL] GPU Biome R-Tree ready for '{}' (nodes={}, biomes={}, depth={}, dma=1B/quart)",
                    dimId,
                    flattened.nodeCount(),
                    flattened.biomePalette().length,
                    flattened.maxDepth()
                );
                return new CompiledBiomeRTreeKernel(compiled, flattened.biomePalette());
            }, this.compilerExecutor).exceptionally(ex -> {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Async GPU biome R-tree compile failed for dimension '{}'", dimId, ex);
                return null;
            })
        );
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final boolean requireAccel = cfg != null && cfg.worldgen != null && cfg.worldgen.requireAccelerator;
        if (!future.isDone() && !requireAccel) {
            return null;
        }
        return future.join();
    }

    @Override
    public CompletableFuture<Boolean> submitTerrainAsync(final @Nullable WorldGenContext context, final TerrainTask task) {
        return withNativeCpuTerrainFallback(context, task, submitTerrainAsyncGpuOnly(task));
    }

    private CompletableFuture<Boolean> submitTerrainAsyncGpuOnly(final TerrainTask task) {
        if (!isGpuReady() || !isEligibleForGpuVolume(task)) {
            this.cpuFallbackChunks.increment();
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        final String dimIdForPrime = task.level().dimension().identifier().toString();
        final PrimedBiomeKey terrainPrimeKey = new PrimedBiomeKey(dimIdForPrime, task.chunk().coordinateKey);
        final CompletableFuture<@Nullable PrimedFusedTerrainEntry> primedTerrain = this.primedTerrainCache.remove(terrainPrimeKey);
        if (primedTerrain != null) {
            if (!task.chunk().isUpgrading() && task.blender().isEmpty()) {
                if (primedTerrain.isDone()) {
                    this.fusedPrimeTerrainHitsReady.increment();
                    final PrimedFusedTerrainEntry entry;
                    try {
                        entry = primedTerrain.getNow(null);
                    } catch (final Throwable ex) {
                        if (ex instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("[GoldLeaf-OpenCL S-004] Primed fused terrain future failed for chunk {}; falling back to standard terrain path", task.chunk().getPos(), ex);
                        return submitTerrainAsyncUncached(task);
                    }
                    if (entry != null
                        && entry.handle.minY == task.volume().minBlockY()
                        && entry.handle.sizeY == task.volume().sizeY()) {
                        return CompletableFuture.completedFuture(applyPrimedFusedTerrainNow(task, entry));
                    }
                    if (entry != null) {
                        entry.release();
                    }
                } else {
                    this.fusedPrimeTerrainHitsInFlight.increment();
                    try {
                        return primedTerrain.handleAsync((entry, err) -> {
                            if (err != null || entry == null) {
                                if (err != null) {
                                    LOGGER.warn("[GoldLeaf-OpenCL S-004] In-flight primed fused terrain failed for chunk {}; falling back to CPU", task.chunk().getPos(), err);
                                }
                                this.cpuFallbackChunks.increment();
                                return Boolean.FALSE;
                            }
                            if (entry.handle.minY != task.volume().minBlockY()
                                || entry.handle.sizeY != task.volume().sizeY()) {
                                entry.release();
                                this.cpuFallbackChunks.increment();
                                return Boolean.FALSE;
                            }
                            return applyPrimedFusedTerrainNow(task, entry);
                        }, this.hostApplyExecutor);
                    } catch (final RejectedExecutionException ex) {
                        primedTerrain.whenComplete((e, err) -> {
                            if (e != null) {
                                e.release();
                            }
                        });
                        LOGGER.warn("[GoldLeaf-OpenCL S-004] hostApplyExecutor rejected primed fused terrain chunk {}; falling back to CPU", task.chunk().getPos(), ex);
                        this.cpuFallbackChunks.increment();
                        return CompletableFuture.completedFuture(Boolean.FALSE);
                    }
                }
            } else {
                primedTerrain.whenComplete((e, err) -> {
                    if (e != null) {
                        e.release();
                    }
                });
            }
        }
        return submitTerrainAsyncUncached(task);
    }

    private CompletableFuture<Boolean> applyPrimedFusedTerrainAsync(
        final TerrainTask task,
        final PrimedFusedTerrainEntry entry
    ) {
        try {
            return CompletableFuture.supplyAsync(() -> applyPrimedFusedTerrainNow(task, entry), this.hostApplyExecutor);
        } catch (final RejectedExecutionException ex) {
            entry.release();
            LOGGER.warn("[GoldLeaf-OpenCL S-004] hostApplyExecutor rejected ready primed fused terrain chunk {}; falling back to CPU", task.chunk().getPos(), ex);
            this.cpuFallbackChunks.increment();
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
    }

    private boolean applyPrimedFusedTerrainNow(
        final TerrainTask task,
        final PrimedFusedTerrainEntry entry
    ) {
        final long applyStart = System.nanoTime();
        final PrimedFusedWaveHandle h = entry.handle;
        final int batchIdx = entry.batchIdx;
        try {
            final ChunkAccess chunk = task.chunk();
            final boolean surfaceComplete = (h.outChunkFlags[batchIdx] & 3) == 0;
            final boolean carverOverflow = (h.outChunkFlags[batchIdx] & GpuCarverAquiferCompiler.FLAG_CARVER_EVENT_OVERFLOW) != 0;
            final boolean carverComplete = h.useGpuCarver && surfaceComplete && entry.carverEligible && !carverOverflow;
            final int carverEventCount = (h.outCarverCounts != null) ? h.outCarverCounts[batchIdx] : 0;
            if (!surfaceComplete) {
                this.surfaceSpecialFallbackChunks.increment();
            }
            if (h.useGpuCarver && carverOverflow) {
                this.carverOverflowFallbackChunks.increment();
            }
            final int bottomSectionIndex = chunk.getSectionIndex(h.minY);
            CompactVanillaSurfaceWritebackApplier.applyToChunk(
                chunk, h.waveBuffer, batchIdx, bottomSectionIndex, h.sectionCount, h.palette, surfaceComplete && carverComplete
            );
            if (surfaceComplete) {
                markSurfaceApplied(chunk);
            }
            if (h.useVramLight && h.outVramLightMeta2 != null
                && surfaceComplete && (!h.useGpuCarver || carverComplete)) {
                final int activeSecs = h.outVramLightMeta2[batchIdx * 2];
                final boolean hasBlk = h.outVramLightMeta2[batchIdx * 2 + 1] != 0;
                final io.papermc.paper.spi.PaperWorldgenSpi.PrecomputedChunkLight vramLight =
                    h.waveBuffer.extractVramPrecomputedLight(batchIdx, h.sectionCount, activeSecs, hasBlk);
                if (vramLight != null) {
                    chunk.goldleaf$setVramPrecomputedLight(vramLight);
                    this.vramLightAttachedChunks.increment();
                }
            }
            if (carverEventCount > 0 && h.outCarverEvents != null) {
                applyCarverPostEvents(
                    task,
                    chunk,
                    h.minY,
                    h.outCarverEvents,
                    batchIdx * GpuCarverAquiferCompiler.MAX_CARVER_EVENTS,
                    carverEventCount
                );
            }
            if (carverComplete) {
                markCarverApplied(chunk);
                this.gpuCarvedChunks.increment();
                if (h.useGpuFeatures) {
                    chunk.goldleaf$markGpuFeaturesApplied();
                }
            }
            this.totalHostApplyNanos.add(System.nanoTime() - applyStart);
            return true;
        } catch (final Throwable ex) {
            if (ex instanceof Error err) {
                throw err;
            }
            LOGGER.warn("[GoldLeaf-OpenCL S-004] Parallel primed fused hostApply failed for chunk {}; falling back to CPU", task.chunk().getPos(), ex);
            this.cpuFallbackChunks.increment();
            return false;
        } finally {
            entry.release();
        }
    }

    private CompletableFuture<Boolean> submitTerrainAsyncUncached(final TerrainTask task) {
        final boolean hasBeardifier = task.beardifier() != null && task.beardifier() != Beardifier.EMPTY;
        final boolean useVanillaSurface = task.region() != null && !isGpuSurfaceActive(parityMode(), GoldLeafConfig.get());
        final CompiledVanillaSurfaceKernel vanillaSurface = useVanillaSurface
            ? getOrScheduleVanillaSurfaceKernel(task, parityMode())
            : null;
        final boolean vanillaSurfaceReady = vanillaSurface != null
            && vanillaSurface.terrainKernel().hasLiveGpuKernel()
            && vanillaSurface.surfaceKernel().hasLiveGpuKernel();
        if (hasBeardifier && !vanillaSurfaceReady) {
            this.cpuFallbackChunks.increment();
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        final WorldgenWaveCoalescer.WaveKey key = new WorldgenWaveCoalescer.WaveKey(
            task.level().dimension().identifier().toString(),
            System.identityHashCode(task.noiseRouter())
        );
        // Pre-warm shared 16-block prelimSurface corner cache and pre-pack 6x6 biome halo + carving mask in parallel on submitting worker
        byte[] packedHalo = null;
        int[] packedMask = null;
        if (useVanillaSurface) {
            final ChunkPos pos = task.chunk().getPos();
            final int minX = pos.getMinBlockX();
            final int minZ = pos.getMinBlockZ();
            final long seedSalt = task.level().getSeed() * 0x9E3779B97F4A7C15L;
            final var prelimSampler = task.randomState().getSampler(task.settings().noiseRouter().chunkSurfaceLevel());
            getOrSamplePrelimCorner(prelimSampler, seedSalt, minX, minZ);
            getOrSamplePrelimCorner(prelimSampler, seedSalt, minX + 16, minZ);
            getOrSamplePrelimCorner(prelimSampler, seedSalt, minX, minZ + 16);
            getOrSamplePrelimCorner(prelimSampler, seedSalt, minX + 16, minZ + 16);
            if (vanillaSurfaceReady
                && !(vanillaSurface.hasLiveVramStageProgram() && vanillaSurface.vramStageProgram().hasBiomesHalo())) {
                final int minY = task.volume().minBlockY();
                final int secCnt = task.volume().sizeY() >>> 4;
                packedHalo = packChunkBiomesHalo(
                    task.chunk(), task.region(), vanillaSurface.surfaceProgram(), minX, minY, minZ, secCnt
                );
            }
            if (vanillaSurfaceReady
                && vanillaSurface.hasLiveCarverKernel()
                && !vanillaSurface.hasLiveCarverMaskKernel()
                && !net.minecraft.SharedConstants.DEBUG_DISABLE_CARVERS
                && !net.minecraft.SharedConstants.debugVoidTerrain(pos)) {
                final java.util.List<net.minecraft.world.level.levelgen.carver.WorldCarver> uniformCarvers =
                    task.generator().goldleaf$getUniformCarvers();
                if (uniformCarvers != null) {
                    final long maskStart = System.nanoTime();
                    packedMask = computePackedCarvingMask(task, uniformCarvers);
                    io.papermc.paper.spi.PaperWorldgenSpi.recordStageTiming(
                        io.papermc.paper.spi.PaperWorldgenSpi.STAGE_CARVER_MASK, System.nanoTime() - maskStart
                    );
                }
            }
        }
        return this.terrainWaveCoalescer.submit(key, new PreparedTerrainTask(task, packedHalo, packedMask))
            .thenCompose(Function.identity());
    }

    @Override
    public WaveResult accelerateTerrain(final @Nullable WorldGenContext context, final List<TerrainTask> tasks) {
        if (tasks.isEmpty()) {
            return WaveResult.noneHandled(0);
        }
        if (!isGpuReady()) {
            this.cpuFallbackChunks.add(tasks.size());
            return delegateUnhandledTerrainToNativeCpu(context, tasks, new boolean[tasks.size()]);
        }
        if (tasks.size() == 1) {
            final Boolean handled = submitTerrainAsync(context, tasks.get(0)).join();
            final boolean[] flags = new boolean[] {Boolean.TRUE.equals(handled)};
            return new WaveResult(flags, 0L, 0L, 0L);
        }
        final List<CompletableFuture<Boolean>> futures = dispatchTerrainWaveBatchAsync(tasks);
        final boolean[] flags = new boolean[tasks.size()];
        for (int i = 0; i < tasks.size(); i++) {
            flags[i] = i < futures.size() && Boolean.TRUE.equals(futures.get(i).join());
        }
        return delegateUnhandledTerrainToNativeCpu(context, tasks, flags);
    }

    private CompletableFuture<Boolean> withNativeCpuBiomeFallback(
        final WorldGenContext context,
        final BiomeTask task,
        final CompletableFuture<Boolean> gpuFuture
    ) {
        final ExecutorService spillover = this.nativeCpuSpilloverExecutor;
        if (this.hybridCpuDelegate == null || spillover == null || this.closed.get()) {
            return gpuFuture;
        }
        return attachNativeCpuFallback(
            gpuFuture,
            spillover,
            this.closed,
            () -> tryNativeCpuBiomeFallback(context, task),
            "BIOMES",
            task.chunk().getPos()
        );
    }

    private CompletableFuture<Boolean> withNativeCpuTerrainFallback(
        final @Nullable WorldGenContext context,
        final TerrainTask task,
        final CompletableFuture<Boolean> gpuFuture
    ) {
        final ExecutorService spillover = this.nativeCpuSpilloverExecutor;
        if (this.hybridCpuDelegate == null || spillover == null || this.closed.get()) {
            return gpuFuture;
        }
        return attachNativeCpuFallback(
            gpuFuture,
            spillover,
            this.closed,
            () -> tryNativeCpuTerrainFallback(context, task),
            "TERRAIN",
            task.chunk().getPos()
        );
    }

    static CompletableFuture<Boolean> attachNativeCpuFallback(
        final CompletableFuture<Boolean> gpuFuture,
        final ExecutorService fallbackExecutor,
        final AtomicBoolean closedFlag,
        final java.util.function.BooleanSupplier fallbackAction,
        final String stageLabel,
        final ChunkPos chunkPos
    ) {
        if (gpuFuture.isDone()) {
            if (!gpuFuture.isCompletedExceptionally() && Boolean.TRUE.equals(gpuFuture.getNow(null))) {
                return gpuFuture;
            }
            if (gpuFuture.isCompletedExceptionally()) {
                try {
                    gpuFuture.getNow(null);
                } catch (final java.util.concurrent.CompletionException ce) {
                    final Throwable cause = ce.getCause() != null ? ce.getCause() : ce;
                    if (cause instanceof Error) {
                        return gpuFuture;
                    }
                    LOGGER.warn(
                        "[GoldLeaf-OpenCL S-004] Completed GPU {} future failed for chunk {}; routing to Tier-1 Native CPU fallback",
                        stageLabel,
                        chunkPos,
                        cause
                    );
                } catch (final java.util.concurrent.CancellationException ce) {
                    LOGGER.warn(
                        "[GoldLeaf-OpenCL S-004] Completed GPU {} future was cancelled for chunk {}; routing to Tier-1 Native CPU fallback",
                        stageLabel,
                        chunkPos,
                        ce
                    );
                }
            }
            return CompletableFuture.completedFuture(fallbackAction.getAsBoolean());
        }
        final CompletableFuture<Boolean> out = new CompletableFuture<>();
        gpuFuture.whenComplete((handled, err) -> {
            if (err == null && Boolean.TRUE.equals(handled)) {
                out.complete(Boolean.TRUE);
                return;
            }
            if (err != null) {
                final Throwable unwrapped = err instanceof java.util.concurrent.CompletionException ce && ce.getCause() != null
                    ? ce.getCause()
                    : err;
                if (unwrapped instanceof Error fatalError) {
                    out.completeExceptionally(fatalError);
                    return;
                }
                if (closedFlag.get() || fallbackExecutor.isShutdown()) {
                    out.completeExceptionally(unwrapped);
                    return;
                }
                LOGGER.warn(
                    "[GoldLeaf-OpenCL S-004] Async GPU {} failed for chunk {}; routing to Tier-1 Native CPU fallback",
                    stageLabel,
                    chunkPos,
                    unwrapped
                );
            } else if (closedFlag.get() || fallbackExecutor.isShutdown()) {
                out.complete(Boolean.FALSE);
                return;
            }
            try {
                fallbackExecutor.execute(() -> {
                    if (closedFlag.get()) {
                        out.complete(Boolean.FALSE);
                        return;
                    }
                    try {
                        out.complete(fallbackAction.getAsBoolean());
                    } catch (final Throwable t) {
                        if (t instanceof Error fatalError) {
                            out.completeExceptionally(fatalError);
                            return;
                        }
                        LOGGER.warn(
                            "[GoldLeaf-OpenCL S-004] Tier-1 Native CPU {} fallback threw for chunk {}",
                            stageLabel,
                            chunkPos,
                            t
                        );
                        out.complete(Boolean.FALSE);
                    }
                });
            } catch (final RejectedExecutionException ex) {
                if (!closedFlag.get()) {
                    LOGGER.warn(
                        "[GoldLeaf-OpenCL S-004] nativeCpuSpilloverExecutor rejected Tier-1 {} fallback for chunk {}",
                        stageLabel,
                        chunkPos,
                        ex
                    );
                }
                out.complete(Boolean.FALSE);
            }
        });
        return out;
    }

    static <T> List<CompletableFuture<Boolean>> dispatchHybridCpuTerrainWaveAsync(
        final List<T> hybridTasks,
        final java.util.function.Predicate<T> taskRunner,
        final Function<T, ChunkPos> chunkPosExtractor,
        final ExecutorService workerExecutor,
        final AtomicBoolean closedFlag,
        final LongAdder hybridChunkCounter,
        final String logPrefix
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
                            "[{} S-004] Async Tier-1 Native CPU hybrid TERRAIN task failed for chunk {}",
                            logPrefix,
                            chunkPosExtractor.apply(task),
                            t
                        );
                        fut.complete(Boolean.FALSE);
                    }
                });
            } catch (final RejectedExecutionException ex) {
                if (!closedFlag.get()) {
                    LOGGER.warn(
                        "[{} S-004] nativeCpuSpilloverExecutor rejected Tier-1 Native CPU hybrid TERRAIN task for chunk {}",
                        logPrefix,
                        chunkPosExtractor.apply(task),
                        ex
                    );
                }
                fut.complete(Boolean.FALSE);
            }
        }
        return futures;
    }

    private boolean tryNativeCpuBiomeFallback(final WorldGenContext context, final BiomeTask task) {
        final NativeCpuTerrainAccelerator cpuDelegate = this.hybridCpuDelegate;
        if (cpuDelegate == null || this.closed.get()) {
            return false;
        }
        try {
            final boolean handled = cpuDelegate.accelerateBiomes(context, List.of(task)).isHandled(0);
            if (handled) {
                this.nativeCpuFallbackChunks.increment();
            }
            return handled;
        } catch (final RuntimeException ex) {
            LOGGER.warn(
                "[GoldLeaf-OpenCL S-004] Tier-1 Native CPU BIOMES fallback failed for chunk {}; falling back to vanilla Java",
                task.chunk().getPos(),
                ex
            );
            return false;
        }
    }

    private boolean tryNativeCpuTerrainFallback(final @Nullable WorldGenContext context, final TerrainTask task) {
        final NativeCpuTerrainAccelerator cpuDelegate = this.hybridCpuDelegate;
        if (cpuDelegate == null || this.closed.get()) {
            return false;
        }
        try {
            final boolean handled = cpuDelegate.accelerateTerrain(context, List.of(task)).isHandled(0);
            if (handled) {
                this.nativeCpuFallbackChunks.increment();
                this.hybridCpuTerrainChunks.increment();
            }
            return handled;
        } catch (final RuntimeException ex) {
            LOGGER.warn(
                "[GoldLeaf-OpenCL S-004] Tier-1 Native CPU TERRAIN fallback failed for chunk {}; falling back to vanilla Java",
                task.chunk().getPos(),
                ex
            );
            return false;
        }
    }

    private WaveResult delegateUnhandledBiomesToNativeCpu(
        final WorldGenContext context,
        final List<BiomeTask> tasks,
        final boolean[] flags
    ) {
        final NativeCpuTerrainAccelerator cpuDelegate = this.hybridCpuDelegate;
        if (cpuDelegate == null || this.closed.get()) {
            return new WaveResult(flags, 0L, 0L, 0L);
        }
        final List<BiomeTask> unhandled = new ArrayList<>();
        final int[] unhandledIdx = new int[tasks.size()];
        int count = 0;
        for (int i = 0; i < tasks.size(); i++) {
            if (!flags[i]) {
                unhandled.add(tasks.get(i));
                unhandledIdx[count++] = i;
            }
        }
        if (count == 0) {
            return new WaveResult(flags, 0L, 0L, 0L);
        }
        try {
            final WaveResult cpuRes = cpuDelegate.accelerateBiomes(context, unhandled);
            for (int j = 0; j < count; j++) {
                if (cpuRes.isHandled(j)) {
                    flags[unhandledIdx[j]] = true;
                    this.nativeCpuFallbackChunks.increment();
                }
            }
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-OpenCL S-004] Tier-1 Native CPU BIOMES batch fallback failed for {} chunks", count, ex);
        }
        return new WaveResult(flags, 0L, 0L, 0L);
    }

    private WaveResult delegateUnhandledTerrainToNativeCpu(
        final @Nullable WorldGenContext context,
        final List<TerrainTask> tasks,
        final boolean[] flags
    ) {
        final NativeCpuTerrainAccelerator cpuDelegate = this.hybridCpuDelegate;
        if (cpuDelegate == null || this.closed.get()) {
            return new WaveResult(flags, 0L, 0L, 0L);
        }
        final List<TerrainTask> unhandled = new ArrayList<>();
        final int[] unhandledIdx = new int[tasks.size()];
        int count = 0;
        for (int i = 0; i < tasks.size(); i++) {
            if (!flags[i]) {
                unhandled.add(tasks.get(i));
                unhandledIdx[count++] = i;
            }
        }
        if (count == 0) {
            return new WaveResult(flags, 0L, 0L, 0L);
        }
        try {
            final WaveResult cpuRes = cpuDelegate.accelerateTerrain(context, unhandled);
            for (int j = 0; j < count; j++) {
                if (cpuRes.isHandled(j)) {
                    flags[unhandledIdx[j]] = true;
                    this.nativeCpuFallbackChunks.increment();
                    this.hybridCpuTerrainChunks.increment();
                }
            }
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-OpenCL S-004] Tier-1 Native CPU TERRAIN batch fallback failed for {} chunks", count, ex);
        }
        return new WaveResult(flags, 0L, 0L, 0L);
    }

    private static boolean isEligibleForGpuVolume(final TerrainTask task) {
        if (!task.blender().isEmpty()) {
            return false;
        }
        final DensityVolume volume = task.volume();
        if (volume.sizeX() != 16 || volume.sizeZ() != 16 || volume.sizeY() <= 0 || (volume.sizeY() & 15) != 0) {
            return false;
        }
        return volume.stepBlockX() == 1 && volume.stepBlockY() == 1 && volume.stepBlockZ() == 1;
    }

    static boolean isEligibleForGpuSectionFill(final TerrainTask task) {
        if (task.settings().aquifers().isPresent()) {
            return false;
        }
        if (task.beardifier() != null && task.beardifier() != Beardifier.EMPTY) {
            return false;
        }
        return isEligibleForGpuVolume(task);
    }

    private List<CompletableFuture<Boolean>> dispatchPreparedTerrainWaveBatchAsync(final List<PreparedTerrainTask> preparedBatch) {
        final int n = preparedBatch.size();
        if (n == 0 || !isGpuReady()) {
            final List<CompletableFuture<Boolean>> results = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                results.add(CompletableFuture.completedFuture(Boolean.FALSE));
            }
            this.cpuFallbackChunks.add(n);
            return results;
        }
        // Hybrid Native-CPU + GPU dispatch (goldleaf-ADR-029 §2, goldleaf-ADR-053): offload sparse
        // waves (< gpu-min-wave-size) or spillover asynchronously onto nativeCpuSpilloverExecutor so
        // waveDispatchExecutor, hostApplyExecutor, and WorldgenWaveCoalescer#inFlightWaves stay unblocked.
        final ExecutorService spillover = this.nativeCpuSpilloverExecutor;
        if (this.hybridCpuDelegate != null && spillover != null) {
            final HybridWorldgenDispatcher.DispatchDecision decision = HybridWorldgenDispatcher.decide(
                HybridWorldgenDispatcher.Policy.fromConfig(),
                n,
                true,
                GoldLeafOpenClBridge.deviceIsUnifiedMemory(this.deviceIndex),
                this.terrainWaveCoalescer.inFlightWaves() > 1,
                true
            );
            if (decision.tier() == HybridWorldgenDispatcher.ExecutionTier.TIER_1_NATIVE_CPU) {
                final List<TerrainTask> hybridTasks = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    hybridTasks.add(preparedBatch.get(i).task());
                }
                final NativeCpuTerrainAccelerator cpuDelegate = this.hybridCpuDelegate;
                return dispatchHybridCpuTerrainWaveAsync(
                    hybridTasks,
                    task -> cpuDelegate.accelerateTerrain(null, List.of(task)).isHandled(0),
                    task -> task.chunk().getPos(),
                    spillover,
                    this.closed,
                    this.hybridCpuTerrainChunks,
                    "GoldLeaf-OpenCL"
                );
            }
        }
        final TerrainTask first = preparedBatch.get(0).task();
        final ParityMode mode = parityMode();
        if (!isGpuSurfaceActive(mode, GoldLeafConfig.get()) && first.region() != null) {
            final CompiledVanillaSurfaceKernel vanillaSurface = getOrScheduleVanillaSurfaceKernel(first, mode);
            if (vanillaSurface != null
                && vanillaSurface.terrainKernel().hasLiveGpuKernel()
                && vanillaSurface.surfaceKernel().hasLiveGpuKernel()) {
                return dispatchVanillaSurfaceWaveBatchAsync(preparedBatch, vanillaSurface);
            }
        }
        final List<TerrainTask> rawBatch = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            rawBatch.add(preparedBatch.get(i).task());
        }
        return dispatchTerrainWaveBatchAsync(rawBatch);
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

        final TerrainTask first = batch.get(0);
        final ParityMode mode = parityMode();
        if (isGpuSurfaceActive(mode, GoldLeafConfig.get())) {
            return dispatchTerrainSurfaceWaveBatchAsync(batch, mode);
        }
        // Vanilla-exact fused GPU TERRAIN + MaterialRule (buildSurface) when compiled & region halo is available
        if (first.region() != null) {
            final CompiledVanillaSurfaceKernel vanillaSurface = getOrScheduleVanillaSurfaceKernel(first, mode);
            if (vanillaSurface != null
                && vanillaSurface.terrainKernel().hasLiveGpuKernel()
                && vanillaSurface.surfaceKernel().hasLiveGpuKernel()) {
                final List<PreparedTerrainTask> wrapped = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    wrapped.add(new PreparedTerrainTask(batch.get(i), null, null));
                }
                return dispatchVanillaSurfaceWaveBatchAsync(wrapped, vanillaSurface);
            }
        }
        if (first.settings().aquifers().isPresent()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        final CompletableFuture<@Nullable CompiledDensityKernel> kernelFuture =
            getOrScheduleRouterKernelFuture(first, mode);
        if (!kernelFuture.isDone()) {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final boolean requireAccel = cfg != null && cfg.worldgen != null && cfg.worldgen.requireAccelerator;
            if (!requireAccel) {
                this.cpuFallbackChunks.add(n);
                return results;
            }
            return deferWaveUntilKernelReady(batch, kernelFuture, compiled ->
                dispatchTerrainWaveBatchWithKernelAsync(batch, compiled)
            );
        }
        final CompiledDensityKernel compiled = kernelFuture.getNow(null);
        if (compiled == null || !compiled.hasLiveGpuKernel()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        return dispatchTerrainWaveBatchWithKernelAsync(batch, compiled);
    }

    private List<CompletableFuture<Boolean>> dispatchTerrainWaveBatchWithKernelAsync(
        final List<TerrainTask> batch,
        final CompiledDensityKernel compiled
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
            if (isEligibleForGpuSectionFill(task)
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

        if (!this.gpuCircuitBreaker.tryAcquireGpu()) {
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
            this.gpuCircuitBreaker.recordSuccess();
        } catch (final RuntimeException ex) {
            lease.releaseAll();
            if (!this.gpuCircuitBreaker.recordFailure("terrain-wave", ex)) {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] GPU wave dispatch failed for {} chunks; falling back to CPU", waveSize, ex);
            }
            this.cpuFallbackChunks.add(n);
            return results;
        }

        this.coalescedWaves.increment();
        this.gpuAcceleratedChunks.add(waveSize);
        if (waveSize < n) {
            this.cpuFallbackChunks.add(n - waveSize);
        }
        this.totalGpuKernelNanos.add(stats.gpuKernelNanos());
        this.totalReadbackNanos.add(stats.readbackNanos());

        final long totalAccel = this.gpuAcceleratedChunks.sum();
        if (totalAccel == waveSize || (totalAccel % 128L) < waveSize) {
            logTelemetrySummary("progress");
        }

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
                            "[GoldLeaf-OpenCL S-004] Parallel terrain hostApply failed for chunk {}; falling back to CPU",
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
                LOGGER.warn(
                    "[GoldLeaf-OpenCL S-004] hostApplyExecutor rejected terrain chunk {}; falling back to CPU",
                    task.chunk().getPos(),
                    ex
                );
                this.cpuFallbackChunks.increment();
                chunkFuture.complete(Boolean.FALSE);
            }
        }
        return results;
    }

    private List<CompletableFuture<Boolean>> dispatchTerrainSurfaceWaveBatchAsync(
        final List<TerrainTask> batch,
        final ParityMode mode
    ) {
        final int n = batch.size();
        final List<CompletableFuture<Boolean>> results = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            results.add(CompletableFuture.completedFuture(Boolean.FALSE));
        }
        final TerrainTask first = batch.get(0);
        final CompletableFuture<@Nullable CompiledDensityKernel> kernelFuture =
            getOrScheduleRouterSurfaceKernelFuture(first, mode);
        if (!kernelFuture.isDone()) {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final boolean requireAccel = cfg != null && cfg.worldgen != null && cfg.worldgen.requireAccelerator;
            if (!requireAccel) {
                this.cpuFallbackChunks.add(n);
                return results;
            }
            return deferWaveUntilKernelReady(batch, kernelFuture, compiled ->
                dispatchTerrainSurfaceWaveBatchWithKernelAsync(batch, compiled)
            );
        }
        final CompiledDensityKernel compiled = kernelFuture.getNow(null);
        if (compiled == null || !compiled.hasLiveGpuKernel()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        return dispatchTerrainSurfaceWaveBatchWithKernelAsync(batch, compiled);
    }

    private List<CompletableFuture<Boolean>> dispatchTerrainSurfaceWaveBatchWithKernelAsync(
        final List<TerrainTask> batch,
        final CompiledDensityKernel compiled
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
        final int minBlockY = firstVol.minBlockY();
        final int seaLevel = settings.seaLevel();
        final int deepFluidY = Math.min(-54, seaLevel);

        final List<Integer> eligibleIndices = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final TerrainTask task = batch.get(i);
            final DensityVolume vol = task.volume();
            if (isEligibleForGpuSectionFill(task)
                && (vol.sizeY() >>> 4) == sectionCount
                && vol.minBlockY() == minBlockY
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

        if (!this.gpuCircuitBreaker.tryAcquireGpu()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }
        CompactSurfaceWritebackBuffer surfaceBuf = this.surfaceBufferPool.pollFirst();
        if (surfaceBuf == null) {
            surfaceBuf = new CompactSurfaceWritebackBuffer(Math.max(waveSize * sectionCount, 24 * 24));
        } else {
            surfaceBuf.ensureCapacity(waveSize, sectionCount);
        }

        final DispatchStats stats;
        try {
            stats = executeSurfaceSectionFill4BitBatch(
                compiled,
                originsXyz4,
                waveSize,
                sectionCount,
                seaLevel,
                deepFluidY,
                minBlockY,
                surfaceBuf
            );
            this.gpuCircuitBreaker.recordSuccess();
        } catch (final RuntimeException ex) {
            returnSurfaceBuffer(surfaceBuf);
            if (!this.gpuCircuitBreaker.recordFailure("surface4bit-wave", ex)) {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Fused GPU surface wave dispatch failed for {} chunks; falling back to CPU", waveSize, ex);
            }
            this.cpuFallbackChunks.add(n);
            return results;
        }

        this.coalescedWaves.increment();
        this.gpuAcceleratedChunks.add(waveSize);
        if (waveSize < n) {
            this.cpuFallbackChunks.add(n - waveSize);
        }
        this.totalGpuKernelNanos.add(stats.gpuKernelNanos());
        this.totalReadbackNanos.add(stats.readbackNanos());

        final CompactSurfaceWritebackBuffer leasedBuf = surfaceBuf;
        final AtomicInteger remaining = new AtomicInteger(waveSize);
        final net.minecraft.world.level.block.state.BlockState[] palette16 =
            CompactSurfaceWritebackApplier.defaultOverworldPalette16();
        for (int k = 0; k < waveSize; k++) {
            final int chunkIndexInWave = k;
            final int origIdx = eligibleIndices.get(k);
            final TerrainTask task = batch.get(origIdx);
            final CompletableFuture<Boolean> chunkFuture = new CompletableFuture<>();
            results.set(origIdx, chunkFuture);
            try {
                this.hostApplyExecutor.execute(() -> {
                    final long applyStart = System.nanoTime();
                    try {
                        CompactSurfaceWritebackApplier.applyToChunk(
                            leasedBuf,
                            chunkIndexInWave,
                            sectionCount,
                            minBlockY,
                            task.chunk(),
                            palette16
                        );
                        markSurfaceApplied(task.chunk());
                        this.totalHostApplyNanos.add(System.nanoTime() - applyStart);
                        chunkFuture.complete(Boolean.TRUE);
                    } catch (final Throwable ex) {
                        if (ex instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn(
                            "[GoldLeaf-OpenCL S-004] Parallel surface hostApply failed for chunk {}; falling back to CPU",
                            task.chunk().getPos(),
                            ex
                        );
                        this.cpuFallbackChunks.increment();
                        chunkFuture.complete(Boolean.FALSE);
                    } finally {
                        if (remaining.decrementAndGet() == 0) {
                            returnSurfaceBuffer(leasedBuf);
                        }
                    }
                });
            } catch (final RejectedExecutionException ex) {
                if (remaining.decrementAndGet() == 0) {
                    returnSurfaceBuffer(leasedBuf);
                }
                LOGGER.warn(
                    "[GoldLeaf-OpenCL S-004] hostApplyExecutor rejected surface chunk {}; falling back to CPU",
                    task.chunk().getPos(),
                    ex
                );
                this.cpuFallbackChunks.increment();
                chunkFuture.complete(Boolean.FALSE);
            }
        }
        return results;
    }

    private void returnSurfaceBuffer(final CompactSurfaceWritebackBuffer buf) {
        if (!this.closed.get() && this.surfaceBufferPool.size() < CompactSectionWritebackBufferPool.DEFAULT_MAX_POOLED_BUFFERS) {
            this.surfaceBufferPool.offerFirst(buf);
        }
    }

    private List<CompletableFuture<Boolean>> deferWaveUntilKernelReady(
        final List<TerrainTask> batch,
        final CompletableFuture<@Nullable CompiledDensityKernel> kernelFuture,
        final java.util.function.Function<CompiledDensityKernel, List<CompletableFuture<Boolean>>> dispatcher
    ) {
        final int n = batch.size();
        final List<CompletableFuture<Boolean>> deferred = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            deferred.add(new CompletableFuture<>());
        }
        kernelFuture.whenCompleteAsync((compiled, err) -> {
            if (err != null || compiled == null || !compiled.hasLiveGpuKernel()) {
                this.cpuFallbackChunks.add(n);
                for (final CompletableFuture<Boolean> f : deferred) {
                    f.complete(Boolean.FALSE);
                }
                return;
            }
            final List<CompletableFuture<Boolean>> dispatched;
            try {
                dispatched = dispatcher.apply(compiled);
            } catch (final RuntimeException ex) {
                LOGGER.warn(
                    "[GoldLeaf-OpenCL S-004] Deferred GPU terrain wave dispatch failed for {} chunks; falling back to CPU",
                    n,
                    ex
                );
                this.cpuFallbackChunks.add(n);
                for (final CompletableFuture<Boolean> f : deferred) {
                    f.complete(Boolean.FALSE);
                }
                return;
            }
            for (int i = 0; i < n; i++) {
                final CompletableFuture<Boolean> target = deferred.get(i);
                final CompletableFuture<Boolean> source = i < dispatched.size() ? dispatched.get(i) : null;
                if (source == null) {
                    target.complete(Boolean.FALSE);
                } else {
                    source.whenComplete((val, dispatchErr) -> {
                        if (dispatchErr != null) {
                            LOGGER.warn(
                                "[GoldLeaf-OpenCL S-004] Deferred GPU chunk future failed; falling back to CPU",
                                dispatchErr
                            );
                            target.complete(Boolean.FALSE);
                        } else {
                            target.complete(Boolean.TRUE.equals(val));
                        }
                    });
                }
            }
        }, this.waveDispatchExecutor).exceptionally(ex -> {
            LOGGER.warn(
                "[GoldLeaf-OpenCL S-004] Deferred GPU terrain wave scheduling failed for {} chunks; falling back to CPU",
                n,
                ex
            );
            this.cpuFallbackChunks.add(n);
            for (final CompletableFuture<Boolean> f : deferred) {
                f.complete(Boolean.FALSE);
            }
            return null;
        });
        return deferred;
    }

    private CompletableFuture<@Nullable CompiledDensityKernel> getOrScheduleRouterSurfaceKernelFuture(
        final TerrainTask sampleTask,
        final ParityMode mode
    ) {
        final String dimId = sampleTask.level().dimension().identifier().toString();
        final String routerKey = dimId + ":" + sampleTask.level().getSeed()
            + ":" + System.identityHashCode(sampleTask.noiseRouter()) + ":" + mode.name() + ":surface4bit";
        return this.routerSurfaceFillKernels.computeIfAbsent(
            routerKey,
            ignored -> CompletableFuture.supplyAsync(() -> {
                final String moduleName = "goldleaf_" + dimId.replace(':', '_').replace('/', '_') + "_surface";
                final OpenClBackendEmitter.DensityVolumeProgram program = lowerFusedSurfaceFillProgram(
                    sampleTask.noiseRouter().finalDensity(),
                    sampleTask.randomState().paper$compileContext(),
                    moduleName,
                    mode
                );
                if (program == null) {
                    return null;
                }
                return compileProgramBlocking(program, mode);
            }, this.compilerExecutor).exceptionally(ex -> {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Async fused surface kernel compile failed for dimension '{}'", dimId, ex);
                return null;
            })
        );
    }

    private CompletableFuture<@Nullable CompiledDensityKernel> getOrScheduleRouterKernelFuture(
        final TerrainTask sampleTask,
        final ParityMode mode
    ) {
        final String dimId = sampleTask.level().dimension().identifier().toString();
        final String routerKey = dimId + ":" + sampleTask.level().getSeed()
            + ":" + System.identityHashCode(sampleTask.noiseRouter()) + ":" + mode.name();
        return this.routerSectionFillKernels.computeIfAbsent(
            routerKey,
            ignored -> CompletableFuture.supplyAsync(() -> {
                final long startNs = System.nanoTime();
                LOGGER.info(
                    "[GoldLeaf-OpenCL] Starting async IR lowering + OpenCL compile for dimension '{}' (mode={})...",
                    dimId,
                    mode
                );
                final String moduleName = "goldleaf_" + dimId.replace(':', '_').replace('/', '_') + "_terrain";
                final DensityFunctionIrLowerer.SplitLoweringResult lowered = DensityFunctionIrLowerer.lowerSplitForSectionFill(
                    sampleTask.noiseRouter().finalDensity(),
                    sampleTask.randomState().paper$compileContext(),
                    moduleName
                );
                if (!lowered.isSupported() || lowered.module() == null) {
                    LOGGER.info(
                        "[GoldLeaf-OpenCL] Dimension '{}' finalDensity not GPU-lowerable ({}); keeping on CPU.",
                        dimId,
                        lowered.unsupportedReason()
                    );
                    return null;
                }
                final double lowerMs = (System.nanoTime() - startNs) / 1_000_000.0;
                final long emitStartNs = System.nanoTime();
                final OpenClBackendEmitter.DensityVolumeProgram program = optimizeAndEmitSectionFill(
                    lowered.module(),
                    lowered.coarseSpec(),
                    mode
                );
                final double emitMs = (System.nanoTime() - emitStartNs) / 1_000_000.0;
                final String coarseDesc = lowered.coarseSpec() != null
                    ? (lowered.coarseSpec().gridSizeXz() + "x" + lowered.coarseSpec().gridSizeY() + "x"
                        + lowered.coarseSpec().gridSizeXz() + " ch=" + lowered.coarseSpec().coarseFunctionNames().size())
                    : "dense";
                LOGGER.info(
                    "[GoldLeaf-OpenCL] Dimension '{}' lowered ({} ms) + emitted OpenCL ({} ms, {} chars, coarse={}, nodes={}, dedup={}, octaves={}, lutWords={}, digest={}..); compiling on GPU...",
                    dimId,
                    String.format(Locale.ROOT, "%.1f", lowerMs),
                    String.format(Locale.ROOT, "%.1f", emitMs),
                    program.sourceCode().length(),
                    coarseDesc,
                    lowered.loweredNodes(),
                    lowered.deduplicatedNodes(),
                    lowered.noiseOctaves(),
                    program.spilledLutWords().length,
                    program.kernelDigestSha256().substring(0, Math.min(12, program.kernelDigestSha256().length()))
                );
                final long buildStartNs = System.nanoTime();
                final CompiledDensityKernel compiled = compileProgramBlocking(program, mode);
                final double buildMs = (System.nanoTime() - buildStartNs) / 1_000_000.0;
                final double totalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                LOGGER.info(
                    "[GoldLeaf-OpenCL] Dimension '{}' GPU kernel ready in {} ms (build/load={} ms, mode={}, digest={}..)",
                    dimId,
                    String.format(Locale.ROOT, "%.1f", totalMs),
                    String.format(Locale.ROOT, "%.1f", buildMs),
                    mode,
                    program.kernelDigestSha256().substring(0, Math.min(12, program.kernelDigestSha256().length()))
                );
                return compiled;
            }, this.compilerExecutor).exceptionally(ex -> {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Async kernel lowering/compile failed for dimension '{}'", dimId, ex);
                return null;
            })
        );
    }

    private String formatVramStageTimingsSummary() {
        final StringBuilder sb = new StringBuilder();
        for (final CompletableFuture<@Nullable CompiledVanillaSurfaceKernel> fut : this.routerVanillaSurfaceKernels.values()) {
            if (!fut.isDone() || fut.isCompletedExceptionally()) {
                continue;
            }
            final CompiledVanillaSurfaceKernel k = fut.getNow(null);
            if (k == null || !k.hasLiveVramStageProgram()) {
                continue;
            }
            final GoldLeafOpenClBridge.VramStageTiming[] timings = k.vramStageProgram().readStageTimings();
            for (final GoldLeafOpenClBridge.VramStageTiming t : timings) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(t.name())
                    .append('=')
                    .append(String.format(Locale.ROOT, "%.2fms", t.totalGpuNanos() / 1_000_000.0));
            }
        }
        return sb.toString();
    }

    public void logTelemetrySummary(final String phase) {
        final long waves = this.coalescedWaves.sum();
        final long accel = this.gpuAcceleratedChunks.sum();
        final long fallback = this.cpuFallbackChunks.sum();
        final double avgWave = waves == 0L ? 0.0 : (double) accel / (double) waves;
        final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena activeArena =
            dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global();
        final long dmaBytes = activeArena.totalDmaBytesTransferred();
        final long rawBytes = activeArena.totalUncompactedSlotBytes();
        final double dmaRatio = dmaBytes > 0L ? ((double) rawBytes / (double) dmaBytes) : 0.0;
        final long gpuHeadroomBytes = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.effectiveGpuWriterHeadroomBytes();
        final long reservedOffHeapBytes = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.totalReservedOffHeapBytes();
        final long globalOffHeapCapBytes = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.effectiveGlobalOffHeapBudgetBytes();
        final String offHeapCapStr = globalOffHeapCapBytes == Long.MAX_VALUE
            ? "unbounded"
            : String.format(Locale.ROOT, "%.1f", globalOffHeapCapBytes / (1024.0 * 1024.0));
        LOGGER.info(
            "[GoldLeaf-OpenCL] Telemetry ({}): waves={}, gpuChunks={}, cpuFallback={}, nativeCpuFallback={}, hybridCpu={}, offHeapSpills={}, spilloverThreads={}, surfSpecialFallback={}, gpuCarved={}, carverOverflow={}, avgChunksPerWave={}, gpuKernel={}ms, readback={}ms, hostApply={}ms, zeroCopyDma=[dmaMiB={}, rawMiB={}, ratio={}x, activatedSec={}, slabsAlloc={}, slabsRecycled={}, retSlabs={}, livePinnedMiB={}, tailRetries={}, gpuHeadroomMiB={}, offHeapResMiB={}/{}], biomePrime=[sub={}, hitReady={}, hitInFlight={}, evict={}], fusedPrime=[sub={}, hitReady={}, hitInFlight={}, evict={}], oreBatches={}, oreVeins={}, oreVoxels={}, oreKern={}ms, oreRead={}ms, oreOverflow={}, oreProf=[{}], light=[{}, vramLightAttached={}], vramStages=[{}]",
            phase,
            waves,
            accel,
            fallback,
            this.nativeCpuFallbackChunks.sum(),
            this.hybridCpuTerrainChunks.sum(),
            this.gpuWaveOffHeapSpills.sum(),
            this.nativeCpuSpilloverThreadCount,
            this.surfaceSpecialFallbackChunks.sum(),
            this.gpuCarvedChunks.sum(),
            this.carverOverflowFallbackChunks.sum(),
            String.format(Locale.ROOT, "%.2f", avgWave),
            String.format(Locale.ROOT, "%.2f", this.totalGpuKernelNanos.sum() / 1_000_000.0),
            String.format(Locale.ROOT, "%.2f", this.totalReadbackNanos.sum() / 1_000_000.0),
            String.format(Locale.ROOT, "%.2f", this.totalHostApplyNanos.sum() / 1_000_000.0),
            String.format(Locale.ROOT, "%.2f", dmaBytes / (1024.0 * 1024.0)),
            String.format(Locale.ROOT, "%.2f", rawBytes / (1024.0 * 1024.0)),
            String.format(Locale.ROOT, "%.2f", dmaRatio),
            activeArena.totalZeroCopySectionsActivated(),
            activeArena.totalSlabsAllocated(),
            activeArena.totalSlabsRecycled(),
            activeArena.retiredLiveSlabCount(),
            String.format(Locale.ROOT, "%.2f", activeArena.livePinnedBytes() / (1024.0 * 1024.0)),
            this.gpuCompactStreamRetries.sum(),
            String.format(Locale.ROOT, "%.1f", gpuHeadroomBytes / (1024.0 * 1024.0)),
            String.format(Locale.ROOT, "%.1f", reservedOffHeapBytes / (1024.0 * 1024.0)),
            offHeapCapStr,
            this.biomePrimedSubmitted.sum(),
            this.biomePrimedHitsReady.sum(),
            this.biomePrimedHitsInFlight.sum(),
            this.primedBiomeCache.evictedCount(),
            this.fusedPrimeSubmitted.sum(),
            this.fusedPrimeTerrainHitsReady.sum(),
            this.fusedPrimeTerrainHitsInFlight.sum(),
            this.primedTerrainCache.evictedCount(),
            this.orePlacementEngine.gpuBatches(),
            this.orePlacementEngine.gpuVeins(),
            this.orePlacementEngine.gpuVoxels(),
            String.format(Locale.ROOT, "%.2f", this.orePlacementEngine.gpuKernelNanos() / 1_000_000.0),
            String.format(Locale.ROOT, "%.2f", this.orePlacementEngine.gpuReadbackNanos() / 1_000_000.0),
            this.orePlacementEngine.cpuOverflowFallbackVeins(),
            this.orePlacementEngine.profileBreakdown(),
            this.lightEngine.telemetrySummary(),
            this.vramLightAttachedChunks.sum(),
            formatVramStageTimingsSummary()
        );
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            VANILLA_WAVE_SCRATCH.remove();
            this.terrainWaveCoalescer.close();
            this.biomeWaveCoalescer.close();
            this.fusedPrimeWaveCoalescer.close();
            if (this.gpuAcceleratedChunks.sum() > 0L || this.cpuFallbackChunks.sum() > 0L) {
                logTelemetrySummary("shutdown");
            }
            for (final CompletableFuture<@Nullable CompiledVanillaSurfaceKernel> fut : this.routerVanillaSurfaceKernels.values()) {
                if (fut.isDone() && !fut.isCompletedExceptionally()) {
                    final CompiledVanillaSurfaceKernel k = fut.getNow(null);
                    if (k != null && k.vramStageProgram() != null) {
                        k.vramStageProgram().close();
                    }
                }
            }
            this.inFlightCompiles.clear();
            this.routerSectionFillKernels.clear();
            this.routerSurfaceFillKernels.clear();
            this.routerVanillaSurfaceKernels.clear();
            this.routerBiomeKernels.clear();
            this.routerBiomeRTreeKernels.clear();
            this.primedBiomeCache.clear();
            this.primedTerrainCache.clear();
            this.prelimCornerCache.clear();
            this.surfaceAppliedChunks.clear();
            this.carverAppliedChunks.clear();
            this.surfaceBufferPool.clear();
            this.vanillaSurfaceBufferPool.clear();
            this.waveDispatchExecutor.shutdownNow();
            this.biomeDispatchExecutor.shutdownNow();
            this.hostApplyExecutor.shutdownNow();
            if (this.ownsNativeCpuSpilloverExecutor && this.nativeCpuSpilloverExecutor != null) {
                this.nativeCpuSpilloverExecutor.shutdownNow();
            }
            this.terrainContinuationExecutor.shutdownNow();
            this.compilerExecutor.shutdownNow();
            awaitExecutorTermination(this.waveDispatchExecutor, 250L);
            awaitExecutorTermination(this.hostApplyExecutor, 250L);
            if (this.ownsNativeCpuSpilloverExecutor && this.nativeCpuSpilloverExecutor != null) {
                awaitExecutorTermination(this.nativeCpuSpilloverExecutor, 250L);
            }
            awaitExecutorTermination(this.compilerExecutor, 250L);
            if (this.ownsHybridCpuDelegate && this.hybridCpuDelegate != null) {
                this.hybridCpuDelegate.close();
            }
            this.lightEngine.close();
            this.orePlacementEngine.close();
            this.writebackBufferPool.close();
            this.kernelCache.close();
        }
    }

    private static void awaitExecutorTermination(final ExecutorService executor, final long timeoutMs) {
        try {
            executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private OpenClBackendEmitter.DensityVolumeProgram optimizeAndEmit(
        final BytecodeConceptIr.ConceptModule lifted,
        final ParityMode parityMode
    ) {
        if (!lifted.unmappedReasons().isEmpty()) {
            LOGGER.warn(
                "[GoldLeaf-IR S-004] Lifted module '{}' reported {} unmapped construct(s): {}",
                lifted.moduleName(),
                lifted.unmappedReasons().size(),
                lifted.unmappedReasons()
            );
        }
        final ConceptBackendEmitter.GpuExactArithmeticMode arithmeticMode = selectArithmeticMode(parityMode);
        final ConceptBackendEmitter.EmitOptions emitOptions = ConceptBackendEmitter.EmitOptions.of(
            arithmeticMode,
            ConceptBackendEmitter.BatchLayout.DENSITY_VOLUME_BATCH_F32
        );
        final BytecodeConceptIr.ConceptModule optimized = ConceptOptimizerPass.optimize(lifted, emitOptions);
        return this.openClEmitter.emitDensityVolumeBatchProgram(optimized, emitOptions);
    }

    private OpenClBackendEmitter.DensityVolumeProgram optimizeAndEmitSectionFill(
        final BytecodeConceptIr.ConceptModule lifted,
        final OpenClBackendEmitter.@Nullable CoarseInterpSpec coarseSpec,
        final ParityMode parityMode
    ) {
        if (!lifted.unmappedReasons().isEmpty()) {
            LOGGER.warn(
                "[GoldLeaf-IR S-004] Lifted module '{}' reported {} unmapped construct(s): {}",
                lifted.moduleName(),
                lifted.unmappedReasons().size(),
                lifted.unmappedReasons()
            );
        }
        final ConceptBackendEmitter.GpuExactArithmeticMode arithmeticMode = selectArithmeticMode(parityMode);
        final ConceptBackendEmitter.EmitOptions emitOptions = ConceptBackendEmitter.EmitOptions.of(
            arithmeticMode,
            ConceptBackendEmitter.BatchLayout.SECTION_PALETTE_FILL_U2
        );
        final BytecodeConceptIr.ConceptModule optimized = ConceptOptimizerPass.optimize(lifted, emitOptions);
        if (coarseSpec != null) {
            return this.openClEmitter.emitInterpolatedSectionPaletteFillProgram(optimized, emitOptions, coarseSpec);
        }
        return this.openClEmitter.emitSectionPaletteFillProgram(optimized, emitOptions);
    }

    ConceptBackendEmitter.GpuExactArithmeticMode selectArithmeticMode(final ParityMode parityMode) {
        return switch (parityMode) {
            case FAST -> ConceptBackendEmitter.GpuExactArithmeticMode.DOWNCAST_FP32;
            case VANILLA_EXACT -> ConceptBackendEmitter.GpuExactArithmeticMode.INT64_Q32_FP32;
            case VANILLA_EXACT_FP64 -> {
                if (isGpuReady() && !GoldLeafOpenClBridge.deviceSupportsFp64(this.deviceIndex)) {
                    yield ConceptBackendEmitter.GpuExactArithmeticMode.INT64_Q32_FP32;
                }
                yield ConceptBackendEmitter.GpuExactArithmeticMode.NATIVE_FP64;
            }
        };
    }

    public DispatchStats executeVanillaSurfaceU8Batch(
        final CompiledDensityKernel terrainKernel,
        final CompiledDensityKernel surfaceKernel,
        final CompiledDensityKernel packKernel,
        final @Nullable CompiledDensityKernel carverMaskKernel,
        final @Nullable CompiledDensityKernel carverKernel,
        final @Nullable CompiledDensityKernel featureKernel,
        final int[] originsXyz4,
        final byte[] biomesHalo,
        final float[] prelimCorners4,
        final int[] beardMeta2,
        final int[] beardItems8,
        final int beardItemCount,
        final int @Nullable [] carverMeta,
        final int @Nullable [] carverMasks,
        final int carvedChunkCount,
        final int wordsPerCol,
        final int minCarveY,
        final int maxCarveY,
        final int batchCount,
        final int sectionCount,
        final int seaLevel,
        final int deepFluidY,
        final int minBlockY,
        final long biomeZoomSeed,
        final CompactVanillaSurfaceWritebackBuffer outBuffer,
        final byte[] outChunkFlags,
        final int @Nullable [] outCarverEvents,
        final int @Nullable [] outCarverCounts
    ) {
        Objects.requireNonNull(terrainKernel, "terrainKernel");
        Objects.requireNonNull(surfaceKernel, "surfaceKernel");
        Objects.requireNonNull(packKernel, "packKernel");
        Objects.requireNonNull(outBuffer, "outBuffer");
        final GoldLeafOpenClBridge.CompiledKernel tGpu = terrainKernel.gpuKernel();
        final GoldLeafOpenClBridge.CompiledKernel sGpu = surfaceKernel.gpuKernel();
        final GoldLeafOpenClBridge.CompiledKernel pGpu = packKernel.gpuKernel();
        final GoldLeafOpenClBridge.CompiledKernel cmGpu = carverMaskKernel != null ? carverMaskKernel.gpuKernel() : null;
        final GoldLeafOpenClBridge.CompiledKernel cGpu = carverKernel != null ? carverKernel.gpuKernel() : null;
        final GoldLeafOpenClBridge.CompiledKernel fGpu = featureKernel != null ? featureKernel.gpuKernel() : null;
        if (tGpu == null || tGpu.isClosed() || sGpu == null || sGpu.isClosed() || pGpu == null || pGpu.isClosed()
            || (carverMaskKernel != null && (cmGpu == null || cmGpu.isClosed()))
            || (carverKernel != null && (cGpu == null || cGpu.isClosed()))
            || (featureKernel != null && (fGpu == null || fGpu.isClosed()))) {
            throw new IllegalStateException("GPU vanilla surface kernel tuple is unavailable");
        }
        outBuffer.ensureCapacity(batchCount, sectionCount);
        final long[] timings = new long[2];
        final int err = tGpu.dispatchVanillaSurfaceU8Batch(
            sGpu,
            pGpu,
            cmGpu,
            cGpu,
            fGpu,
            originsXyz4,
            biomesHalo,
            prelimCorners4,
            beardMeta2,
            beardItems8,
            beardItemCount,
            carverMeta,
            carverMasks,
            carvedChunkCount,
            wordsPerCol,
            minCarveY,
            maxCarveY,
            batchCount,
            sectionCount,
            seaLevel,
            deepFluidY,
            minBlockY,
            biomeZoomSeed,
            outBuffer.voxelsDirectBuffer(),
            outBuffer.metaDirectBuffer(),
            outBuffer.heightmapsDirectBuffer(),
            outChunkFlags,
            outCarverEvents,
            outCarverCounts,
            timings
        );
        if (err != 0) {
            throw new IllegalStateException(
                "OpenCL dispatchVanillaSurfaceU8Batch failed (err=" + err + ")"
            );
        }
        outBuffer.setGpuHeightmapsValid(true);
        return new DispatchStats(timings[0], timings[1]);
    }

    static boolean isVanillaOverworldForFeaturePass(
        final TerrainTask sampleTask,
        final net.minecraft.world.level.levelgen.WorldGenerationContext wgCtx
    ) {
        if (!sampleTask.level().dimension().equals(net.minecraft.world.level.Level.OVERWORLD)) {
            return false;
        }
        final NoiseGeneratorSettings settings = sampleTask.settings();
        if (wgCtx.getMinGenY() != -64 || wgCtx.getGenDepth() != 384 || settings.seaLevel() != 63) {
            return false;
        }
        if (!settings.defaultBlock().is(net.minecraft.world.level.block.Blocks.STONE)
            || !settings.defaultFluid().is(net.minecraft.world.level.block.Blocks.WATER)) {
            return false;
        }
        for (final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> b : sampleTask.generator().getBiomeSource().possibleBiomes()) {
            final var keyOpt = b.unwrapKey();
            if (keyOpt.isEmpty() || !"minecraft".equals(keyOpt.get().identifier().getNamespace())) {
                return false;
            }
        }
        return true;
    }

    static String vanillaSurfaceCacheKey(
        final String dimId,
        final long seed,
        final NoiseGeneratorSettings settings,
        final boolean flatBedrock,
        final ParityMode mode
    ) {
        return dimId + ":" + seed
            + ":" + System.identityHashCode(settings)
            + ":" + settings.hashCode()
            + ":" + flatBedrock
            + ":" + mode.name() + ":vanilla_surface_u8_2pass";
    }

    private @Nullable CompiledVanillaSurfaceKernel getOrScheduleVanillaSurfaceKernel(
        final TerrainTask sampleTask,
        final ParityMode mode
    ) {
        final String dimId = sampleTask.level().dimension().identifier().toString();
        final boolean flatBedrock = sampleTask.level().paperConfig().environment.generateFlatBedrock;
        final String key = vanillaSurfaceCacheKey(
            dimId,
            sampleTask.level().getSeed(),
            sampleTask.settings(),
            flatBedrock,
            mode
        );
        final CompletableFuture<@Nullable CompiledVanillaSurfaceKernel> future = this.routerVanillaSurfaceKernels.computeIfAbsent(
            key,
            ignored -> CompletableFuture.supplyAsync(() -> {
                final long startNs = System.nanoTime();
                final String baseName = "goldleaf_" + dimId.replace(':', '_').replace('/', '_') + "_vsurf";
                final net.minecraft.world.level.levelgen.WorldGenerationContext wgCtx =
                    new net.minecraft.world.level.levelgen.WorldGenerationContext(sampleTask.generator(), sampleTask.level());
                final GoldLeafConfig cfg = GoldLeafConfig.get();
                final boolean macroNoise = cfg != null && cfg.worldgen != null && cfg.worldgen.macroNoiseOctaves;
                final boolean gpuCarverMaskOpt = cfg == null || cfg.worldgen == null || cfg.worldgen.gpuCarverMask;
                final boolean vanillaOverworldFeaturesEligible = isVanillaOverworldForFeaturePass(sampleTask, wgCtx);
                final boolean gpuInVramFeaturesOpt = cfg != null && cfg.worldgen != null && cfg.worldgen.gpuInVramFeatures
                    && vanillaOverworldFeaturesEligible;
                final java.util.Set<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> possibleBiomes =
                    sampleTask.generator().getBiomeSource().possibleBiomes();
                final GpuVanillaSurfaceCompiler.CompiledVanillaSurfaceProgram lowered = GpuVanillaSurfaceCompiler.compile(
                    sampleTask.settings(),
                    sampleTask.randomState(),
                    wgCtx,
                    flatBedrock,
                    macroNoise,
                    gpuInVramFeaturesOpt,
                    possibleBiomes,
                    this.openClEmitter,
                    selectArithmeticMode(mode),
                    baseName
                );
                if (lowered == null) {
                    LOGGER.info("[GoldLeaf-OpenCL] Dimension '{}' MaterialRule not GPU-lowerable; using 2-bit terrain + CPU buildSurface.", dimId);
                    return null;
                }
                LOGGER.info(
                    "[GoldLeaf-OpenCL] Compiling 2-pass vanilla-exact GPU TERRAIN+SURFACE for '{}' (terrain={} chars, surface={} chars, blocks={}, biomes={})...",
                    dimId,
                    lowered.terrainProgram().sourceCode().length(),
                    lowered.surfaceProgram().sourceCode().length(),
                    lowered.blockPalette().length,
                    lowered.biomeKeyToId().size()
                );
                final CompiledDensityKernel compiledTerrain = compileProgramBlocking(lowered.terrainProgram(), mode);
                final CompiledDensityKernel compiledSurface = compileProgramBlocking(lowered.surfaceProgram(), mode);
                final CompiledDensityKernel compiledPack = compileProgramBlocking(lowered.packProgram(), mode);
                if (!compiledTerrain.hasLiveGpuKernel() || !compiledSurface.hasLiveGpuKernel() || !compiledPack.hasLiveGpuKernel()) {
                    LOGGER.warn(
                        "[GoldLeaf-OpenCL S-004] Vanilla-exact GPU TERRAIN+SURFACE+PACK clBuildProgram failed for '{}': {}",
                        dimId,
                        GoldLeafOpenClBridge.lastBuildLog()
                    );
                    return null;
                }
                final net.minecraft.world.level.block.state.BlockState[] wgPalette = lowered.blockPalette();
                final dev.leafcraft.goldleaf.storage.GoldLeafPrioritizedLcaDictionary prioDict =
                    dev.leafcraft.goldleaf.storage.GoldLeafPrioritizedLcaDictionary.get();
                final int[] dmaDictIds = new int[256];
                java.util.Arrays.fill(dmaDictIds, -1);
                for (int i = 0; i < wgPalette.length; i++) {
                    final net.minecraft.world.level.block.state.BlockState state = wgPalette[i];
                    final int dictId = prioDict.getOrRegisterBlockDictId(
                        net.minecraft.world.level.block.Block.getId(state),
                        state
                    );
                    if (i < dmaDictIds.length) {
                        dmaDictIds[i] = dictId;
                    }
                }
                final int dictUploadErr = compiledPack.gpuKernel().uploadBlockDictLut(dmaDictIds);
                if (dictUploadErr != 0) {
                    LOGGER.warn(
                        "[GoldLeaf-OpenCL S-004] Failed uploading worldgen block dictionary LUT ({} entries) for '{}' (err={}); continuing with CPU dictionary resolution.",
                        wgPalette.length,
                        dimId,
                        dictUploadErr
                    );
                }
                final java.util.List<net.minecraft.world.level.levelgen.carver.WorldCarver> uniformCarvers =
                    sampleTask.generator().goldleaf$getUniformCarvers();
                final boolean needsCarverKernel = sampleTask.settings().aquifers().isPresent()
                    || uniformCarvers == null
                    || !uniformCarvers.isEmpty();
                CompiledDensityKernel compiledCarver = null;
                if (needsCarverKernel) {
                    final OpenClBackendEmitter.DensityVolumeProgram carverProg = GpuCarverAquiferCompiler.compile(
                        sampleTask.settings(),
                        sampleTask.randomState(),
                        lowered.blockPalette(),
                        this.openClEmitter,
                        selectArithmeticMode(mode),
                        baseName
                    );
                    if (carverProg != null) {
                        final CompiledDensityKernel candidate = compileProgramBlocking(carverProg, mode);
                        if (candidate.hasLiveGpuKernel()) {
                            compiledCarver = candidate;
                        } else {
                            LOGGER.warn(
                                "[GoldLeaf-OpenCL S-004] Vanilla-exact GPU CARVER+AQUIFER clBuildProgram failed for '{}': {}",
                                dimId,
                                GoldLeafOpenClBridge.lastBuildLog()
                            );
                        }
                    }
                }
                if (sampleTask.settings().aquifers().isPresent() && compiledCarver == null) {
                    LOGGER.warn(
                        "[GoldLeaf-OpenCL S-004] Dimension '{}' requires aquifers but GPU CARVER+AQUIFER kernel was unavailable (blocks={}); failing closed to 2-bit terrain + CPU buildSurface.",
                        dimId,
                        lowered.blockPalette().length
                    );
                    return null;
                }
                GpuBiomeRTree.FlattenedRTree flattenedBiomes = null;
                OpenClBackendEmitter.DensityVolumeProgram sharedClimate6Prog = null;
                CompiledDensityKernel compiledBiomeHalo = null;
                net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] rtreeBiomePalette = null;
                if (sampleTask.generator().getBiomeSource() instanceof MultiNoiseBiomeSource multiNoise) {
                    final GpuBiomeRTree.FlattenedRTree candFlat = GpuBiomeRTree.flatten(multiNoise);
                    if (candFlat != null && candFlat.nodeCount() <= MAX_GPU_RTREE_NODES) {
                        flattenedBiomes = candFlat;
                        final NoiseRouter router = sampleTask.settings().noiseRouter();
                        final List<DensityFunction> climate6 = List.of(
                            router.temperature(),
                            router.vegetation(),
                            router.continents(),
                            router.erosion(),
                            router.depth(),
                            router.ridges()
                        );
                        sharedClimate6Prog = lowerFusedBiomeClimateProgram(
                            climate6,
                            sampleTask.randomState().paper$compileContext(),
                            baseName + "cm_biome_",
                            mode
                        );
                        if (sharedClimate6Prog != null) {
                            final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] pal = flattenedBiomes.biomePalette();
                            final byte[] rtreeToSurfMap = new byte[pal.length];
                            for (int bi = 0; bi < pal.length; bi++) {
                                rtreeToSurfMap[bi] = lowered.mapBiomeByte(pal[bi]);
                            }
                            final GpuBiomeRTree.FusedBiomeRTreeProgram haloProg = GpuBiomeRTree.buildFusedHaloProgram(
                                sharedClimate6Prog,
                                flattenedBiomes,
                                rtreeToSurfMap
                            );
                            if (haloProg != null) {
                                final CompiledDensityKernel candidateHalo = compileProgramBlocking(haloProg.program(), mode);
                                if (candidateHalo.hasLiveGpuKernel()) {
                                    compiledBiomeHalo = candidateHalo;
                                    rtreeBiomePalette = pal;
                                } else {
                                    LOGGER.warn(
                                        "[GoldLeaf-OpenCL S-004] Vanilla-exact GPU Stage 0 BIOMES_HALO clBuildProgram failed for '{}' (falling back to CPU halo pack): {}",
                                        dimId,
                                        GoldLeafOpenClBridge.lastBuildLog()
                                    );
                                }
                            }
                        }
                    }
                }
                CompiledDensityKernel compiledCarverMask = null;
                boolean perBiomeCarverMask = false;
                if (compiledCarver != null && gpuCarverMaskOpt) {
                    OpenClBackendEmitter.DensityVolumeProgram maskProg = null;
                    if (uniformCarvers != null && !uniformCarvers.isEmpty()) {
                        maskProg = GpuCarverMaskCompiler.compile(
                            uniformCarvers,
                            sampleTask.level().getSeed(),
                            wgCtx,
                            baseName
                        );
                    } else if (uniformCarvers == null && flattenedBiomes != null && sharedClimate6Prog != null) {
                        final GpuBiomeRTree.FusedBiomeRTreeProgram fused = GpuBiomeRTree.buildFusedProgram(
                            sharedClimate6Prog,
                            flattenedBiomes
                        );
                        if (fused != null) {
                            // MC 26.3: ChunkGenerator#getBiomeGenerationSettings is the sole public accessor for generationSettingsGetter (cf. BiomeFilter).
                            @SuppressWarnings("deprecation")
                            final java.util.function.Function<
                                net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>,
                                Iterable<net.minecraft.core.Holder<net.minecraft.world.level.levelgen.carver.WorldCarver>>
                            > carverLookup = biome -> sampleTask.generator().getBiomeGenerationSettings(biome).getCarvers();
                            maskProg = GpuCarverMaskCompiler.compilePerBiome(
                                fused,
                                carverLookup,
                                sampleTask.level().getSeed(),
                                wgCtx,
                                baseName
                            );
                            perBiomeCarverMask = maskProg != null;
                        }
                    }
                    if (maskProg != null) {
                        final CompiledDensityKernel candidateMask = compileProgramBlocking(maskProg, mode);
                        if (candidateMask.hasLiveGpuKernel()) {
                            compiledCarverMask = candidateMask;
                        } else {
                            LOGGER.warn(
                                "[GoldLeaf-OpenCL S-004] Vanilla-exact GPU CARVER_MASK ({}) clBuildProgram failed for '{}' (falling back to CPU mask): {}",
                                perBiomeCarverMask ? "per-biome" : "uniform",
                                dimId,
                                GoldLeafOpenClBridge.lastBuildLog()
                            );
                        }
                    }
                }
                CompiledDensityKernel compiledFeaturePass = null;
                if (gpuInVramFeaturesOpt && compiledCarver != null) {
                    final OpenClBackendEmitter.DensityVolumeProgram featProg = GpuFeaturePassCompiler.compile(
                        lowered.blockPalette(),
                        lowered.biomeKeyToId(),
                        sampleTask.level().getSeed(),
                        baseName
                    );
                    if (featProg != null) {
                        final CompiledDensityKernel candidateFeat = compileProgramBlocking(featProg, mode);
                        if (candidateFeat.hasLiveGpuKernel()) {
                            compiledFeaturePass = candidateFeat;
                        } else {
                            LOGGER.warn(
                                "[GoldLeaf-OpenCL S-004] GPU Pass 4 FEATURES clBuildProgram failed for '{}' (falling back to CPU features): {}",
                                dimId,
                                GoldLeafOpenClBridge.lastBuildLog()
                            );
                        }
                    }
                }
                CompiledDensityKernel compiledVramLight = null;
                final boolean gpuLightOpt = cfg != null && cfg.worldgen != null && cfg.worldgen.gpuLightEnabled;
                if (gpuLightOpt && sampleTask.level().dimensionType().hasSkyLight()) {
                    final OpenClBackendEmitter.DensityVolumeProgram vramLightProg =
                        GpuLightEngine.buildVramLightProgram(lowered.blockPalette());
                    if (vramLightProg != null) {
                        final CompiledDensityKernel candidateLight = compileProgramBlocking(vramLightProg, mode);
                        if (candidateLight.hasLiveGpuKernel()) {
                            compiledVramLight = candidateLight;
                        } else {
                            LOGGER.warn(
                                "[GoldLeaf-OpenCL S-004] GPU VRAM_LIGHT stage clBuildProgram failed for '{}' (falling back to CPU Starlight): {}",
                                dimId,
                                GoldLeafOpenClBridge.lastBuildLog()
                            );
                        }
                    }
                }
                final GoldLeafOpenClBridge.VramStageProgram vramStageProgram = buildVramStageProgram(
                    this.deviceIndex,
                    compiledBiomeHalo,
                    compiledTerrain,
                    compiledSurface,
                    compiledPack,
                    compiledCarverMask,
                    compiledCarver,
                    sampleTask.settings().aquifers().isPresent(),
                    compiledFeaturePass,
                    compiledVramLight
                );
                if (vramStageProgram != null && vramStageProgram.hasVramLight()) {
                    this.vramLightStageActive = true;
                }
                final double elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0;
                LOGGER.info(
                    "[GoldLeaf-OpenCL] Vanilla-exact GPU {}TERRAIN+SURFACE{}{}{}{}{} kernel ready for '{}' in {} ms (blocks={}, biomes={}, mode={}, macroNoise={}, vramStages={})",
                    compiledBiomeHalo != null ? "BIOMES_HALO+" : "",
                    compiledCarver != null ? "+CARVER" : "",
                    compiledCarverMask != null ? (perBiomeCarverMask ? "+MASK(per-biome)" : "+MASK") : "",
                    compiledFeaturePass != null ? "+FEATURES" : "",
                    compiledVramLight != null ? "+VRAM_LIGHT" : "",
                    vramStageProgram != null ? " [VRAM-Loader]" : "",
                    dimId,
                    String.format(Locale.ROOT, "%.1f", elapsedMs),
                    lowered.blockPalette().length,
                    lowered.biomeKeyToId().size(),
                    mode,
                    macroNoise,
                    vramStageProgram != null ? vramStageProgram.stageCount() : 0
                );
                return new CompiledVanillaSurfaceKernel(
                    compiledBiomeHalo,
                    rtreeBiomePalette,
                    compiledTerrain,
                    compiledSurface,
                    compiledPack,
                    compiledCarverMask,
                    compiledCarver,
                    compiledFeaturePass,
                    compiledVramLight,
                    vramStageProgram,
                    lowered
                );
            }, this.compilerExecutor).exceptionally(ex -> {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Async vanilla-exact GPU surface compile failed for '{}'", dimId, ex);
                return null;
            })
        );
        if (!future.isDone()) {
            return null;
        }
        return future.getNow(null);
    }

    private List<Boolean> dispatchFusedPrimeWaveBatchAsync(final List<FusedPrimeRequest> batch) {
        final int n = batch.size();
        final List<Boolean> results = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            results.add(Boolean.FALSE);
        }
        if (n == 0 || !isGpuReady()) {
            for (final FusedPrimeRequest req : batch) {
                req.biomeFuture().complete(null);
                req.terrainFuture().complete(null);
            }
            return results;
        }
        final FusedPrimeRequest first = batch.get(0);
        final CompiledVanillaSurfaceKernel compiled = first.compiled();
        if (!compiled.hasLiveVramStageProgram()
            || !compiled.vramStageProgram().hasBiomesHalo()
            || !compiled.hasLiveBiomeHaloStage()
            || compiled.rtreeBiomePalette() == null) {
            for (final FusedPrimeRequest req : batch) {
                req.biomeFuture().complete(null);
                req.terrainFuture().complete(null);
            }
            return results;
        }
        final int firstMinY = first.minY();
        final int firstSizeY = first.height();
        final int sectionCount = firstSizeY >>> 4;
        final int qSizeY = sectionCount * 4;
        final List<Integer> eligibleIndices = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final FusedPrimeRequest req = batch.get(i);
            if (req.minY() == firstMinY && req.height() == firstSizeY && req.compiled() == compiled) {
                eligibleIndices.add(i);
            } else {
                req.biomeFuture().complete(null);
                req.terrainFuture().complete(null);
            }
        }
        if (eligibleIndices.isEmpty()) {
            return results;
        }

        final int waveSize = eligibleIndices.size();
        final VanillaWaveScratch scratch = VANILLA_WAVE_SCRATCH.get();
        if (scratch.originsXyz4.length < waveSize * 4) {
            scratch.originsXyz4 = new int[waveSize * 4];
            scratch.prelimCorners4 = new float[waveSize * 4];
            scratch.beardMeta2 = new int[waveSize * 2];
            scratch.carverMeta = new int[waveSize];
            scratch.chunkCarverMasks = new int[waveSize][];
            scratch.carverEligible = new boolean[waveSize];
            scratch.outChunkFlags = new byte[waveSize];
            scratch.outCarverCounts = new int[waveSize];
        }
        final int coreBytesPerChunk = 16 * qSizeY;
        final int reqCoreBytes = waveSize * coreBytesPerChunk;
        if (scratch.outCoreBiomes.length < reqCoreBytes) {
            scratch.outCoreBiomes = new byte[reqCoreBytes];
        }
        final int[] originsXyz4 = scratch.originsXyz4;
        final float[] prelimCorners4 = scratch.prelimCorners4;
        final int[] beardMeta2 = scratch.beardMeta2;
        final byte[] outCoreBiomes = scratch.outCoreBiomes;

        int totalBeardItems = 0;
        for (int b = 0; b < waveSize; b++) {
            final Beardifier bf = batch.get(eligibleIndices.get(b)).beardifier();
            if (bf != null && bf != Beardifier.EMPTY) {
                totalBeardItems += bf.goldleaf$piecesArray().length + bf.goldleaf$junctionsArray().length;
            }
        }
        final int reqBeardInts = Math.max(1, totalBeardItems) * 8;
        if (scratch.beardItems8.length < reqBeardInts) {
            scratch.beardItems8 = new int[reqBeardInts];
        }
        final int[] beardItems8 = scratch.beardItems8;
        int beardCursor = 0;

        final boolean useGpuCarver = compiled.hasLiveCarverKernel();
        final boolean useGpuCarverMask = useGpuCarver && compiled.hasLiveCarverMaskKernel();
        final boolean useGpuFeatures = useGpuCarver && compiled.hasLiveFeatureKernel();
        final boolean useVramLight = compiled.vramStageProgram().hasVramLight();
        final int wordsPerCol = (firstSizeY + 31) >>> 5;
        final int[] carverMeta = useGpuCarver ? scratch.carverMeta : null;
        final boolean[] carverEligible = new boolean[waveSize];

        for (int b = 0; b < waveSize; b++) {
            final FusedPrimeRequest req = batch.get(eligibleIndices.get(b));
            final ChunkPos pos = req.pos();
            originsXyz4[b * 4] = pos.getMinBlockX();
            originsXyz4[b * 4 + 1] = firstMinY;
            originsXyz4[b * 4 + 2] = pos.getMinBlockZ();
            originsXyz4[b * 4 + 3] = 0;
            prelimCorners4[b * 4] = req.prelim00();
            prelimCorners4[b * 4 + 1] = req.prelim10();
            prelimCorners4[b * 4 + 2] = req.prelim01();
            prelimCorners4[b * 4 + 3] = req.prelim11();

            if (useGpuCarverMask) {
                if (!net.minecraft.SharedConstants.DEBUG_DISABLE_CARVERS
                    && !net.minecraft.SharedConstants.debugVoidTerrain(pos)) {
                    carverMeta[b] = -1;
                    carverEligible[b] = true;
                } else {
                    carverMeta[b] = -2;
                    carverEligible[b] = false;
                }
            } else if (useGpuCarver) {
                carverMeta[b] = -2;
                carverEligible[b] = false;
            }

            final Beardifier bf = req.beardifier();
            final int startOff = beardCursor;
            if (bf != null && bf != Beardifier.EMPTY) {
                for (final Beardifier.Rigid r : bf.goldleaf$piecesArray()) {
                    final int mode = switch (r.terrainAdjustment()) {
                        case NONE -> 0;
                        case BURY -> 1;
                        case BEARD_THIN -> 2;
                        case BEARD_BOX -> 3;
                        case ENCAPSULATE -> 4;
                    };
                    if (mode == 0) {
                        continue;
                    }
                    final var box = r.box();
                    final int base = beardCursor * 8;
                    beardItems8[base] = box.minX();
                    beardItems8[base + 1] = box.minY();
                    beardItems8[base + 2] = box.minZ();
                    beardItems8[base + 3] = box.maxX();
                    beardItems8[base + 4] = box.maxY();
                    beardItems8[base + 5] = box.maxZ();
                    beardItems8[base + 6] = box.minY() + r.groundLevelDelta();
                    beardItems8[base + 7] = mode;
                    beardCursor++;
                }
                for (final var j : bf.goldleaf$junctionsArray()) {
                    final int base = beardCursor * 8;
                    beardItems8[base] = j.getSourceX();
                    beardItems8[base + 1] = j.getSourceGroundY();
                    beardItems8[base + 2] = j.getSourceZ();
                    beardItems8[base + 3] = 0;
                    beardItems8[base + 4] = 0;
                    beardItems8[base + 5] = 0;
                    beardItems8[base + 6] = 0;
                    beardItems8[base + 7] = 5;
                    beardCursor++;
                }
            }
            beardMeta2[b * 2] = startOff;
            beardMeta2[b * 2 + 1] = beardCursor - startOff;
        }

        CompactVanillaSurfaceWritebackBuffer pooled = this.vanillaSurfaceBufferPool.pollFirst();
        if (pooled == null) {
            pooled = CompactVanillaSurfaceWritebackBuffer.createCompactStreamBuffer(waveSize * sectionCount);
        }
        final CompactVanillaSurfaceWritebackBuffer waveBuffer = pooled;
        // Per-wave output metadata arrays because PrimedFusedWaveHandle outlives this dispatch call until NOISE applies each chunk
        final byte[] outChunkFlags = new byte[waveSize];
        final int[] outCarverEvents = useGpuCarverMask ? new int[waveSize * GpuCarverAquiferCompiler.MAX_CARVER_EVENTS] : null;
        final int[] outCarverCounts = useGpuCarverMask ? new int[waveSize] : null;
        final int[] outVramLightMeta2 = useVramLight ? new int[waveSize * 2] : null;
        final int seaLevel = first.settings().seaLevel();
        final int deepFluidY = Math.min(seaLevel, -54);
        final long biomeZoomSeed = net.minecraft.world.level.biome.BiomeManager.obfuscateSeed(first.level().getSeed());

        if (!this.gpuCircuitBreaker.tryAcquireGpu()) {
            this.vanillaSurfaceBufferPool.offerFirst(waveBuffer);
            for (final int origIdx : eligibleIndices) {
                final FusedPrimeRequest req = batch.get(origIdx);
                req.biomeFuture().complete(null);
                req.terrainFuture().complete(null);
            }
            return results;
        }
        final DispatchStats stats;
        try {
            waveBuffer.ensureCompactCapacity(waveSize, sectionCount);
            if (useVramLight) {
                waveBuffer.ensureVramLightCapacity(waveSize, sectionCount);
            }
            final int worstCaseBytes = waveSize * sectionCount * CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION;
            final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena activeArena =
                dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global();
            final long[] timings = new long[2];
            final int[] outStreamBytes1 = new int[1];
            int requiredSlabBytes = estimateCompactWaveCheckoutBytes(waveSize, sectionCount, worstCaseBytes);
            for (int attempt = 0; attempt < 2; attempt++) {
                final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.ActiveSlab activeSlab =
                    activeArena.tryCheckoutWriterSlab(compiled.vramStageProgram().deviceIndex(), requiredSlabBytes);
                if (activeSlab == null) {
                    this.gpuWaveOffHeapSpills.increment();
                    waveBuffer.clearActiveSlab();
                    if (this.vanillaSurfaceBufferPool.size() < 32) {
                        this.vanillaSurfaceBufferPool.offerFirst(waveBuffer);
                    }
                    for (final int origIdx : eligibleIndices) {
                        final FusedPrimeRequest req = batch.get(origIdx);
                        req.biomeFuture().complete(null);
                        req.terrainFuture().complete(null);
                    }
                    return results;
                }
                final int waveSlabOffset = activeSlab.bumpCursor();
                final int waveSlabBudget = activeSlab.remaining();
                boolean retryWithLargerSlab = false;
                int neededBytes = 0;
                try {
                    outStreamBytes1[0] = 0;
                    final int err = compiled.vramStageProgram().executeCompactToActiveSlab(
                        originsXyz4,
                        null,
                        prelimCorners4,
                        beardMeta2,
                        beardItems8,
                        beardCursor,
                        carverMeta,
                        null,
                        0,
                        wordsPerCol,
                        firstMinY + 1,
                        firstMinY + firstSizeY - 1 - 7,
                        waveSize,
                        sectionCount,
                        seaLevel,
                        deepFluidY,
                        firstMinY,
                        biomeZoomSeed,
                        activeSlab.buffer(),
                        waveSlabOffset,
                        waveSlabBudget,
                        waveBuffer.streamIndexDirectBuffer(),
                        outStreamBytes1,
                        waveBuffer.metaDirectBuffer(),
                        waveBuffer.heightmapsDirectBuffer(),
                        outChunkFlags,
                        outCarverEvents,
                        outCarverCounts,
                        useVramLight ? waveBuffer.vramSkyDirectBuffer() : null,
                        useVramLight ? waveBuffer.vramBlkDirectBuffer() : null,
                        useVramLight ? waveBuffer.vramLightFlagsDirectBuffer() : null,
                        outVramLightMeta2,
                        outCoreBiomes,
                        timings
                    );
                    if (attempt == 0 && waveSlabBudget < worstCaseBytes
                        && (err == GoldLeafOpenClBridge.ERR_COMPACT_STREAM_TOO_SMALL || err == -3)) {
                        neededBytes = err == GoldLeafOpenClBridge.ERR_COMPACT_STREAM_TOO_SMALL
                            ? outStreamBytes1[0]
                            : worstCaseBytes;
                        retryWithLargerSlab = true;
                        this.gpuCompactStreamRetries.increment();
                    } else if (err != 0) {
                        throw new IllegalStateException("OpenCL executeVramPipeline(fusedPrime) failed (err=" + err + ")");
                    } else {
                        final int actualStreamBytes = outStreamBytes1[0];
                        activeSlab.commitBytes(actualStreamBytes);
                        activeArena.recordWaveDmaTelemetry(actualStreamBytes, worstCaseBytes);
                        waveBuffer.bindActiveSlab(activeSlab, waveSlabOffset, actualStreamBytes);
                        break;
                    }
                } finally {
                    activeArena.returnWriterSlab(activeSlab);
                }
                if (retryWithLargerSlab) {
                    requiredSlabBytes = computeCompactOverflowRetryBytes(neededBytes, waveSlabBudget, worstCaseBytes);
                }
            }
            waveBuffer.setGpuHeightmapsValid(true);
            waveBuffer.setVramLightValid(useVramLight);
            stats = new DispatchStats(timings[0], timings[1]);
            this.gpuCircuitBreaker.recordSuccess();
        } catch (final RuntimeException ex) {
            waveBuffer.clearActiveSlab();
            if (this.vanillaSurfaceBufferPool.size() < 32) {
                this.vanillaSurfaceBufferPool.offerFirst(waveBuffer);
            }
            if (!this.gpuCircuitBreaker.recordFailure("fused-prime-wave", ex)) {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Fused BIOMES+TERRAIN GPU prime wave failed for {} chunks; falling back cleanly", waveSize, ex);
            }
            for (final int origIdx : eligibleIndices) {
                final FusedPrimeRequest req = batch.get(origIdx);
                req.biomeFuture().complete(null);
                req.terrainFuture().complete(null);
            }
            return results;
        }

        this.coalescedWaves.increment();
        this.gpuAcceleratedChunks.add(waveSize);
        this.totalGpuKernelNanos.add(stats.gpuKernelNanos());
        this.totalReadbackNanos.add(stats.readbackNanos());

        final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] rtreePalette = compiled.rtreeBiomePalette();
        final PrimedFusedWaveHandle waveHandle = new PrimedFusedWaveHandle(
            waveBuffer,
            compiled.surfaceProgram().blockPalette(),
            firstMinY,
            firstSizeY,
            sectionCount,
            useGpuCarver,
            useGpuFeatures,
            useVramLight,
            outChunkFlags,
            outCarverEvents,
            outCarverCounts,
            outVramLightMeta2,
            waveSize
        );
        for (int b = 0; b < waveSize; b++) {
            final int origIdx = eligibleIndices.get(b);
            final FusedPrimeRequest req = batch.get(origIdx);
            final int coreBase = b * coreBytesPerChunk;
            final byte[] chunkCoreBiomes = Arrays.copyOfRange(outCoreBiomes, coreBase, coreBase + coreBytesPerChunk);
            req.biomeFuture().complete(new RTreeBiomePayload(chunkCoreBiomes, qSizeY, rtreePalette));
            req.terrainFuture().complete(new PrimedFusedTerrainEntry(waveHandle, b, carverEligible[b]));
            results.set(origIdx, Boolean.TRUE);
        }
        return results;
    }

    private List<CompletableFuture<Boolean>> dispatchVanillaSurfaceWaveBatchAsync(
        final List<PreparedTerrainTask> batch,
        final CompiledVanillaSurfaceKernel compiled
    ) {
        final int n = batch.size();
        final List<CompletableFuture<Boolean>> results = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            results.add(CompletableFuture.completedFuture(Boolean.FALSE));
        }
        final TerrainTask first = batch.get(0).task();
        final int firstMinY = first.volume().minBlockY();
        final int firstSizeY = first.volume().sizeY();
        final int sectionCount = firstSizeY >>> 4;
        final List<Integer> eligibleIndices = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final TerrainTask task = batch.get(i).task();
            if (isEligibleForGpuVolume(task)
                && task.region() != null
                && task.volume().minBlockY() == firstMinY
                && task.volume().sizeY() == firstSizeY) {
                eligibleIndices.add(i);
            }
        }
        if (eligibleIndices.isEmpty()) {
            this.cpuFallbackChunks.add(n);
            return results;
        }

        final int waveSize = eligibleIndices.size();
        final int qSizeY = sectionCount * 4;
        final int haloPerChunk = 36 * qSizeY;
        final VanillaWaveScratch scratch = VANILLA_WAVE_SCRATCH.get();
        if (scratch.originsXyz4.length < waveSize * 4) {
            scratch.originsXyz4 = new int[waveSize * 4];
            scratch.prelimCorners4 = new float[waveSize * 4];
            scratch.beardMeta2 = new int[waveSize * 2];
            scratch.carverMeta = new int[waveSize];
            scratch.chunkCarverMasks = new int[waveSize][];
            scratch.carverEligible = new boolean[waveSize];
            scratch.outChunkFlags = new byte[waveSize];
            scratch.outCarverCounts = new int[waveSize];
        }
        if (scratch.biomesHalo.length < waveSize * haloPerChunk) {
            scratch.biomesHalo = new byte[waveSize * haloPerChunk];
        }
        final int[] originsXyz4 = scratch.originsXyz4;
        final byte[] biomesHalo = scratch.biomesHalo;
        final float[] prelimCorners4 = scratch.prelimCorners4;
        final int[] beardMeta2 = scratch.beardMeta2;
        int totalBeardItems = 0;
        for (int b = 0; b < waveSize; b++) {
            final Beardifier bf = batch.get(eligibleIndices.get(b)).task().beardifier();
            if (bf != null && bf != Beardifier.EMPTY) {
                totalBeardItems += bf.goldleaf$piecesArray().length + bf.goldleaf$junctionsArray().length;
            }
        }
        final int reqBeardInts = Math.max(1, totalBeardItems) * 8;
        if (scratch.beardItems8.length < reqBeardInts) {
            scratch.beardItems8 = new int[reqBeardInts];
        }
        final int[] beardItems8 = scratch.beardItems8;
        int beardCursor = 0;
        final GpuVanillaSurfaceCompiler.CompiledVanillaSurfaceProgram surfProg = compiled.surfaceProgram();
        final var prelimSampler = first.randomState().getSampler(first.settings().noiseRouter().chunkSurfaceLevel());
        final long seedSalt = first.level().getSeed() * 0x9E3779B97F4A7C15L;
        final int minQy = firstMinY >> 2;

        final boolean useVramStageProgramEarly = compiled.hasLiveVramStageProgram();
        final boolean useStage0BiomeHalo = useVramStageProgramEarly && compiled.vramStageProgram().hasBiomesHalo();
        final boolean useGpuCarver = compiled.hasLiveCarverKernel();
        final boolean useGpuCarverMask = useGpuCarver && compiled.hasLiveCarverMaskKernel();
        final boolean useGpuFeatures = useGpuCarver && compiled.hasLiveFeatureKernel();
        final int wordsPerCol = (firstSizeY + 31) >>> 5;
        final int[] carverMeta = useGpuCarver ? scratch.carverMeta : null;
        final int[][] chunkCarverMasks = useGpuCarver ? scratch.chunkCarverMasks : null;
        final boolean[] carverEligible = useGpuCarver ? scratch.carverEligible : null;
        int carvedChunkCount = 0;

        for (int b = 0; b < waveSize; b++) {
            final PreparedTerrainTask prep = batch.get(eligibleIndices.get(b));
            final TerrainTask task = prep.task();
            final ChunkPos pos = task.chunk().getPos();
            final int minBlockX = pos.getMinBlockX();
            final int minBlockZ = pos.getMinBlockZ();
            originsXyz4[b * 4] = minBlockX;
            originsXyz4[b * 4 + 1] = firstMinY;
            originsXyz4[b * 4 + 2] = minBlockZ;
            originsXyz4[b * 4 + 3] = 0;
            prelimCorners4[b * 4] = getOrSamplePrelimCorner(prelimSampler, seedSalt, minBlockX, minBlockZ);
            prelimCorners4[b * 4 + 1] = getOrSamplePrelimCorner(prelimSampler, seedSalt, minBlockX + 16, minBlockZ);
            prelimCorners4[b * 4 + 2] = getOrSamplePrelimCorner(prelimSampler, seedSalt, minBlockX, minBlockZ + 16);
            prelimCorners4[b * 4 + 3] = getOrSamplePrelimCorner(prelimSampler, seedSalt, minBlockX + 16, minBlockZ + 16);

            if (useGpuCarverMask) {
                if (!task.chunk().isUpgrading()
                    && !net.minecraft.SharedConstants.DEBUG_DISABLE_CARVERS
                    && !net.minecraft.SharedConstants.debugVoidTerrain(pos)) {
                    carverMeta[b] = -1;
                    carverEligible[b] = true;
                } else {
                    carverMeta[b] = -2;
                    carverEligible[b] = false;
                }
                chunkCarverMasks[b] = null;
            } else if (useGpuCarver) {
                final int[] preMask = prep.packedCarvingMask();
                if (preMask == null) {
                    carverMeta[b] = -2;
                    carverEligible[b] = false;
                    chunkCarverMasks[b] = null;
                } else if (preMask.length == 0) {
                    carverMeta[b] = -1;
                    carverEligible[b] = true;
                    chunkCarverMasks[b] = null;
                } else {
                    carverMeta[b] = carvedChunkCount++;
                    chunkCarverMasks[b] = preMask;
                    carverEligible[b] = true;
                }
            }

            final Beardifier bf = task.beardifier();
            final int startOff = beardCursor;
            if (bf != null && bf != Beardifier.EMPTY) {
                for (final Beardifier.Rigid r : bf.goldleaf$piecesArray()) {
                    final int mode = switch (r.terrainAdjustment()) {
                        case NONE -> 0;
                        case BURY -> 1;
                        case BEARD_THIN -> 2;
                        case BEARD_BOX -> 3;
                        case ENCAPSULATE -> 4;
                    };
                    if (mode == 0) {
                        continue;
                    }
                    final var box = r.box();
                    final int base = beardCursor * 8;
                    beardItems8[base] = box.minX();
                    beardItems8[base + 1] = box.minY();
                    beardItems8[base + 2] = box.minZ();
                    beardItems8[base + 3] = box.maxX();
                    beardItems8[base + 4] = box.maxY();
                    beardItems8[base + 5] = box.maxZ();
                    beardItems8[base + 6] = box.minY() + r.groundLevelDelta();
                    beardItems8[base + 7] = mode;
                    beardCursor++;
                }
                for (final var j : bf.goldleaf$junctionsArray()) {
                    final int base = beardCursor * 8;
                    beardItems8[base] = j.getSourceX();
                    beardItems8[base + 1] = j.getSourceGroundY();
                    beardItems8[base + 2] = j.getSourceZ();
                    beardItems8[base + 3] = 0;
                    beardItems8[base + 4] = 0;
                    beardItems8[base + 5] = 0;
                    beardItems8[base + 6] = 0;
                    beardItems8[base + 7] = 5;
                    beardCursor++;
                }
            }
            beardMeta2[b * 2] = startOff;
            beardMeta2[b * 2 + 1] = beardCursor - startOff;

            if (!useStage0BiomeHalo) {
                final int chunkHaloBase = b * haloPerChunk;
                final byte[] prepacked = prep.packedBiomesHalo();
                if (prepacked != null && prepacked.length == haloPerChunk) {
                    System.arraycopy(prepacked, 0, biomesHalo, chunkHaloBase, haloPerChunk);
                } else {
                    final byte[] packed = packChunkBiomesHalo(
                        task.chunk(), task.region(), surfProg, minBlockX, firstMinY, minBlockZ, sectionCount
                    );
                    System.arraycopy(packed, 0, biomesHalo, chunkHaloBase, haloPerChunk);
                }
            }
        }

        CompactVanillaSurfaceWritebackBuffer pooled = this.vanillaSurfaceBufferPool.pollFirst();
        if (pooled == null) {
            pooled = CompactVanillaSurfaceWritebackBuffer.createCompactStreamBuffer(waveSize * sectionCount);
        }
        final CompactVanillaSurfaceWritebackBuffer waveBuffer = pooled;
        final byte[] outChunkFlags = scratch.outChunkFlags;
        final int seaLevel = first.settings().seaLevel();
        final int deepFluidY = Math.min(seaLevel, -54);
        final long biomeZoomSeed = net.minecraft.world.level.biome.BiomeManager.obfuscateSeed(first.level().getSeed());

        final int[] carverMasksFlat;
        final int[] outCarverEvents;
        final int[] outCarverCounts;
        if (useGpuCarverMask) {
            carverMasksFlat = null;
            outCarverEvents = new int[waveSize * GpuCarverAquiferCompiler.MAX_CARVER_EVENTS];
            outCarverCounts = scratch.outCarverCounts;
        } else if (useGpuCarver) {
            final int intsPerChunk = 256 * wordsPerCol;
            final int reqMasks = Math.max(1, carvedChunkCount * intsPerChunk);
            if (scratch.carverMasksFlat.length < reqMasks) {
                scratch.carverMasksFlat = new int[reqMasks];
            }
            carverMasksFlat = scratch.carverMasksFlat;
            for (int b = 0; b < waveSize; b++) {
                final int slot = carverMeta[b];
                if (slot >= 0) {
                    System.arraycopy(chunkCarverMasks[b], 0, carverMasksFlat, slot * intsPerChunk, intsPerChunk);
                    chunkCarverMasks[b] = null;
                }
            }
            outCarverEvents = carvedChunkCount > 0 ? new int[waveSize * GpuCarverAquiferCompiler.MAX_CARVER_EVENTS] : null;
            outCarverCounts = scratch.outCarverCounts;
        } else {
            carverMasksFlat = null;
            outCarverEvents = null;
            outCarverCounts = null;
        }

        final boolean useVramStageProgram = compiled.hasLiveVramStageProgram();
        final boolean useVramLight = useVramStageProgram && compiled.vramStageProgram().hasVramLight();
        // Per-wave array because hostApplyExecutor lambdas read it asynchronously after dispatch returns.
        final int[] outVramLightMeta2 = useVramLight ? new int[waveSize * 2] : null;

        if (!this.gpuCircuitBreaker.tryAcquireGpu()) {
            this.vanillaSurfaceBufferPool.offerFirst(waveBuffer);
            this.cpuFallbackChunks.add(n);
            return results;
        }
        final DispatchStats stats;
        try {
            if (useVramStageProgram) {
                waveBuffer.ensureCompactCapacity(waveSize, sectionCount);
                if (useVramLight) {
                    waveBuffer.ensureVramLightCapacity(waveSize, sectionCount);
                }
                final int worstCaseBytes = waveSize * sectionCount * CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION;
                final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena activeArena =
                    dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global();
                final long[] timings = new long[2];
                final int[] outStreamBytes1 = new int[1];
                int requiredSlabBytes = estimateCompactWaveCheckoutBytes(waveSize, sectionCount, worstCaseBytes);
                for (int attempt = 0; attempt < 2; attempt++) {
                    final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.ActiveSlab activeSlab =
                        activeArena.tryCheckoutWriterSlab(compiled.vramStageProgram().deviceIndex(), requiredSlabBytes);
                    if (activeSlab == null) {
                        this.gpuWaveOffHeapSpills.increment();
                        waveBuffer.clearActiveSlab();
                        this.vanillaSurfaceBufferPool.offerFirst(waveBuffer);
                        this.cpuFallbackChunks.add(n);
                        return results;
                    }
                    final int waveSlabOffset = activeSlab.bumpCursor();
                    final int waveSlabBudget = activeSlab.remaining();
                    boolean retryWithLargerSlab = false;
                    int neededBytes = 0;
                    try {
                        outStreamBytes1[0] = 0;
                        final int err = compiled.vramStageProgram().executeCompactToActiveSlab(
                            originsXyz4,
                            useStage0BiomeHalo ? null : biomesHalo,
                            prelimCorners4,
                            beardMeta2,
                            beardItems8,
                            beardCursor,
                            carverMeta,
                            carverMasksFlat,
                            carvedChunkCount,
                            wordsPerCol,
                            firstMinY + 1,
                            firstMinY + firstSizeY - 1 - 7,
                            waveSize,
                            sectionCount,
                            seaLevel,
                            deepFluidY,
                            firstMinY,
                            biomeZoomSeed,
                            activeSlab.buffer(),
                            waveSlabOffset,
                            waveSlabBudget,
                            waveBuffer.streamIndexDirectBuffer(),
                            outStreamBytes1,
                            waveBuffer.metaDirectBuffer(),
                            waveBuffer.heightmapsDirectBuffer(),
                            outChunkFlags,
                            outCarverEvents,
                            outCarverCounts,
                            useVramLight ? waveBuffer.vramSkyDirectBuffer() : null,
                            useVramLight ? waveBuffer.vramBlkDirectBuffer() : null,
                            useVramLight ? waveBuffer.vramLightFlagsDirectBuffer() : null,
                            outVramLightMeta2,
                            timings
                        );
                        if (attempt == 0 && waveSlabBudget < worstCaseBytes
                            && (err == GoldLeafOpenClBridge.ERR_COMPACT_STREAM_TOO_SMALL || err == -3)) {
                            neededBytes = err == GoldLeafOpenClBridge.ERR_COMPACT_STREAM_TOO_SMALL
                                ? outStreamBytes1[0]
                                : worstCaseBytes;
                            retryWithLargerSlab = true;
                            this.gpuCompactStreamRetries.increment();
                        } else if (err != 0) {
                            throw new IllegalStateException("OpenCL executeVramPipeline(compact) failed (err=" + err + ")");
                        } else {
                            final int actualStreamBytes = outStreamBytes1[0];
                            activeSlab.commitBytes(actualStreamBytes);
                            activeArena.recordWaveDmaTelemetry(actualStreamBytes, worstCaseBytes);
                            waveBuffer.bindActiveSlab(activeSlab, waveSlabOffset, actualStreamBytes);
                            break;
                        }
                    } finally {
                        activeArena.returnWriterSlab(activeSlab);
                    }
                    if (retryWithLargerSlab) {
                        requiredSlabBytes = computeCompactOverflowRetryBytes(neededBytes, waveSlabBudget, worstCaseBytes);
                    }
                }
                waveBuffer.setGpuHeightmapsValid(true);
                waveBuffer.setVramLightValid(useVramLight);
                stats = new DispatchStats(timings[0], timings[1]);
            } else {
                waveBuffer.clearActiveSlab();
                waveBuffer.setVramLightValid(false);
                stats = executeVanillaSurfaceU8Batch(
                    compiled.terrainKernel(),
                    compiled.surfaceKernel(),
                    compiled.packKernel(),
                    useGpuCarverMask ? compiled.carverMaskKernel() : null,
                    useGpuCarver ? compiled.carverKernel() : null,
                    useGpuFeatures ? compiled.featureKernel() : null,
                    originsXyz4,
                    biomesHalo,
                    prelimCorners4,
                    beardMeta2,
                    beardItems8,
                    beardCursor,
                    carverMeta,
                    carverMasksFlat,
                    carvedChunkCount,
                    wordsPerCol,
                    firstMinY + 1,
                    firstMinY + firstSizeY - 1 - 7,
                    waveSize,
                    sectionCount,
                    seaLevel,
                    deepFluidY,
                    firstMinY,
                    biomeZoomSeed,
                    waveBuffer,
                    outChunkFlags,
                    outCarverEvents,
                    outCarverCounts
                );
            }
            this.gpuCircuitBreaker.recordSuccess();
        } catch (final RuntimeException ex) {
            waveBuffer.clearActiveSlab();
            this.vanillaSurfaceBufferPool.offerFirst(waveBuffer);
            if (!this.gpuCircuitBreaker.recordFailure("vanilla-surface-wave", ex)) {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] Vanilla-exact GPU surface wave dispatch failed for {} chunks; falling back to CPU", waveSize, ex);
            }
            this.cpuFallbackChunks.add(n);
            return results;
        }

        this.coalescedWaves.increment();
        this.gpuAcceleratedChunks.add(waveSize);
        if (waveSize < n) {
            this.cpuFallbackChunks.add(n - waveSize);
        }
        this.totalGpuKernelNanos.add(stats.gpuKernelNanos());
        this.totalReadbackNanos.add(stats.readbackNanos());

        final AtomicInteger remaining = new AtomicInteger(waveSize);
        final net.minecraft.world.level.block.state.BlockState[] palette = surfProg.blockPalette();

        for (int b = 0; b < waveSize; b++) {
            final int origIdx = eligibleIndices.get(b);
            final TerrainTask task = batch.get(origIdx).task();
            final int batchIdx = b;
            final boolean surfaceComplete = (outChunkFlags[b] & 3) == 0;
            final boolean carverOverflow = (outChunkFlags[b] & GpuCarverAquiferCompiler.FLAG_CARVER_EVENT_OVERFLOW) != 0;
            final boolean carverComplete = useGpuCarver && surfaceComplete && carverEligible[b] && !carverOverflow;
            final int carverEventCount = (outCarverCounts != null) ? outCarverCounts[b] : 0;
            if (!surfaceComplete) {
                this.surfaceSpecialFallbackChunks.increment();
            }
            if (useGpuCarver && carverOverflow) {
                this.carverOverflowFallbackChunks.increment();
            }
            final CompletableFuture<Boolean> chunkFuture = new CompletableFuture<>();
            results.set(origIdx, chunkFuture);
            try {
                this.hostApplyExecutor.execute(() -> {
                    final long applyStart = System.nanoTime();
                    try {
                        final ChunkAccess chunk = task.chunk();
                        final int bottomSectionIndex = chunk.getSectionIndex(firstMinY);
                        CompactVanillaSurfaceWritebackApplier.applyToChunk(
                            chunk, waveBuffer, batchIdx, bottomSectionIndex, sectionCount, palette, surfaceComplete && carverComplete
                        );
                        if (surfaceComplete) {
                            markSurfaceApplied(chunk);
                        }
                        if (useVramLight && outVramLightMeta2 != null
                            && surfaceComplete && (!useGpuCarver || carverComplete)) {
                            final int activeSecs = outVramLightMeta2[batchIdx * 2];
                            final boolean hasBlk = outVramLightMeta2[batchIdx * 2 + 1] != 0;
                            final io.papermc.paper.spi.PaperWorldgenSpi.PrecomputedChunkLight vramLight =
                                waveBuffer.extractVramPrecomputedLight(batchIdx, sectionCount, activeSecs, hasBlk);
                            if (vramLight != null) {
                                chunk.goldleaf$setVramPrecomputedLight(vramLight);
                                this.vramLightAttachedChunks.increment();
                            }
                        }
                        if (carverEventCount > 0 && outCarverEvents != null) {
                            applyCarverPostEvents(
                                task,
                                chunk,
                                firstMinY,
                                outCarverEvents,
                                batchIdx * GpuCarverAquiferCompiler.MAX_CARVER_EVENTS,
                                carverEventCount
                            );
                        }
                        if (carverComplete) {
                            markCarverApplied(chunk);
                            this.gpuCarvedChunks.increment();
                            if (useGpuFeatures) {
                                chunk.goldleaf$markGpuFeaturesApplied();
                            }
                        }
                        this.totalHostApplyNanos.add(System.nanoTime() - applyStart);
                        chunkFuture.complete(Boolean.TRUE);
                    } catch (final Throwable ex) {
                        if (ex instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("[GoldLeaf-OpenCL S-004] Parallel vanilla surface hostApply failed for chunk {}; falling back to CPU", task.chunk().getPos(), ex);
                        this.cpuFallbackChunks.increment();
                        chunkFuture.complete(Boolean.FALSE);
                    } finally {
                        if (remaining.decrementAndGet() == 0) {
                            waveBuffer.clearActiveSlab();
                            if (this.vanillaSurfaceBufferPool.size() < 32) {
                                this.vanillaSurfaceBufferPool.offerFirst(waveBuffer);
                            }
                        }
                    }
                });
            } catch (final RejectedExecutionException ex) {
                LOGGER.warn("[GoldLeaf-OpenCL S-004] hostApplyExecutor rejected vanilla surface chunk {}; falling back to CPU", task.chunk().getPos(), ex);
                this.cpuFallbackChunks.increment();
                chunkFuture.complete(Boolean.FALSE);
                if (remaining.decrementAndGet() == 0) {
                    waveBuffer.clearActiveSlab();
                    if (this.vanillaSurfaceBufferPool.size() < 4) {
                        this.vanillaSurfaceBufferPool.offerFirst(waveBuffer);
                    }
                }
            }
        }
        return results;
    }

    private static byte[] packChunkBiomesHalo(
        final ChunkAccess chunk,
        final net.minecraft.world.level.LevelAccessor region,
        final GpuVanillaSurfaceCompiler.CompiledVanillaSurfaceProgram surfProg,
        final int minBlockX,
        final int minBlockY,
        final int minBlockZ,
        final int sectionCount
    ) {
        final int qSizeY = sectionCount * 4;
        final byte[] halo = new byte[36 * qSizeY];
        final int minQx = minBlockX >> 2;
        final int minQy = minBlockY >> 2;
        final int minQz = minBlockZ >> 2;
        final int bottomSec = chunk.getSectionIndex(minBlockY);
        for (int s = 0; s < sectionCount; s++) {
            final var secBiomes = chunk.getSection(bottomSec + s).getBiomes();
            final int hyBase = s << 2;
            for (int lz = 0; lz < 4; lz++) {
                for (int lx = 0; lx < 4; lx++) {
                    final int colBase = ((lx + 1) + (lz + 1) * 6) * qSizeY + hyBase;
                    for (int ly = 0; ly < 4; ly++) {
                        halo[colBase + ly] = surfProg.mapBiomeByte(secBiomes.get(lx, ly, lz));
                    }
                }
            }
        }
        for (int hz = 0; hz < 6; hz++) {
            final int qz = minQz + hz - 1;
            for (int hx = 0; hx < 6; hx++) {
                if (hx >= 1 && hx <= 4 && hz >= 1 && hz <= 4) {
                    continue;
                }
                final int qx = minQx + hx - 1;
                final int colBase = (hx + hz * 6) * qSizeY;
                for (int hy = 0; hy < qSizeY; hy++) {
                    halo[colBase + hy] = surfProg.mapBiomeByte(region.getNoiseBiome(qx, minQy + hy, qz));
                }
            }
        }
        return halo;
    }

    private float getOrSamplePrelimCorner(
        final net.minecraft.world.level.levelgen.densityfunction.DensitySampler prelimSampler,
        final long seedSalt,
        final int blockX,
        final int blockZ
    ) {
        final long key = ((((long) (blockX >> 4)) << 32) | ((blockZ >> 4) & 0xFFFFFFFFL)) ^ seedSalt;
        final Float cached = this.prelimCornerCache.get(key);
        if (cached != null) {
            return cached;
        }
        if (this.prelimCornerCache.size() > 65536) {
            this.prelimCornerCache.clear();
        }
        final float val = prelimSampler.sampleValue(
            net.minecraft.world.level.levelgen.densityfunction.SamplerContext.EMPTY_UNCACHED, blockX, 0, blockZ
        );
        this.prelimCornerCache.put(key, val);
        return val;
    }

    private static int[] computePackedCarvingMask(
        final TerrainTask task,
        final java.util.List<net.minecraft.world.level.levelgen.carver.WorldCarver> uniformCarvers
    ) {
        if (uniformCarvers.isEmpty()) {
            return EMPTY_CARVING_MASK;
        }
        final ChunkAccess chunk = task.chunk();
        final ChunkPos pos = chunk.getPos();
        final net.minecraft.world.level.levelgen.WorldGenerationContext wgCtx =
            new net.minecraft.world.level.levelgen.WorldGenerationContext(
                task.generator(), chunk.getHeightAccessorForGeneration(), task.level()
            );
        final int protectedTop = chunk.isUpgrading() ? 0 : 7;
        final int maxY = wgCtx.getMinGenY() + wgCtx.getGenDepth() - 1 - protectedTop;
        final net.minecraft.world.level.chunk.CarvingMask mask =
            new net.minecraft.world.level.chunk.CarvingMask(wgCtx.getMinGenY() + 1, maxY);
        final net.minecraft.world.level.levelgen.WorldgenRandom random =
            new net.minecraft.world.level.levelgen.WorldgenRandom(
                new net.minecraft.world.level.levelgen.LegacyRandomSource(
                    net.minecraft.world.level.levelgen.RandomSupport.generateUniqueSeed()
                )
            );
        final long baseSeed = task.level().getSeed();
        final int carverCount = uniformCarvers.size();
        for (int dx = -8; dx <= 8; dx++) {
            final int sx = pos.x() + dx;
            for (int dz = -8; dz <= 8; dz++) {
                final int sz = pos.z() + dz;
                ChunkPos sourcePos = null;
                for (int index = 0; index < carverCount; index++) {
                    final var carver = uniformCarvers.get(index);
                    random.setLargeFeatureSeed(baseSeed + index, sx, sz);
                    if (carver.isStartChunk(random)) {
                        if (sourcePos == null) {
                            sourcePos = new ChunkPos(sx, sz);
                        }
                        carver.carve(wgCtx, random, pos, sourcePos, mask);
                    }
                }
            }
        }
        if (mask.isEmpty()) {
            return EMPTY_CARVING_MASK;
        }
        final int wordsPerCol = (task.volume().sizeY() + 31) >>> 5;
        return mask.goldleaf$packColumnMasks(task.volume().minBlockY(), wordsPerCol);
    }

    private static void applyCarverPostEvents(
        final TerrainTask task,
        final ChunkAccess chunk,
        final int minBlockY,
        final int[] events,
        final int baseOffset,
        final int count
    ) {
        final ChunkPos pos = chunk.getPos();
        final int minBlockX = pos.getMinBlockX();
        final int minBlockZ = pos.getMinBlockZ();
        final net.minecraft.core.BlockPos.MutableBlockPos bp = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (int i = 0; i < count; i++) {
            final int ev = events[baseOffset + i];
            final int lx = ev & 15;
            final int lz = (ev >>> 4) & 15;
            final int relY = (ev >>> 8) & 0x3FF;
            bp.set(minBlockX + lx, minBlockY + relY, minBlockZ + lz);
            chunk.markPosForPostProcessing(bp);
        }
    }

    private static GoldLeafOpenClBridge.@Nullable VramStageProgram buildVramStageProgram(
        final int deviceIndex,
        final @Nullable CompiledDensityKernel biomeHaloKernel,
        final CompiledDensityKernel terrainKernel,
        final CompiledDensityKernel surfaceKernel,
        final CompiledDensityKernel packKernel,
        final @Nullable CompiledDensityKernel carverMaskKernel,
        final @Nullable CompiledDensityKernel carverKernel,
        final boolean hasAquifers,
        final @Nullable CompiledDensityKernel featureKernel,
        final @Nullable CompiledDensityKernel vramLightKernel
    ) {
        final int[] ops = new int[9];
        final GoldLeafOpenClBridge.CompiledKernel[] kerns = new GoldLeafOpenClBridge.CompiledKernel[9];
        int count = 0;
        if (biomeHaloKernel != null && biomeHaloKernel.hasLiveGpuKernel()) {
            ops[count] = GoldLeafOpenClBridge.STAGE_BIOMES_HALO_U8;
            kerns[count++] = biomeHaloKernel.gpuKernel();
        }
        ops[count] = GoldLeafOpenClBridge.STAGE_TERRAIN_FILL;
        kerns[count++] = terrainKernel.gpuKernel();
        if (hasAquifers && carverKernel != null && carverKernel.hasLiveGpuKernel()) {
            ops[count] = GoldLeafOpenClBridge.STAGE_TERRAIN_AQUIFER;
            kerns[count++] = carverKernel.gpuKernel();
        }
        ops[count] = GoldLeafOpenClBridge.STAGE_SURFACE_RULES;
        kerns[count++] = surfaceKernel.gpuKernel();
        if (carverMaskKernel != null && carverMaskKernel.hasLiveGpuKernel()
            && carverKernel != null && carverKernel.hasLiveGpuKernel()) {
            ops[count] = GoldLeafOpenClBridge.STAGE_CARVER_MASK;
            kerns[count++] = carverMaskKernel.gpuKernel();
        }
        if (carverKernel != null && carverKernel.hasLiveGpuKernel()) {
            ops[count] = GoldLeafOpenClBridge.STAGE_CARVER_APPLY;
            kerns[count++] = carverKernel.gpuKernel();
        }
        if (featureKernel != null && featureKernel.hasLiveGpuKernel()) {
            ops[count] = GoldLeafOpenClBridge.STAGE_FEATURES_U8;
            kerns[count++] = featureKernel.gpuKernel();
        }
        if (vramLightKernel != null && vramLightKernel.hasLiveGpuKernel()) {
            ops[count] = GoldLeafOpenClBridge.STAGE_VRAM_LIGHT_U8;
            kerns[count++] = vramLightKernel.gpuKernel();
        }
        ops[count] = GoldLeafOpenClBridge.STAGE_PACK_SECTIONS_U8;
        kerns[count++] = packKernel.gpuKernel();
        return GoldLeafOpenClBridge.createVramStageProgram(
            deviceIndex,
            java.util.Arrays.copyOf(ops, count),
            java.util.Arrays.copyOf(kerns, count)
        );
    }

    public record CompiledVanillaSurfaceKernel(
        @Nullable CompiledDensityKernel biomeHaloKernel,
        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> @Nullable [] rtreeBiomePalette,
        CompiledDensityKernel terrainKernel,
        CompiledDensityKernel surfaceKernel,
        CompiledDensityKernel packKernel,
        @Nullable CompiledDensityKernel carverMaskKernel,
        @Nullable CompiledDensityKernel carverKernel,
        @Nullable CompiledDensityKernel featureKernel,
        @Nullable CompiledDensityKernel vramLightKernel,
        GoldLeafOpenClBridge.@Nullable VramStageProgram vramStageProgram,
        GpuVanillaSurfaceCompiler.CompiledVanillaSurfaceProgram surfaceProgram
    ) {
        public boolean hasLiveBiomeHaloStage() {
            return this.biomeHaloKernel != null
                && this.biomeHaloKernel.hasLiveGpuKernel()
                && this.rtreeBiomePalette != null;
        }

        public boolean hasLiveCarverMaskKernel() {
            return this.carverMaskKernel != null && this.carverMaskKernel.hasLiveGpuKernel();
        }

        public boolean hasLiveCarverKernel() {
            return this.carverKernel != null && this.carverKernel.hasLiveGpuKernel();
        }

        public boolean hasLiveFeatureKernel() {
            return this.featureKernel != null && this.featureKernel.hasLiveGpuKernel();
        }

        public boolean hasLiveVramLightKernel() {
            return this.vramLightKernel != null && this.vramLightKernel.hasLiveGpuKernel();
        }

        public boolean hasLiveVramStageProgram() {
            return this.vramStageProgram != null && !this.vramStageProgram.isClosed();
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof CompiledVanillaSurfaceKernel other)) {
                return false;
            }
            return Objects.equals(this.biomeHaloKernel, other.biomeHaloKernel)
                && Arrays.equals(this.rtreeBiomePalette, other.rtreeBiomePalette)
                && Objects.equals(this.terrainKernel, other.terrainKernel)
                && Objects.equals(this.surfaceKernel, other.surfaceKernel)
                && Objects.equals(this.packKernel, other.packKernel)
                && Objects.equals(this.carverMaskKernel, other.carverMaskKernel)
                && Objects.equals(this.carverKernel, other.carverKernel)
                && Objects.equals(this.featureKernel, other.featureKernel)
                && Objects.equals(this.vramLightKernel, other.vramLightKernel)
                && Objects.equals(this.vramStageProgram, other.vramStageProgram)
                && Objects.equals(this.surfaceProgram, other.surfaceProgram);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.biomeHaloKernel,
                this.terrainKernel,
                this.surfaceKernel,
                this.packKernel,
                this.carverMaskKernel,
                this.carverKernel,
                this.featureKernel,
                this.vramLightKernel,
                this.vramStageProgram,
                this.surfaceProgram
            );
            return 31 * result + Arrays.hashCode(this.rtreeBiomePalette);
        }

        @Override
        public String toString() {
            return "CompiledVanillaSurfaceKernel[biomeHaloKernel=" + this.biomeHaloKernel
                + ", rtreeBiomePalette=" + Arrays.toString(this.rtreeBiomePalette)
                + ", terrainKernel=" + this.terrainKernel
                + ", surfaceKernel=" + this.surfaceKernel
                + ", packKernel=" + this.packKernel
                + ", carverMaskKernel=" + this.carverMaskKernel
                + ", carverKernel=" + this.carverKernel
                + ", featureKernel=" + this.featureKernel
                + ", vramLightKernel=" + this.vramLightKernel
                + ", vramStageProgram=" + this.vramStageProgram
                + ", surfaceProgram=" + this.surfaceProgram + "]";
        }
    }

    public record CompiledBiomeRTreeKernel(
        CompiledDensityKernel kernel,
        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] biomePalette
    ) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof CompiledBiomeRTreeKernel other)) {
                return false;
            }
            return Objects.equals(this.kernel, other.kernel)
                && Arrays.equals(this.biomePalette, other.biomePalette);
        }

        @Override
        public int hashCode() {
            int result = Objects.hashCode(this.kernel);
            return 31 * result + Arrays.hashCode(this.biomePalette);
        }

        @Override
        public String toString() {
            return "CompiledBiomeRTreeKernel[kernel=" + this.kernel
                + ", biomePalette=" + Arrays.toString(this.biomePalette) + "]";
        }
    }

    public record CompiledDensityKernel(
        OpenClBackendEmitter.DensityVolumeProgram program,
        ParityMode parityMode,
        GoldLeafOpenClBridge.@Nullable CompiledKernel gpuKernel
    ) {
        public CompiledDensityKernel {
            Objects.requireNonNull(program, "program");
            Objects.requireNonNull(parityMode, "parityMode");
        }

        public boolean hasLiveGpuKernel() {
            return this.gpuKernel != null && !this.gpuKernel.isClosed();
        }
    }

    public record DispatchStats(long gpuKernelNanos, long readbackNanos) {
    }

    public record LcaWaveDispatchResult(
        DispatchStats dispatchStats,
        CompactLcaChunkFrameBuilder.BuildResult[] chunkResults,
        long totalLcaBytes
    ) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof LcaWaveDispatchResult other)) {
                return false;
            }
            return this.totalLcaBytes == other.totalLcaBytes
                && Objects.equals(this.dispatchStats, other.dispatchStats)
                && Arrays.equals(this.chunkResults, other.chunkResults);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.dispatchStats, this.totalLcaBytes);
            return 31 * result + Arrays.hashCode(this.chunkResults);
        }

        @Override
        public String toString() {
            return "LcaWaveDispatchResult[dispatchStats=" + this.dispatchStats
                + ", chunkResults=" + Arrays.toString(this.chunkResults)
                + ", totalLcaBytes=" + this.totalLcaBytes + "]";
        }
    }
}
