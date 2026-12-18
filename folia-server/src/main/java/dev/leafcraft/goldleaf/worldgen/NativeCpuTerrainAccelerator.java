package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass;
import io.github.dailystruggle.bytecode.transpile.CpuSimdCBackendEmitter;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tier 1 Native CPU C11/SIMD {@link TerrainGenerationAccelerator} ({@code goldleaf-ADR-029}).
 *
 * <p>Combines 8-wide AVX2 {@link CpuSimdCBackendEmitter} climate and {@code u8} terrain kernels
 * with host-adapted C11 reuses of {@link GpuBiomeRTree} (depth-grouped 6D R-Tree biome lookup,
 * zero Java R-Tree round-trips) and {@link GpuVanillaSurfaceCompiler} (full vanilla-exact
 * {@code MaterialSystem#buildSurface} + heightmaps, skipping Java {@code TERRAIN_BUILD_SURFACE}
 * via {@link #isSurfaceAlreadyApplied(ChunkAccess)}) over zero-copy, non-critical JDK 25 FFM
 * downcalls ({@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-029, goldleaf-ADR-028, goldleaf-ADR-017
 * @trace S-001, S-002, S-004, S-005
 */
public final class NativeCpuTerrainAccelerator implements TerrainGenerationAccelerator, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(NativeCpuTerrainAccelerator.class);
    private static final int MAX_RTREE_NODES = 65536;
    private static final Set<String> VANILLA_DIMENSIONS = Set.of(
        "minecraft:overworld",
        "minecraft:the_nether",
        "minecraft:the_end"
    );

    private record CompiledBiomeRTree(
        int vanillaDimId,
        NativeCpuAotCompiler.@Nullable LoadedAotLibrary lib,
        @Nullable Arena seedArena,
        @Nullable MemorySegment perlinPAdj,
        @Nullable MemorySegment perlinOrigins,
        net.minecraft.core.Holder<Biome>[] biomePalette
    ) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof CompiledBiomeRTree other)) {
                return false;
            }
            return this.vanillaDimId == other.vanillaDimId
                && Objects.equals(this.lib, other.lib)
                && Objects.equals(this.seedArena, other.seedArena)
                && Objects.equals(this.perlinPAdj, other.perlinPAdj)
                && Objects.equals(this.perlinOrigins, other.perlinOrigins)
                && Arrays.equals(this.biomePalette, other.biomePalette);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.vanillaDimId,
                this.lib,
                this.seedArena,
                this.perlinPAdj,
                this.perlinOrigins
            );
            return 31 * result + Arrays.hashCode(this.biomePalette);
        }

        @Override
        public String toString() {
            return "CompiledBiomeRTree[vanillaDimId=" + this.vanillaDimId
                + ", lib=" + this.lib
                + ", seedArena=" + this.seedArena
                + ", perlinPAdj=" + this.perlinPAdj
                + ", perlinOrigins=" + this.perlinOrigins
                + ", biomePalette=" + Arrays.toString(this.biomePalette) + "]";
        }
    }

    private record CompiledTerrainSurface(
        int vanillaDimId,
        NativeCpuAotCompiler.@Nullable LoadedAotLibrary terrainU8Lib,
        NativeCpuAotCompiler.@Nullable LoadedAotLibrary surfaceLib,
        NativeCpuAotCompiler.@Nullable LoadedAotLibrary aquiferLib,
        @Nullable Arena seedArena,
        @Nullable MemorySegment terrainPAdj,
        @Nullable MemorySegment terrainOrigins,
        @Nullable MemorySegment surfacePAdj,
        @Nullable MemorySegment surfaceOrigins,
        @Nullable MemorySegment aquiferPAdj,
        @Nullable MemorySegment aquiferOrigins,
        @Nullable MemorySegment clayBands,
        @Nullable MemorySegment rngSeeds,
        boolean hasAquifers,
        long aqSeedLo,
        long aqSeedHi,
        boolean generateFlatBedrock,
        GpuVanillaSurfaceCompiler.CompiledCpuSurfaceProgram surfaceProg
    ) {
    }

    private static final ThreadLocal<BiomeScratch> THREAD_BIOME_SCRATCH =
        ThreadLocal.withInitial(BiomeScratch::new);

    private static final ThreadLocal<SurfaceScratch> THREAD_SURFACE_SCRATCH =
        ThreadLocal.withInitial(SurfaceScratch::new);

    private static final class BiomeScratch {
        private ByteBuffer byteBuffer = ByteBuffer.allocateDirect(4 * 96 * 4).order(ByteOrder.nativeOrder());
        private MemorySegment segment = MemorySegment.ofBuffer(this.byteBuffer);

        void ensureBytes(final int byteCount) {
            if (this.byteBuffer.capacity() < byteCount) {
                this.byteBuffer = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder());
                this.segment = MemorySegment.ofBuffer(this.byteBuffer);
            }
        }
    }

    private static final class SurfaceScratch {
        final CompactVanillaSurfaceWritebackBuffer writeback = new CompactVanillaSurfaceWritebackBuffer(24);
        final ByteBuffer chunkFlagBuf = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN);
        final MemorySegment chunkFlagSeg = MemorySegment.ofBuffer(this.chunkFlagBuf);
        final ByteBuffer prelimBuf = ByteBuffer.allocateDirect(4 * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        final FloatBuffer prelimFloats = this.prelimBuf.asFloatBuffer();
        final MemorySegment prelimSeg = MemorySegment.ofBuffer(this.prelimBuf);
        private ByteBuffer haloBuf = ByteBuffer.allocateDirect(36 * 96).order(ByteOrder.LITTLE_ENDIAN);
        private MemorySegment haloSeg = MemorySegment.ofBuffer(this.haloBuf);
        private ByteBuffer beardBuf = ByteBuffer.allocateDirect(32 * 8 * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        private java.nio.IntBuffer beardInts = this.beardBuf.asIntBuffer();
        private MemorySegment beardSeg = MemorySegment.ofBuffer(this.beardBuf);
        final ByteBuffer fluidEventsBuf = ByteBuffer.allocateDirect(GpuCarverAquiferCompiler.MAX_CARVER_EVENTS * Integer.BYTES).order(ByteOrder.nativeOrder());
        final java.nio.IntBuffer fluidEventsInts = this.fluidEventsBuf.asIntBuffer();
        final MemorySegment fluidEventsSeg = MemorySegment.ofBuffer(this.fluidEventsBuf);
        final ByteBuffer fluidCountBuf = ByteBuffer.allocateDirect(Integer.BYTES).order(ByteOrder.nativeOrder());
        final MemorySegment fluidCountSeg = MemorySegment.ofBuffer(this.fluidCountBuf);

        void ensureHaloBytes(final int needed) {
            if (this.haloBuf.capacity() < needed) {
                this.haloBuf = ByteBuffer.allocateDirect(needed).order(ByteOrder.LITTLE_ENDIAN);
                this.haloSeg = MemorySegment.ofBuffer(this.haloBuf);
            }
        }

        void ensureBeardItems(final int count) {
            final int needed = count * 8 * Integer.BYTES;
            if (this.beardBuf.capacity() < needed) {
                this.beardBuf = ByteBuffer.allocateDirect(needed).order(ByteOrder.LITTLE_ENDIAN);
                this.beardInts = this.beardBuf.asIntBuffer();
                this.beardSeg = MemorySegment.ofBuffer(this.beardBuf);
            }
        }
    }

    private final NativeCpuAotCompiler aotCompiler;
    private final CpuSimdCBackendEmitter cEmitter = new CpuSimdCBackendEmitter();
    private final ExecutorService lowerExecutor;
    private final ConcurrentHashMap<String, CompletableFuture<Optional<CompiledBiomeRTree>>> biomeKernels =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Optional<CompiledTerrainSurface>>> terrainSurfaceKernels =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Float> prelimCornerCache = new ConcurrentHashMap<>(4096);
    private final Set<ChunkAccess> surfaceAppliedChunks =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<ChunkAccess> zeroMotionDiffSurfaceChunks =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final AtomicBoolean closed = new AtomicBoolean();
    private final LongAdder nativeBiomeChunks = new LongAdder();
    private final LongAdder nativeTerrainChunks = new LongAdder();
    private final LongAdder nativeSurfaceChunks = new LongAdder();
    private final LongAdder fallbackChunks = new LongAdder();

    public NativeCpuTerrainAccelerator(final Path cacheDir) {
        Objects.requireNonNull(cacheDir, "cacheDir");
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int timeoutSec = cfg != null && cfg.worldgen != null
            ? Math.max(5, Math.min(120, cfg.worldgen.nativeCpuAotTimeoutSec))
            : 30;
        final int maxMemMb = cfg != null && cfg.worldgen != null
            ? Math.max(1024, Math.min(2048, cfg.worldgen.nativeCpuAotMaxMemMb))
            : 1024;
        final int maxLoadedLibs = cfg != null && cfg.worldgen != null
            ? Math.max(12, Math.min(32, cfg.worldgen.nativeCpuAotMaxLoadedLibs))
            : 12;
        this.aotCompiler = new NativeCpuAotCompiler(
            cacheDir,
            new NativeCpuAotCompiler.AotConfig(true, timeoutSec, maxMemMb, maxLoadedLibs, null)
        );
        this.lowerExecutor = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "goldleaf-native-cpu-lower");
            t.setDaemon(true);
            return t;
        });
    }

    public long nativeBiomeChunks() {
        return this.nativeBiomeChunks.sum();
    }

    public long nativeTerrainChunks() {
        return this.nativeTerrainChunks.sum();
    }

    public long nativeSurfaceChunks() {
        return this.nativeSurfaceChunks.sum();
    }

    public long fallbackChunks() {
        return this.fallbackChunks.sum();
    }

    void markSurfaceApplied(final ChunkAccess chunk) {
        if (chunk != null) {
            this.surfaceAppliedChunks.add(chunk);
        }
    }

    @Override
    public boolean isSurfaceAlreadyApplied(final ChunkAccess chunk) {
        return chunk != null && this.surfaceAppliedChunks.remove(chunk);
    }

    @Override
    public io.papermc.paper.spi.PaperWorldgenSpi.@Nullable PrecomputedChunkLight tryComputeChunkLight(
        final ChunkAccess chunk,
        final Boolean[] emptySections,
        final boolean hasSkyLight
    ) {
        if (this.closed.get()) {
            return null;
        }
        return NativeCpuLightEngine.computeChunkLight(chunk, emptySections, hasSkyLight);
    }

    boolean tryComputeChunkLightScoped(
        final ChunkAccess chunk,
        final Boolean[] emptySections,
        final boolean hasSkyLight,
        final java.util.function.Consumer<io.papermc.paper.spi.PaperWorldgenSpi.PrecomputedChunkLight> consumer
    ) {
        if (this.closed.get()) {
            return false;
        }
        return NativeCpuLightEngine.computeChunkLightScoped(chunk, emptySections, hasSkyLight, consumer);
    }

    @Override
    public WaveResult accelerateBiomes(final WorldGenContext context, final List<BiomeTask> tasks) {
        if (tasks.isEmpty() || this.closed.get()) {
            return WaveResult.noneHandled(tasks.size());
        }
        final boolean[] flags = new boolean[tasks.size()];
        for (int i = 0; i < tasks.size(); i++) {
            flags[i] = accelerateSingleBiome(tasks.get(i));
        }
        return new WaveResult(flags, 0L, 0L, 0L);
    }

    @Override
    public WaveResult accelerateTerrain(final @Nullable WorldGenContext context, final List<TerrainTask> tasks) {
        if (tasks.isEmpty() || this.closed.get()) {
            return WaveResult.noneHandled(tasks.size());
        }
        final boolean[] flags = new boolean[tasks.size()];
        for (int i = 0; i < tasks.size(); i++) {
            flags[i] = accelerateSingleTerrain(tasks.get(i));
        }
        return new WaveResult(flags, 0L, 0L, 0L);
    }

    private boolean accelerateSingleBiome(final BiomeTask task) {
        if (!isEligibleForBiomes(task)) {
            this.fallbackChunks.increment();
            return false;
        }
        final String dimId = task.level().dimension().identifier().toString();
        if (!isDimensionAllowed(dimId)) {
            this.fallbackChunks.increment();
            return false;
        }
        final CompiledBiomeRTree compiled = getOrScheduleBiomeRTree(task, dimId, parityMode());
        if (compiled == null) {
            this.fallbackChunks.increment();
            return false;
        }
        try {
            final ChunkAccess chunk = task.chunk();
            final int quartSizeY = QuartPos.fromBlock(chunk.getHeight());
            final int totalQuarts = 4 * quartSizeY * 4;
            final BiomeScratch scratch = THREAD_BIOME_SCRATCH.get();
            scratch.ensureBytes(totalQuarts);
            final boolean ok = compiled.vanillaDimId() >= 0
                ? NativeCpuWorldgenBridge.invokeVanillaBiomeRTreeChunk(
                    compiled.vanillaDimId(),
                    chunk.getPos().getMinBlockX(),
                    chunk.getMinY(),
                    chunk.getPos().getMinBlockZ(),
                    quartSizeY,
                    scratch.segment,
                    compiled.perlinPAdj(),
                    compiled.perlinOrigins()
                )
                : compiled.lib().tryInvokeBiomeRTreeChunk(
                    chunk.getPos().getMinBlockX(),
                    chunk.getMinY(),
                    chunk.getPos().getMinBlockZ(),
                    quartSizeY,
                    scratch.segment
                );
            if (!ok) {
                this.fallbackChunks.increment();
                return false;
            }
            final ByteBuffer biomesBuf = scratch.byteBuffer;
            final net.minecraft.core.Holder<Biome>[] palette = compiled.biomePalette();
            final int minQuartX = QuartPos.fromBlock(chunk.getPos().getMinBlockX());
            final int minQuartY = QuartPos.fromBlock(chunk.getMinY());
            final int minQuartZ = QuartPos.fromBlock(chunk.getPos().getMinBlockZ());
            final BiomeResolver resolver = (quartX, quartY, quartZ) -> {
                final int lx = quartX - minQuartX;
                final int ly = quartY - minQuartY;
                final int lz = quartZ - minQuartZ;
                final int off = (lx + lz * 4) * quartSizeY + ly;
                return palette[biomesBuf.get(off) & 0xFF];
            };
            chunk.fillBiomesFromNoise(resolver);
            this.nativeBiomeChunks.increment();
            return true;
        } catch (final Throwable ex) {
            if (ex instanceof Error err) {
                throw err;
            }
            LOGGER.warn("[GoldLeaf-NativeCPU S-004] Native CPU biome acceleration failed for chunk {}; falling back to Java",
                task.chunk().getPos(), ex);
            this.fallbackChunks.increment();
            return false;
        }
    }

    private boolean accelerateSingleTerrain(final TerrainTask task) {
        if (!isEligibleForTerrain(task) || task.region() == null) {
            this.fallbackChunks.increment();
            return false;
        }
        final String dimId = task.level().dimension().identifier().toString();
        if (!isDimensionAllowed(dimId)) {
            this.fallbackChunks.increment();
            return false;
        }
        final CompiledTerrainSurface compiled = getOrScheduleTerrainSurface(task, dimId, parityMode());
        if (compiled == null) {
            this.fallbackChunks.increment();
            return false;
        }
        try {
            final ChunkAccess chunk = task.chunk();
            final DensityVolume vol = task.volume();
            final NoiseGeneratorSettings settings = task.settings();
            final int minX = vol.minBlockX();
            final int minY = vol.minBlockY();
            final int minZ = vol.minBlockZ();
            final int sectionCount = vol.sizeY() >>> 4;
            final int seaLevel = settings.seaLevel();
            final int deepFluidY = Math.min(-54, seaLevel);
            final GpuVanillaSurfaceCompiler.CompiledCpuSurfaceProgram surfProg = compiled.surfaceProg();

            final SurfaceScratch scratch = THREAD_SURFACE_SCRATCH.get();
            final CompactVanillaSurfaceWritebackBuffer wb = scratch.writeback;
            wb.ensureCapacity(1, sectionCount);
            wb.clearActiveSlab();
            wb.setVramLightValid(false);

            final int qSizeY = sectionCount * 4;
            scratch.ensureHaloBytes(36 * qSizeY);
            packChunkBiomesHaloInto(chunk, task.region(), surfProg, minX, minY, minZ, sectionCount, scratch.haloBuf);

            final DensitySampler prelimSampler = task.randomState().getSampler(settings.noiseRouter().chunkSurfaceLevel());
            final long seedSalt = task.level().getSeed() * 0x9E3779B97F4A7C15L;
            scratch.prelimFloats.put(0, getOrSamplePrelimCorner(prelimSampler, seedSalt, minX, minZ));
            scratch.prelimFloats.put(1, getOrSamplePrelimCorner(prelimSampler, seedSalt, minX + 16, minZ));
            scratch.prelimFloats.put(2, getOrSamplePrelimCorner(prelimSampler, seedSalt, minX, minZ + 16));
            scratch.prelimFloats.put(3, getOrSamplePrelimCorner(prelimSampler, seedSalt, minX + 16, minZ + 16));

            final MemorySegment voxelsSeg = MemorySegment.ofBuffer(wb.voxelsDirectBuffer());
            final MemorySegment metaSeg = MemorySegment.ofBuffer(wb.metaDirectBuffer());
            final MemorySegment heightmapsSeg = surfProg.hasHeightmaps()
                ? MemorySegment.ofBuffer(wb.heightmapsDirectBuffer())
                : null;

            final int terrainFlags =
                (surfProg.defaultFluidIsAir() ? CpuSimdCBackendEmitter.TERRAIN_U8_FLAG_DEFAULT_FLUID_IS_AIR : 0)
                    | (compiled.hasAquifers() ? CpuSimdCBackendEmitter.TERRAIN_U8_FLAG_USE_AQUIFER : 0);
            final int beardCount = packBeardifierItems(task.beardifier(), scratch);
            final boolean terrainOk;
            if (beardCount > 0) {
                terrainOk = compiled.vanillaDimId() >= 0
                    ? NativeCpuWorldgenBridge.invokeVanillaTerrainU8ChunkBeard(
                        compiled.vanillaDimId(),
                        minX, minY, minZ, sectionCount, seaLevel, deepFluidY,
                        terrainFlags,
                        voxelsSeg,
                        scratch.beardSeg,
                        beardCount,
                        compiled.terrainPAdj(),
                        compiled.terrainOrigins()
                    )
                    : compiled.terrainU8Lib().tryInvokeTerrainU8ChunkBeard(
                        minX, minY, minZ, sectionCount, seaLevel, deepFluidY,
                        terrainFlags,
                        voxelsSeg,
                        scratch.beardSeg,
                        beardCount
                    );
            } else {
                terrainOk = compiled.vanillaDimId() >= 0
                    ? NativeCpuWorldgenBridge.invokeVanillaTerrainU8Chunk(
                        compiled.vanillaDimId(),
                        minX, minY, minZ, sectionCount, seaLevel, deepFluidY,
                        terrainFlags,
                        voxelsSeg,
                        compiled.terrainPAdj(),
                        compiled.terrainOrigins()
                    )
                    : compiled.terrainU8Lib().tryInvokeTerrainU8Chunk(
                        minX, minY, minZ, sectionCount, seaLevel, deepFluidY,
                        terrainFlags,
                        voxelsSeg
                    );
            }
            if (!terrainOk) {
                this.fallbackChunks.increment();
                return false;
            }

            int fluidEventCount = 0;
            if (compiled.hasAquifers()) {
                scratch.fluidCountBuf.putInt(0, 0);
                final boolean aquiferOk = compiled.vanillaDimId() >= 0
                    ? NativeCpuWorldgenBridge.invokeVanillaApplyAquiferChunk(
                        compiled.vanillaDimId(),
                        voxelsSeg,
                        minX, minY, minZ,
                        sectionCount, seaLevel, deepFluidY,
                        surfProg.defaultFluidIsAir() ? 1 : 0,
                        compiled.aqSeedLo(), compiled.aqSeedHi(),
                        scratch.fluidEventsSeg, GpuCarverAquiferCompiler.MAX_CARVER_EVENTS,
                        scratch.fluidCountSeg,
                        compiled.aquiferPAdj(), compiled.aquiferOrigins()
                    )
                    : compiled.aquiferLib().tryInvokeApplyTerrainAquiferChunk(
                        voxelsSeg,
                        minX, minY, minZ,
                        sectionCount, seaLevel, deepFluidY,
                        surfProg.defaultFluidIsAir() ? 1 : 0,
                        compiled.aqSeedLo(), compiled.aqSeedHi(),
                        scratch.fluidEventsSeg, GpuCarverAquiferCompiler.MAX_CARVER_EVENTS,
                        scratch.fluidCountSeg
                    );
                if (!aquiferOk) {
                    this.fallbackChunks.increment();
                    return false;
                }
                fluidEventCount = Math.min(scratch.fluidCountBuf.getInt(0), GpuCarverAquiferCompiler.MAX_CARVER_EVENTS);
            }

            scratch.chunkFlagBuf.put(0, (byte) 0);
            final long biomeZoomSeed = BiomeManager.obfuscateSeed(task.level().getSeed());
            final boolean surfaceOk = compiled.vanillaDimId() >= 0
                ? NativeCpuWorldgenBridge.invokeVanillaApplySurfaceChunk(
                    compiled.vanillaDimId(),
                    voxelsSeg,
                    metaSeg,
                    scratch.chunkFlagSeg,
                    minX, minY, minZ,
                    scratch.haloSeg,
                    scratch.prelimSeg,
                    sectionCount,
                    minY,
                    biomeZoomSeed,
                    heightmapsSeg,
                    compiled.surfacePAdj(),
                    compiled.surfaceOrigins(),
                    compiled.clayBands(),
                    compiled.rngSeeds(),
                    compiled.generateFlatBedrock()
                )
                : compiled.surfaceLib().tryInvokeApplyVanillaSurfaceChunk(
                    voxelsSeg,
                    metaSeg,
                    scratch.chunkFlagSeg,
                    minX, minY, minZ,
                    scratch.haloSeg,
                    scratch.prelimSeg,
                    sectionCount,
                    minY,
                    biomeZoomSeed,
                    heightmapsSeg
                );
            if (!surfaceOk) {
                this.fallbackChunks.increment();
                return false;
            }

            final boolean surfaceComplete = (scratch.chunkFlagBuf.get(0) & 3) == 0;
            wb.setGpuHeightmapsValid(surfProg.hasHeightmaps());
            final int bottomSectionIndex = chunk.getSectionIndex(minY);
            final boolean chunkHasMotionDiff = CompactVanillaSurfaceWritebackApplier.applyToChunkReturningMotionDiff(
                chunk, wb, 0, bottomSectionIndex, sectionCount, surfProg.blockPalette(), false
            );
            if (fluidEventCount > 0) {
                final net.minecraft.core.BlockPos.MutableBlockPos bp = new net.minecraft.core.BlockPos.MutableBlockPos();
                for (int ei = 0; ei < fluidEventCount; ei++) {
                    final int ev = scratch.fluidEventsInts.get(ei);
                    final int lx = ev & 15;
                    final int lz = (ev >>> 4) & 15;
                    final int relY = (ev >>> 8) & 0x3FF;
                    bp.set(minX + lx, minY + relY, minZ + lz);
                    chunk.markPosForPostProcessing(bp);
                }
            }
            if (surfaceComplete) {
                markSurfaceApplied(chunk);
                if (!chunkHasMotionDiff) {
                    this.zeroMotionDiffSurfaceChunks.add(chunk);
                }
                this.nativeSurfaceChunks.increment();
            }
            this.nativeTerrainChunks.increment();
            final long totalTerrain = this.nativeTerrainChunks.sum();
            if (totalTerrain == 1L || (totalTerrain % 512L) == 0L) {
                LOGGER.info(
                    "[GoldLeaf-NativeCPU] Accelerated {} terrain ({} fused surface), {} biome chunks ({} Java fallbacks)",
                    totalTerrain, this.nativeSurfaceChunks.sum(), this.nativeBiomeChunks.sum(), this.fallbackChunks.sum()
                );
            }
            return true;
        } catch (final Throwable ex) {
            if (ex instanceof Error err) {
                throw err;
            }
            LOGGER.warn("[GoldLeaf-NativeCPU S-004] Native CPU terrain+surface acceleration failed for chunk {}; falling back to Java",
                task.chunk().getPos(), ex);
            this.fallbackChunks.increment();
            return false;
        }
    }

    private static void packChunkBiomesHaloInto(
        final ChunkAccess chunk,
        final LevelAccessor region,
        final GpuVanillaSurfaceCompiler.CompiledCpuSurfaceProgram surfProg,
        final int minBlockX,
        final int minBlockY,
        final int minBlockZ,
        final int sectionCount,
        final ByteBuffer dst
    ) {
        final int qSizeY = sectionCount * 4;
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
                        dst.put(colBase + ly, surfProg.mapBiomeByte(secBiomes.get(lx, ly, lz)));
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
                    dst.put(colBase + hy, surfProg.mapBiomeByte(region.getNoiseBiome(qx, minQy + hy, qz)));
                }
            }
        }
    }

    private float getOrSamplePrelimCorner(
        final DensitySampler prelimSampler,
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
        final float val = prelimSampler.sampleValue(SamplerContext.EMPTY_UNCACHED, blockX, 0, blockZ);
        this.prelimCornerCache.put(key, val);
        return val;
    }

    private @Nullable CompiledBiomeRTree getOrScheduleBiomeRTree(
        final BiomeTask task,
        final String dimId,
        final ParityMode mode
    ) {
        final NoiseBasedChunkGenerator nbGen = (NoiseBasedChunkGenerator) task.generator();
        final MultiNoiseBiomeSource multiNoise = (MultiNoiseBiomeSource) nbGen.getBiomeSource();
        final NoiseRouter router = nbGen.generatorSettings().value().noiseRouter();
        final String key = dimId + ":" + task.level().getSeed()
            + ":" + System.identityHashCode(router)
            + ":" + System.identityHashCode(multiNoise)
            + ":" + mode.name() + ":cpu_biomes_rtree";
        final CompletableFuture<Optional<CompiledBiomeRTree>> future =
            this.biomeKernels.computeIfAbsent(key, ignored ->
                CompletableFuture.supplyAsync(() -> {
                    final long t0 = System.nanoTime();
                    final GpuBiomeRTree.FlattenedRTree flattened = GpuBiomeRTree.flatten(multiNoise);
                    if (flattened == null || flattened.nodeCount() > MAX_RTREE_NODES) {
                        LOGGER.warn("[GoldLeaf-NativeCPU S-004] Biome R-Tree ineligible for '{}'", dimId);
                        return Optional.<CompiledBiomeRTree>empty();
                    }
                    final DensityFunction.CompileContext compileCtx = task.randomState().paper$compileContext();
                    final List<DensityFunction> climate6 = List.of(
                        router.temperature(),
                        router.vegetation(),
                        router.continents(),
                        router.erosion(),
                        router.depth(),
                        router.ridges()
                    );
                    final ConceptOptimizerPass.OptimizationConfig optCfg =
                        new ConceptOptimizerPass.OptimizationConfig(false, true, true, false, true);
                    final ConceptBackendEmitter.EmitOptions emitOpts = selectEmitOptions(mode);

                    final int vanillaDimId = resolveVanillaDimensionId(dimId);
                    if (vanillaDimId >= 0 && mode != ParityMode.FAST && NativeCpuWorldgenBridge.isAvailable()) {
                        final long expectedHash = NativeCpuWorldgenBridge.vanillaStructuralHash(
                            vanillaDimId, NativeCpuWorldgenBridge.STAGE_BIOME
                        );
                        if (expectedHash != 0L) {
                            final String prefix = vanillaPrefix(vanillaDimId);
                            final CpuSimdCBackendEmitter.DynamicSeedConfig dynCfg =
                                new CpuSimdCBackendEmitter.DynamicSeedConfig(true, prefix);
                            final DensityFunctionIrLowerer.LoweringResult dynLowered =
                                DensityFunctionIrLowerer.lowerSharedBiomeClimate6(
                                    climate6, compileCtx, "gl_cpu_biome_" + sanitizeDim(dimId), true, true
                                );
                            if (dynLowered.isSupported() && dynLowered.module() != null) {
                                final DensityFunctionIrLowerer.SeedTables seeds =
                                    DensityFunctionIrLowerer.SeedTables.extract(dynLowered.module());
                                final BytecodeConceptIr.ConceptModule dynOpt = ConceptOptimizerPass.optimize(
                                    DensityFunctionIrLowerer.withoutDynamicSeedLuts(dynLowered.module()), optCfg
                                );
                                final ConceptBackendEmitter.TranspiledArtifact dynClimateArt =
                                    this.cEmitter.emitFusedBiomeClimate6Module(dynOpt, emitOpts, dynCfg);
                                final String dynRTreeSrc = OpenClToCpuC11Adapter.wrapBiomeRTree(dynClimateArt, flattened, dynCfg);
                                final long actualHash = NativeCpuWorldgenBridge.structuralHash64(dynRTreeSrc);
                                if (actualHash == expectedHash) {
                                    final Arena seedArena = Arena.ofAuto();
                                    final MemorySegment padjSeg = copyIntArrayOffHeap(seedArena, seeds.perlinPAdj());
                                    final MemorySegment origSeg = copyDoubleArrayOffHeap(seedArena, seeds.perlinOrigins());
                                    LOGGER.info(
                                        "[GoldLeaf-NativeCPU] Activated precompiled Vanilla biome R-Tree bundle for '{}' in {} ms (zero compiler, nodes={}, biomes={})",
                                        dimId, (System.nanoTime() - t0) / 1_000_000L, flattened.nodeCount(), flattened.biomePalette().length
                                    );
                                    return Optional.of(new CompiledBiomeRTree(
                                        vanillaDimId, null, seedArena, padjSeg, origSeg, flattened.biomePalette()
                                    ));
                                }
                                LOGGER.info(
                                    "[GoldLeaf-NativeCPU S-004] Structural hash mismatch for '{}' biomes (datapack override detected); precompiled Vanilla bundle skipped.",
                                    dimId
                                );
                            }
                        }
                    }

                    if (!isAotCompileEnabled()) {
                        return Optional.<CompiledBiomeRTree>empty();
                    }

                    final DensityFunctionIrLowerer.LoweringResult lowered = DensityFunctionIrLowerer.lowerSharedBiomeClimate6(
                        climate6,
                        compileCtx,
                        "gl_cpu_biome_" + sanitizeDim(dimId),
                        true
                    );
                    if (!lowered.isSupported() || lowered.module() == null) {
                        LOGGER.warn("[GoldLeaf-NativeCPU S-004] Biome IR lowering unsupported for '{}': {}",
                            dimId, lowered.unsupportedReason());
                        return Optional.<CompiledBiomeRTree>empty();
                    }
                    final BytecodeConceptIr.ConceptModule optimized = ConceptOptimizerPass.optimize(lowered.module(), optCfg);
                    final ConceptBackendEmitter.TranspiledArtifact climate6Art =
                        this.cEmitter.emitFusedBiomeClimate6Module(optimized, emitOpts);
                    final String fusedRTreeSource = OpenClToCpuC11Adapter.wrapBiomeRTree(climate6Art, flattened);
                    final Optional<NativeCpuAotCompiler.LoadedAotLibrary> loaded =
                        this.aotCompiler.compileSourceSync(
                            fusedRTreeSource,
                            OpenClToCpuC11Adapter.BIOME_RTREE_KERNEL_NAME,
                            OpenClToCpuC11Adapter.BIOME_RTREE_KERNEL_NAME
                        );
                    if (loaded.isPresent()) {
                        LOGGER.info("[GoldLeaf-NativeCPU] Ready native C11/AVX2 biome R-Tree kernel for '{}' in {} ms (nodes={}, biomes={})",
                            dimId, (System.nanoTime() - t0) / 1_000_000L, flattened.nodeCount(), flattened.biomePalette().length);
                        return Optional.of(new CompiledBiomeRTree(-1, loaded.get(), null, null, null, flattened.biomePalette()));
                    }
                    return Optional.<CompiledBiomeRTree>empty();
                }, this.lowerExecutor).exceptionally(ex -> {
                    LOGGER.warn("[GoldLeaf-NativeCPU S-004] Async native CPU biome R-Tree compile failed for '{}'", dimId, ex);
                    return Optional.empty();
                })
            );
        if (!future.isDone()) {
            return null;
        }
        return future.join().orElse(null);
    }

    static String terrainSurfaceCacheKey(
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
            + ":" + mode.name() + ":cpu_terrain_surface_u8";
    }

    private @Nullable CompiledTerrainSurface getOrScheduleTerrainSurface(
        final TerrainTask task,
        final String dimId,
        final ParityMode mode
    ) {
        final NoiseRouter router = task.noiseRouter();
        final boolean flatBedrock = task.level().paperConfig().environment.generateFlatBedrock;
        final String key = terrainSurfaceCacheKey(dimId, task.level().getSeed(), task.settings(), flatBedrock, mode);
        final CompletableFuture<Optional<CompiledTerrainSurface>> future =
            this.terrainSurfaceKernels.computeIfAbsent(key, ignored ->
                CompletableFuture.supplyAsync(() -> {
                    final long t0 = System.nanoTime();
                    final DensityFunction.CompileContext compileCtx = task.randomState().paper$compileContext();
                    final ConceptOptimizerPass.OptimizationConfig optCfg =
                        new ConceptOptimizerPass.OptimizationConfig(false, true, true, false, true);
                    final ConceptBackendEmitter.EmitOptions emitOpts = selectEmitOptions(mode);
                    final WorldGenerationContext wgCtx = new WorldGenerationContext(
                        task.generator(), task.chunk().getHeightAccessorForGeneration(), task.level()
                    );
                    final Set<net.minecraft.core.Holder<Biome>> possibleBiomes = task.generator().getBiomeSource().possibleBiomes();
                    final boolean needsAquifers = task.settings().aquifers().isPresent();

                    final int vanillaDimId = resolveVanillaDimensionId(dimId);
                    if (vanillaDimId >= 0 && mode != ParityMode.FAST && NativeCpuWorldgenBridge.isAvailable()) {
                        final long expectedTerrainHash = NativeCpuWorldgenBridge.vanillaStructuralHash(
                            vanillaDimId, NativeCpuWorldgenBridge.STAGE_TERRAIN
                        );
                        final long expectedSurfaceHash = NativeCpuWorldgenBridge.vanillaStructuralHash(
                            vanillaDimId, NativeCpuWorldgenBridge.STAGE_SURFACE
                        );
                        final long expectedAquiferHash = needsAquifers
                            ? NativeCpuWorldgenBridge.vanillaStructuralHash(vanillaDimId, NativeCpuWorldgenBridge.STAGE_AQUIFER)
                            : 0L;
                        if (expectedTerrainHash != 0L && expectedSurfaceHash != 0L && (!needsAquifers || expectedAquiferHash != 0L)) {
                            final String prefix = vanillaPrefix(vanillaDimId);
                            final CpuSimdCBackendEmitter.DynamicSeedConfig dynCfg =
                                new CpuSimdCBackendEmitter.DynamicSeedConfig(true, prefix);
                            final DensityFunctionIrLowerer.SplitLoweringResult dynTerrainLowered =
                                DensityFunctionIrLowerer.lowerSplitForSectionFill(
                                    router.finalDensity(), compileCtx, "gl_cpu_terrain_" + sanitizeDim(dimId), false, true
                                );
                            if (dynTerrainLowered.isSupported() && dynTerrainLowered.module() != null) {
                                final DensityFunctionIrLowerer.SeedTables terrainSeeds =
                                    DensityFunctionIrLowerer.SeedTables.extract(dynTerrainLowered.module());
                                final BytecodeConceptIr.ConceptModule dynTerrainOpt = ConceptOptimizerPass.optimize(
                                    DensityFunctionIrLowerer.withoutDynamicSeedLuts(dynTerrainLowered.module()), optCfg
                                );
                                final ConceptBackendEmitter.TranspiledArtifact dynTerrainArt =
                                    this.cEmitter.emitTerrainU8Module(dynTerrainOpt, dynTerrainLowered.coarseSpec(), emitOpts, dynCfg);
                                final long actualTerrainHash = NativeCpuWorldgenBridge.structuralHash64(dynTerrainArt.sourceCode());

                                final GpuVanillaSurfaceCompiler.CompiledCpuSurfaceProgram dynSurfProg =
                                    actualTerrainHash == expectedTerrainHash
                                        ? GpuVanillaSurfaceCompiler.compileForCpu(
                                            task.settings(), task.randomState(), wgCtx, flatBedrock,
                                            possibleBiomes, this.cEmitter, emitOpts,
                                            "gl_cpu_surf_" + sanitizeDim(dimId), dynCfg
                                        )
                                        : null;
                                final long actualSurfaceHash = dynSurfProg == null
                                    ? 0L
                                    : NativeCpuWorldgenBridge.structuralHash64(dynSurfProg.c11Source());
                                final GpuCarverAquiferCompiler.CompiledCpuAquiferProgram dynAqProg =
                                    (needsAquifers && actualTerrainHash == expectedTerrainHash && actualSurfaceHash == expectedSurfaceHash)
                                        ? GpuCarverAquiferCompiler.compileForCpu(
                                            task.settings(), task.randomState(), this.cEmitter, emitOpts,
                                            "gl_cpu_aq_" + sanitizeDim(dimId), dynCfg
                                        )
                                        : null;
                                final long actualAquiferHash = dynAqProg == null
                                    ? 0L
                                    : NativeCpuWorldgenBridge.structuralHash64(dynAqProg.c11Source());
                                final boolean aquiferMatches = !needsAquifers
                                    || (dynAqProg != null && dynAqProg.seedTables() != null && actualAquiferHash == expectedAquiferHash);
                                if (actualTerrainHash == expectedTerrainHash && actualSurfaceHash == expectedSurfaceHash
                                    && aquiferMatches && dynSurfProg != null && dynSurfProg.seedTables() != null) {
                                    final Arena seedArena = Arena.ofAuto();
                                    final MemorySegment terrainPAdj = copyIntArrayOffHeap(seedArena, terrainSeeds.perlinPAdj());
                                    final MemorySegment terrainOrig = copyDoubleArrayOffHeap(seedArena, terrainSeeds.perlinOrigins());
                                    final MemorySegment surfPAdj = copyIntArrayOffHeap(seedArena, dynSurfProg.seedTables().perlinPAdj());
                                    final MemorySegment surfOrig = copyDoubleArrayOffHeap(seedArena, dynSurfProg.seedTables().perlinOrigins());
                                    final MemorySegment aqPAdj = needsAquifers
                                        ? copyIntArrayOffHeap(seedArena, dynAqProg.seedTables().perlinPAdj())
                                        : null;
                                    final MemorySegment aqOrig = needsAquifers
                                        ? copyDoubleArrayOffHeap(seedArena, dynAqProg.seedTables().perlinOrigins())
                                        : null;
                                    final MemorySegment clayBands = copyByteArrayOffHeap(seedArena, dynSurfProg.clayBands192());
                                    final MemorySegment rngSeeds = copyLongArrayOffHeap(seedArena, dynSurfProg.rngSeeds());
                                    LOGGER.info(
                                        "[GoldLeaf-NativeCPU] Activated precompiled Vanilla terrain+surface{} bundle for '{}' in {} ms (zero compiler, blocks={}, biomes={})",
                                        needsAquifers ? "+aquifer" : "",
                                        dimId, (System.nanoTime() - t0) / 1_000_000L,
                                        dynSurfProg.blockPalette().length, dynSurfProg.biomeKeyToId().size()
                                    );
                                    return Optional.of(new CompiledTerrainSurface(
                                        vanillaDimId, null, null, null, seedArena,
                                        terrainPAdj, terrainOrig, surfPAdj, surfOrig, aqPAdj, aqOrig, clayBands, rngSeeds,
                                        needsAquifers,
                                        needsAquifers ? dynAqProg.aqSeedLo() : 0L,
                                        needsAquifers ? dynAqProg.aqSeedHi() : 0L,
                                        flatBedrock, dynSurfProg
                                    ));
                                }
                                LOGGER.info(
                                    "[GoldLeaf-NativeCPU S-004] Structural hash mismatch for '{}' terrain/surface/aquifer (datapack override detected; terrain=0x{} vs expected=0x{}, surface=0x{} vs expected=0x{}, aquifer=0x{} vs expected=0x{}); precompiled Vanilla bundle skipped.",
                                    dimId,
                                    Long.toHexString(actualTerrainHash),
                                    Long.toHexString(expectedTerrainHash),
                                    Long.toHexString(actualSurfaceHash),
                                    Long.toHexString(expectedSurfaceHash),
                                    Long.toHexString(actualAquiferHash),
                                    Long.toHexString(expectedAquiferHash)
                                );
                            }
                        }
                    }

                    if (!isAotCompileEnabled()) {
                        return Optional.<CompiledTerrainSurface>empty();
                    }

                    final DensityFunctionIrLowerer.SplitLoweringResult lowered = DensityFunctionIrLowerer.lowerSplitForSectionFill(
                        router.finalDensity(),
                        compileCtx,
                        "gl_cpu_terrain_" + sanitizeDim(dimId)
                    );
                    if (!lowered.isSupported() || lowered.module() == null) {
                        LOGGER.warn("[GoldLeaf-NativeCPU S-004] Terrain IR lowering unsupported for '{}': {}",
                            dimId, lowered.unsupportedReason());
                        return Optional.<CompiledTerrainSurface>empty();
                    }
                    final BytecodeConceptIr.ConceptModule optimized = ConceptOptimizerPass.optimize(lowered.module(), optCfg);
                    final ConceptBackendEmitter.TranspiledArtifact terrainArt =
                        this.cEmitter.emitTerrainU8Module(optimized, lowered.coarseSpec(), emitOpts);
                    final Optional<NativeCpuAotCompiler.LoadedAotLibrary> terrainLib =
                        this.aotCompiler.compileArtifactSync(terrainArt);
                    if (terrainLib.isEmpty()) {
                        return Optional.<CompiledTerrainSurface>empty();
                    }

                    final GpuVanillaSurfaceCompiler.CompiledCpuSurfaceProgram surfProg =
                        GpuVanillaSurfaceCompiler.compileForCpu(
                            task.settings(),
                            task.randomState(),
                            wgCtx,
                            flatBedrock,
                            possibleBiomes,
                            this.cEmitter,
                            emitOpts,
                            "gl_cpu_surf_" + sanitizeDim(dimId)
                        );
                    if (surfProg == null) {
                        LOGGER.warn("[GoldLeaf-NativeCPU S-004] Vanilla surface C11 lowering unsupported for '{}'", dimId);
                        return Optional.<CompiledTerrainSurface>empty();
                    }
                    final Optional<NativeCpuAotCompiler.LoadedAotLibrary> surfaceLib =
                        this.aotCompiler.compileSourceSync(
                            surfProg.c11Source(),
                            surfProg.entrySymbol(),
                            surfProg.entrySymbol()
                        );
                    if (surfaceLib.isEmpty()) {
                        return Optional.<CompiledTerrainSurface>empty();
                    }

                    NativeCpuAotCompiler.LoadedAotLibrary aquiferLib = null;
                    long aqSeedLo = 0L;
                    long aqSeedHi = 0L;
                    if (needsAquifers) {
                        final GpuCarverAquiferCompiler.CompiledCpuAquiferProgram aqProg =
                            GpuCarverAquiferCompiler.compileForCpu(
                                task.settings(),
                                task.randomState(),
                                this.cEmitter,
                                emitOpts,
                                "gl_cpu_aq_" + sanitizeDim(dimId)
                            );
                        if (aqProg == null) {
                            LOGGER.warn("[GoldLeaf-NativeCPU S-004] Aquifer C11 lowering unsupported for '{}'; failing closed to Java CPU", dimId);
                            return Optional.<CompiledTerrainSurface>empty();
                        }
                        final Optional<NativeCpuAotCompiler.LoadedAotLibrary> compiledAq =
                            this.aotCompiler.compileSourceSync(
                                aqProg.c11Source(),
                                aqProg.entrySymbol(),
                                aqProg.entrySymbol()
                            );
                        if (compiledAq.isEmpty()) {
                            return Optional.<CompiledTerrainSurface>empty();
                        }
                        aquiferLib = compiledAq.get();
                        aqSeedLo = aqProg.aqSeedLo();
                        aqSeedHi = aqProg.aqSeedHi();
                    }

                    LOGGER.info(
                        "[GoldLeaf-NativeCPU] Ready native C11/AVX2 terrain+surface{} kernels for '{}' in {} ms (blocks={}, biomes={})",
                        needsAquifers ? "+aquifer" : "",
                        dimId, (System.nanoTime() - t0) / 1_000_000L, surfProg.blockPalette().length, surfProg.biomeKeyToId().size()
                    );
                    return Optional.of(new CompiledTerrainSurface(
                        -1, terrainLib.get(), surfaceLib.get(), aquiferLib, null,
                        null, null, null, null, null, null, null, null,
                        needsAquifers, aqSeedLo, aqSeedHi,
                        flatBedrock, surfProg
                    ));
                }, this.lowerExecutor).exceptionally(ex -> {
                    LOGGER.warn("[GoldLeaf-NativeCPU S-004] Async native CPU terrain+surface compile failed for '{}'", dimId, ex);
                    return Optional.empty();
                })
            );
        if (!future.isDone()) {
            return null;
        }
        return future.join().orElse(null);
    }

    private static ConceptBackendEmitter.EmitOptions selectEmitOptions(final ParityMode mode) {
        return mode == ParityMode.FAST
            ? ConceptBackendEmitter.EmitOptions.gpuFp32()
            : ConceptBackendEmitter.EmitOptions.gpuFp64();
    }

    private static boolean isDimensionAllowed(final String dimId) {
        if (VANILLA_DIMENSIONS.contains(dimId)) {
            return true;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.worldgen != null && cfg.worldgen.nativeCpuAotCompile;
    }

    private static boolean isEligibleForBiomes(final BiomeTask task) {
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

    private static boolean isEligibleForTerrain(final TerrainTask task) {
        if (!task.blender().isEmpty()) {
            return false;
        }
        final DensityVolume volume = task.volume();
        if (volume.sizeX() != 16 || volume.sizeZ() != 16 || volume.sizeY() <= 0 || (volume.sizeY() & 15) != 0) {
            return false;
        }
        return volume.stepBlockX() == 1 && volume.stepBlockY() == 1 && volume.stepBlockZ() == 1;
    }

    /**
     * Fast-copies {@code WORLD_SURFACE}, {@code OCEAN_FLOOR}, {@code MOTION_BLOCKING}, and
     * {@code MOTION_BLOCKING_NO_LEAVES} from already-maintained {@code *_WG} heightmaps after CPU
     * carvers finish when neither surface rules nor carvers emitted motion-blocking-divergent blocks.
     */
    public boolean tryPrimePostCarverHeightmaps(final ChunkAccess chunk, final boolean carvedMotionDiff) {
        if (chunk == null || !this.zeroMotionDiffSurfaceChunks.remove(chunk)) {
            return false;
        }
        if (carvedMotionDiff) {
            return false;
        }
        if (chunk instanceof net.minecraft.world.level.chunk.ProtoChunk pc && pc.getBelowZeroRetrogen() != null) {
            return false;
        }
        if (!chunk.hasPrimedHeightmap(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG)
            || !chunk.hasPrimedHeightmap(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG)) {
            return false;
        }
        final net.minecraft.world.level.levelgen.Heightmap wsWg =
            chunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG);
        final net.minecraft.world.level.levelgen.Heightmap ofWg =
            chunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG);
        chunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE).goldleaf$copyFrom(wsWg);
        chunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR).goldleaf$copyFrom(ofWg);
        chunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING).goldleaf$copyFrom(wsWg);
        chunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES).goldleaf$copyFrom(wsWg);
        return true;
    }

    private static int packBeardifierItems(final @Nullable Beardifier beardifier, final SurfaceScratch scratch) {
        if (beardifier == null || beardifier == Beardifier.EMPTY) {
            return 0;
        }
        final Beardifier.Rigid[] rigids = beardifier.goldleaf$piecesArray();
        final net.minecraft.world.level.levelgen.structure.pools.JigsawJunction[] junctions =
            beardifier.goldleaf$junctionsArray();
        final int rLen = rigids != null ? rigids.length : 0;
        final int jLen = junctions != null ? junctions.length : 0;
        if (rLen == 0 && jLen == 0) {
            return 0;
        }
        scratch.ensureBeardItems(rLen + jLen);
        final java.nio.IntBuffer out = scratch.beardInts;
        int count = 0;
        for (int i = 0; i < rLen; i++) {
            final Beardifier.Rigid r = rigids[i];
            final int mode = switch (r.terrainAdjustment()) {
                case BURY -> 1;
                case BEARD_THIN -> 2;
                case BEARD_BOX -> 3;
                case ENCAPSULATE -> 4;
                case NONE -> 0;
            };
            if (mode == 0) {
                continue;
            }
            final net.minecraft.world.level.levelgen.structure.BoundingBox bb = r.box();
            final int base = count << 3;
            out.put(base, bb.minX());
            out.put(base + 1, bb.minY());
            out.put(base + 2, bb.minZ());
            out.put(base + 3, bb.maxX());
            out.put(base + 4, bb.maxY());
            out.put(base + 5, bb.maxZ());
            out.put(base + 6, bb.minY() + r.groundLevelDelta());
            out.put(base + 7, mode);
            count++;
        }
        for (int i = 0; i < jLen; i++) {
            final net.minecraft.world.level.levelgen.structure.pools.JigsawJunction j = junctions[i];
            final int base = count << 3;
            out.put(base, j.getSourceX());
            out.put(base + 1, j.getSourceGroundY());
            out.put(base + 2, j.getSourceZ());
            out.put(base + 3, 0);
            out.put(base + 4, 0);
            out.put(base + 5, 0);
            out.put(base + 6, 0);
            out.put(base + 7, 5);
            count++;
        }
        return count;
    }

    private static boolean isAotCompileEnabled() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.worldgen != null && cfg.worldgen.nativeCpuAotCompile;
    }

    private static int resolveVanillaDimensionId(final String dimId) {
        return switch (dimId) {
            case "minecraft:overworld" -> NativeCpuWorldgenBridge.DIM_OVERWORLD;
            case "minecraft:the_nether" -> NativeCpuWorldgenBridge.DIM_NETHER;
            case "minecraft:the_end" -> NativeCpuWorldgenBridge.DIM_END;
            default -> -1;
        };
    }

    private static String vanillaPrefix(final int vanillaDimId) {
        return switch (vanillaDimId) {
            case NativeCpuWorldgenBridge.DIM_OVERWORLD -> "gl_v_ow_";
            case NativeCpuWorldgenBridge.DIM_NETHER -> "gl_v_ne_";
            case NativeCpuWorldgenBridge.DIM_END -> "gl_v_en_";
            default -> "";
        };
    }

    private static MemorySegment copyIntArrayOffHeap(final Arena arena, final int[] src) {
        final int[] safe = (src == null || src.length == 0) ? new int[] { 0 } : src;
        return arena.allocateFrom(ValueLayout.JAVA_INT, safe);
    }

    private static MemorySegment copyDoubleArrayOffHeap(final Arena arena, final double[] src) {
        final double[] safe = (src == null || src.length == 0) ? new double[] { 0.0 } : src;
        return arena.allocateFrom(ValueLayout.JAVA_DOUBLE, safe);
    }

    private static MemorySegment copyByteArrayOffHeap(final Arena arena, final byte[] src) {
        final byte[] safe = (src == null || src.length == 0) ? new byte[] { 0 } : src;
        return arena.allocateFrom(ValueLayout.JAVA_BYTE, safe);
    }

    private static MemorySegment copyLongArrayOffHeap(final Arena arena, final long[] src) {
        final long[] safe = (src == null || src.length == 0) ? new long[] { 0L, 0L } : src;
        return arena.allocateFrom(ValueLayout.JAVA_LONG, safe);
    }

    private static String sanitizeDim(final String dimId) {
        final StringBuilder sb = new StringBuilder(dimId.length());
        for (int i = 0; i < dimId.length(); i++) {
            final char ch = dimId.charAt(i);
            sb.append(Character.isLetterOrDigit(ch) ? ch : '_');
        }
        return sb.toString();
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        this.lowerExecutor.shutdownNow();
        this.biomeKernels.clear();
        this.terrainSurfaceKernels.clear();
        this.prelimCornerCache.clear();
        this.surfaceAppliedChunks.clear();
        this.zeroMotionDiffSurfaceChunks.clear();
        THREAD_BIOME_SCRATCH.remove();
        THREAD_SURFACE_SCRATCH.remove();
        this.aotCompiler.close();
    }
}
