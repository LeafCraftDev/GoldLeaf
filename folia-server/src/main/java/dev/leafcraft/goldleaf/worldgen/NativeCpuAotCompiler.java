package dev.leafcraft.goldleaf.worldgen;

import com.mojang.logging.LogUtils;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapSlabPool;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptModule;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter.EmitOptions;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter.TranspiledArtifact;
import io.github.dailystruggle.bytecode.transpile.CpuSimdCBackendEmitter;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Hardened opt-in datapack AOT C11/SIMD compiler and LRU-bounded native library cache
 * ({@code goldleaf-ADR-029} §1.2).
 *
 * <p>Enforces all ADR-029 security and lifecycle guardrails:
 * <ul>
 *   <li><b>Strict IR-only emission:</b> Emits C11 solely through {@link CpuSimdCBackendEmitter}
 *       with zero raw datapack strings/comments/paths.</li>
 *   <li><b>Off-tick sandboxed compilation ({@code S-005}):</b> Compiles exclusively on a dedicated
 *       background daemon executor inside a bounded subprocess with explicit wall-clock timeout
 *       and virtual-memory {@code ulimit -v} cap.</li>
 *   <li><b>Owner-only permissions &amp; SHA-256 verification:</b> Enforces {@code 0700}/{@code 0600}
 *       POSIX permissions and verifies the cached {@code .so} SHA-256 digest immediately before
 *       {@link SymbolLookup#libraryLookup} to prevent TOCTOU/tampering on shared hosts.</li>
 *   <li><b>Safe concurrent LRU {@link Arena} eviction ({@code S-002}, {@code [DSN-1]}):</b> Caps
 *       concurrently loaded libraries at {@code maxLoadedLibs}; each {@link LoadedAotLibrary}
 *       guards downcalls with a {@link ReentrantReadWriteLock} + {@code retired} flag so eviction
 *       and {@link #close()} wait for in-flight downcalls to drain and mechanically prevent
 *       re-entry or use-after-close.</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-029
 * @trace S-002, S-004, S-005
 */
public final class NativeCpuAotCompiler implements AutoCloseable {

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS = Set.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE
    );
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS = Set.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE
    );

    public record AotConfig(
        boolean enabled,
        int timeoutSec,
        int maxMemMb,
        int maxLoadedLibs,
        String compilerExecutable
    ) {
        public AotConfig {
            if (timeoutSec < 1 || timeoutSec > 120) {
                throw new IllegalArgumentException("timeoutSec must be in [1, 120], got " + timeoutSec);
            }
            if (maxMemMb < 128 || maxMemMb > 2048) {
                throw new IllegalArgumentException("maxMemMb must be in [128, 2048], got " + maxMemMb);
            }
            if (maxLoadedLibs < 1 || maxLoadedLibs > 32) {
                throw new IllegalArgumentException("maxLoadedLibs must be in [1, 32], got " + maxLoadedLibs);
            }
        }
    }

    /**
     * Loaded AOT shared library whose {@link Arena} lifecycle is protected by a
     * {@link ReentrantReadWriteLock} + {@code retired} barrier ({@code [DSN-1]}, {@code S-002}).
     */
    public static final class LoadedAotLibrary {
        private final String cacheKey;
        private final String entrySymbol;
        private final String kernel3DSymbol;
        private final Arena arena;
        private final SymbolLookup lookup;
        private final Linker linker;
        private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();
        private volatile boolean retired;
        private volatile boolean arenaClosed;
        private volatile MethodHandle biomeClimate6Handle;
        private volatile MethodHandle biomeRTreeHandle;
        private volatile MethodHandle sectionPaletteFillHandle;
        private volatile MethodHandle terrainU8Handle;
        private volatile MethodHandle terrainU8BeardHandle;
        private volatile MethodHandle applyVanillaSurfaceHandle;
        private volatile MethodHandle applyTerrainAquiferHandle;

        private LoadedAotLibrary(
            final String cacheKey,
            final String entrySymbol,
            final String kernel3DSymbol,
            final Arena arena,
            final SymbolLookup lookup
        ) {
            this.cacheKey = cacheKey;
            this.entrySymbol = entrySymbol;
            this.kernel3DSymbol = kernel3DSymbol;
            this.arena = arena;
            this.lookup = lookup;
            this.linker = Linker.nativeLinker();
        }

        public String cacheKey() {
            return this.cacheKey;
        }

        public String entrySymbol() {
            return this.entrySymbol;
        }

        public String kernel3DSymbol() {
            return this.kernel3DSymbol;
        }

        public boolean isClosed() {
            return this.arenaClosed;
        }

        /**
         * Invokes an exported 3D FP64 grid kernel {@code (double* out, int dx, int dy, int dz,
         * double ox, double oy, double oz, double scale, long seed) -> int} via non-critical FFM
         * while holding the shared lifecycle read lock. Returns {@code false} if retired.
         */
        public boolean tryInvokeGrid3DFp64Seeded(
            final double[] outBuffer,
            final int dimX,
            final int dimY,
            final int dimZ,
            final double originX,
            final double originY,
            final double originZ,
            final double scale,
            final long seed,
            final NativeOffHeapSlabPool slabPool
        ) {
            final int total = dimX * dimY * dimZ;
            if (outBuffer == null || total <= 0 || outBuffer.length < total || this.kernel3DSymbol == null) {
                return false;
            }
            this.lifecycleLock.readLock().lock();
            try {
                if (this.retired || this.arenaClosed) {
                    return false;
                }
                final long neededBytes = (long) total * Double.BYTES;
                if (slabPool == null || neededBytes > slabPool.slabBytes()) {
                    return false;
                }
                try (NativeOffHeapSlabPool.Slab slab = slabPool.tryAcquire(neededBytes)) {
                    if (slab == null) {
                        return false;
                    }
                    final MemorySegment outSeg = slab.segment().asSlice(0L, neededBytes);
                    final MethodHandle mh = this.linker.downcallHandle(
                        this.lookup.findOrThrow(this.kernel3DSymbol),
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
                            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_LONG
                        )
                    );
                    final int rc = (int) mh.invokeExact(outSeg, dimX, dimY, dimZ, originX, originY, originZ, scale, seed);
                    if (rc != 0) {
                        return false;
                    }
                    MemorySegment.copy(outSeg, ValueLayout.JAVA_DOUBLE, 0L, outBuffer, 0, total);
                    return true;
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-AOT S-004] AOT kernel '{}' invocation failed: {}", this.kernel3DSymbol, t.getMessage());
                    return false;
                }
            } finally {
                this.lifecycleLock.readLock().unlock();
            }
        }

        /**
         * Invokes {@code gl_cpu_biome_climate6_chunk(int ox, int oy, int oz, int quartSizeY, float* out) -> int}
         * via cached non-critical FFM downcall over a caller-owned off-heap {@link MemorySegment}.
         */
        public boolean tryInvokeBiomeClimate6Chunk(
            final int originBx,
            final int originBy,
            final int originBz,
            final int quartSizeY,
            final MemorySegment outInterleaved6
        ) {
            if (outInterleaved6 == null || quartSizeY <= 0) {
                return false;
            }
            this.lifecycleLock.readLock().lock();
            try {
                if (this.retired || this.arenaClosed) {
                    return false;
                }
                MethodHandle mh = this.biomeClimate6Handle;
                if (mh == null) {
                    mh = this.linker.downcallHandle(
                        this.lookup.findOrThrow(CpuSimdCBackendEmitter.BIOME_CLIMATE6_KERNEL_NAME),
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS
                        )
                    );
                    this.biomeClimate6Handle = mh;
                }
                final int rc = (int) mh.invokeExact(originBx, originBy, originBz, quartSizeY, outInterleaved6);
                return rc == 0;
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Biome climate6 downcall failed: {}", t.getMessage());
                return false;
            } finally {
                this.lifecycleLock.readLock().unlock();
            }
        }

        /**
         * Invokes {@code gl_cpu_section_palette_fill_chunk(int ox, int oy, int oz, int sections,
         * int seaLevel, int deepFluidY, uint32* outWords, uint16* outMeta) -> int} via cached
         * non-critical FFM downcall over off-heap {@link MemorySegment}s (e.g. {@link CompactSectionWritebackBuffer}).
         */
        public boolean tryInvokeSectionPaletteFillChunk(
            final int originBx,
            final int originBy,
            final int originBz,
            final int sectionCount,
            final int seaLevel,
            final int deepFluidY,
            final MemorySegment outWords,
            final MemorySegment outMeta
        ) {
            if (outWords == null || outMeta == null || sectionCount <= 0) {
                return false;
            }
            this.lifecycleLock.readLock().lock();
            try {
                if (this.retired || this.arenaClosed) {
                    return false;
                }
                MethodHandle mh = this.sectionPaletteFillHandle;
                if (mh == null) {
                    mh = this.linker.downcallHandle(
                        this.lookup.findOrThrow(CpuSimdCBackendEmitter.SECTION_PALETTE_FILL_KERNEL_NAME),
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS
                        )
                    );
                    this.sectionPaletteFillHandle = mh;
                }
                final int rc = (int) mh.invokeExact(
                    originBx, originBy, originBz, sectionCount, seaLevel, deepFluidY, outWords, outMeta
                );
                return rc == 0;
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Section palette fill downcall failed: {}", t.getMessage());
                return false;
            } finally {
                this.lifecycleLock.readLock().unlock();
            }
        }

        /**
         * Invokes {@code gl_cpu_biome_rtree_chunk(int ox, int oy, int oz, int quartSizeY, uint8_t* out) -> int}
         * via cached non-critical FFM downcall.
         */
        public boolean tryInvokeBiomeRTreeChunk(
            final int originBx,
            final int originBy,
            final int originBz,
            final int quartSizeY,
            final MemorySegment outBiomes
        ) {
            if (outBiomes == null || quartSizeY <= 0) {
                return false;
            }
            this.lifecycleLock.readLock().lock();
            try {
                if (this.retired || this.arenaClosed) {
                    return false;
                }
                MethodHandle mh = this.biomeRTreeHandle;
                if (mh == null) {
                    mh = this.linker.downcallHandle(
                        this.lookup.findOrThrow(OpenClToCpuC11Adapter.BIOME_RTREE_KERNEL_NAME),
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                        )
                    );
                    this.biomeRTreeHandle = mh;
                }
                final int rc = (int) mh.invokeExact(originBx, originBy, originBz, quartSizeY, outBiomes);
                return rc == 0;
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Biome R-Tree downcall failed: {}", t.getMessage());
                return false;
            } finally {
                this.lifecycleLock.readLock().unlock();
            }
        }

        /**
         * Invokes {@code gl_cpu_terrain_u8_chunk(int ox, int oy, int oz, int secCount, int seaLevel,
         * int deepFluidY, int defaultFluidIsAir, uint8_t* outVoxels) -> int} via cached non-critical FFM.
         */
        public boolean tryInvokeTerrainU8Chunk(
            final int originBx,
            final int originBy,
            final int originBz,
            final int sectionCount,
            final int seaLevel,
            final int deepFluidY,
            final int defaultFluidIsAir,
            final MemorySegment outVoxels
        ) {
            if (outVoxels == null || sectionCount <= 0) {
                return false;
            }
            this.lifecycleLock.readLock().lock();
            try {
                if (this.retired || this.arenaClosed) {
                    return false;
                }
                MethodHandle mh = this.terrainU8Handle;
                if (mh == null) {
                    mh = this.linker.downcallHandle(
                        this.lookup.findOrThrow(CpuSimdCBackendEmitter.TERRAIN_U8_KERNEL_NAME),
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                        )
                    );
                    this.terrainU8Handle = mh;
                }
                final int rc = (int) mh.invokeExact(
                    originBx, originBy, originBz, sectionCount, seaLevel, deepFluidY, defaultFluidIsAir, outVoxels
                );
                return rc == 0;
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Terrain u8 downcall failed: {}", t.getMessage());
                return false;
            } finally {
                this.lifecycleLock.readLock().unlock();
            }
        }

        /**
         * Invokes {@code gl_cpu_terrain_u8_chunk_beard(..., const int32_t* beardItems8, int beardCount) -> int}
         * via cached non-critical FFM.
         */
        public boolean tryInvokeTerrainU8ChunkBeard(
            final int originBx,
            final int originBy,
            final int originBz,
            final int sectionCount,
            final int seaLevel,
            final int deepFluidY,
            final int defaultFluidIsAir,
            final MemorySegment outVoxels,
            final @Nullable MemorySegment beardItems8,
            final int beardCount
        ) {
            if (outVoxels == null || sectionCount <= 0 || beardCount < 0 || (beardCount > 0 && beardItems8 == null)) {
                return false;
            }
            this.lifecycleLock.readLock().lock();
            try {
                if (this.retired || this.arenaClosed) {
                    return false;
                }
                MethodHandle mh = this.terrainU8BeardHandle;
                if (mh == null) {
                    mh = this.linker.downcallHandle(
                        this.lookup.findOrThrow(CpuSimdCBackendEmitter.TERRAIN_U8_BEARD_KERNEL_NAME),
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT
                        )
                    );
                    this.terrainU8BeardHandle = mh;
                }
                final MemorySegment beardSeg = beardItems8 != null ? beardItems8 : MemorySegment.NULL;
                final int rc = (int) mh.invokeExact(
                    originBx, originBy, originBz, sectionCount, seaLevel, deepFluidY, defaultFluidIsAir,
                    outVoxels, beardSeg, beardCount
                );
                return rc == 0;
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Terrain u8 beard downcall failed: {}", t.getMessage());
                return false;
            } finally {
                this.lifecycleLock.readLock().unlock();
            }
        }

        /**
         * Invokes {@code gl_cpu_apply_vanilla_surface_chunk(...)} via cached non-critical FFM.
         */
        public boolean tryInvokeApplyVanillaSurfaceChunk(
            final MemorySegment outVoxels,
            final MemorySegment outMeta,
            final MemorySegment outChunkFlag,
            final int originBx,
            final int originBy,
            final int originBz,
            final MemorySegment chunkBiomesHalo,
            final MemorySegment prelimCorners4,
            final int sectionCount,
            final int minBlockY,
            final long biomeZoomSeed,
            final @Nullable MemorySegment outHeightmaps
        ) {
            if (outVoxels == null || outMeta == null || outChunkFlag == null || chunkBiomesHalo == null || prelimCorners4 == null || sectionCount <= 0) {
                return false;
            }
            this.lifecycleLock.readLock().lock();
            try {
                if (this.retired || this.arenaClosed) {
                    return false;
                }
                MethodHandle mh = this.applyVanillaSurfaceHandle;
                if (mh == null) {
                    mh = this.linker.downcallHandle(
                        this.lookup.findOrThrow(OpenClToCpuC11Adapter.SURFACE_CPU_KERNEL_NAME),
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                            ValueLayout.ADDRESS
                        )
                    );
                    this.applyVanillaSurfaceHandle = mh;
                }
                final MemorySegment hmSeg = outHeightmaps != null ? outHeightmaps : MemorySegment.NULL;
                final int rc = (int) mh.invokeExact(
                    outVoxels, outMeta, outChunkFlag,
                    originBx, originBy, originBz,
                    chunkBiomesHalo, prelimCorners4,
                    sectionCount, minBlockY, biomeZoomSeed,
                    hmSeg
                );
                return rc == 0;
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Vanilla surface C11 downcall failed: {}", t.getMessage());
                return false;
            } finally {
                this.lifecycleLock.readLock().unlock();
            }
        }

        /**
         * Invokes {@code gl_cpu_apply_terrain_aquifer_chunk(...)} via cached non-critical FFM.
         */
        public boolean tryInvokeApplyTerrainAquiferChunk(
            final MemorySegment outVoxels,
            final int originBx,
            final int originBy,
            final int originBz,
            final int sectionCount,
            final int seaLevel,
            final int deepFluidY,
            final int defaultFluidIsAir,
            final long aqSeedLo,
            final long aqSeedHi,
            final MemorySegment outFluidEvents,
            final int maxFluidEvents,
            final MemorySegment outFluidEventCount
        ) {
            if (outVoxels == null || outFluidEvents == null || outFluidEventCount == null || sectionCount <= 0 || maxFluidEvents < 0) {
                return false;
            }
            this.lifecycleLock.readLock().lock();
            try {
                if (this.retired || this.arenaClosed) {
                    return false;
                }
                MethodHandle mh = this.applyTerrainAquiferHandle;
                if (mh == null) {
                    mh = this.linker.downcallHandle(
                        this.lookup.findOrThrow(GpuCarverAquiferCompiler.CPU_TERRAIN_AQUIFER_KERNEL_NAME),
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                        )
                    );
                    this.applyTerrainAquiferHandle = mh;
                }
                final int rc = (int) mh.invokeExact(
                    outVoxels,
                    originBx, originBy, originBz,
                    sectionCount, seaLevel, deepFluidY, defaultFluidIsAir,
                    aqSeedLo, aqSeedHi,
                    outFluidEvents, maxFluidEvents, outFluidEventCount
                );
                return rc == 0;
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Terrain aquifer C11 downcall failed: {}", t.getMessage());
                return false;
            } finally {
                this.lifecycleLock.readLock().unlock();
            }
        }

        void retireAndClose() {
            this.retired = true;
            this.lifecycleLock.writeLock().lock();
            try {
                if (!this.arenaClosed) {
                    this.arena.close();
                    this.arenaClosed = true;
                }
            } finally {
                this.lifecycleLock.writeLock().unlock();
            }
        }
    }

    private final Path cacheDir;
    private final AotConfig config;
    private final ExecutorService compilerExecutor;
    private final ConcurrentHashMap<String, Object> keyLocks = new ConcurrentHashMap<>();
    private final LinkedHashMap<String, LoadedAotLibrary> loadedLru;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger evictedCount = new AtomicInteger();

    public NativeCpuAotCompiler(final Path cacheDir, final AotConfig config) {
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir");
        this.config = Objects.requireNonNull(config, "config");
        this.compilerExecutor = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "goldleaf-native-cpu-aot");
            t.setDaemon(true);
            return t;
        });
        // Rule D-011: bounded compiled AOT shared-library registry (default <= 8 entries) with high revisitation.
        this.loadedLru = new LinkedHashMap<>(16, 0.75f, true);
    }

    public int loadedLibraryCount() {
        synchronized (this.loadedLru) {
            return this.loadedLru.size();
        }
    }

    public int evictedCount() {
        return this.evictedCount.get();
    }

    /**
     * Asynchronously compiles (or loads verified cached) {@code module} on the background AOT
     * executor ({@code S-005}). Returns {@link Optional#empty()} when disabled, closed, or on any
     * sandbox/compiler/integrity failure ({@code S-004}).
     */
    public CompletableFuture<Optional<LoadedAotLibrary>> compileOrLoadAsync(
        final ConceptModule module,
        final EmitOptions options
    ) {
        Objects.requireNonNull(module, "module");
        Objects.requireNonNull(options, "options");
        if (!this.config.enabled() || this.closed.get()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return CompletableFuture.supplyAsync(() -> compileOrLoadSync(module, options), this.compilerExecutor);
    }

    /**
     * Asynchronously compiles (or loads verified cached) a pre-emitted {@link TranspiledArtifact}
     * from {@link CpuSimdCBackendEmitter} on the background AOT executor ({@code S-005}).
     */
    public CompletableFuture<Optional<LoadedAotLibrary>> compileArtifactAsync(final TranspiledArtifact artifact) {
        Objects.requireNonNull(artifact, "artifact");
        if (!this.config.enabled() || this.closed.get()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return CompletableFuture.supplyAsync(() -> compileArtifactSync(artifact), this.compilerExecutor);
    }

    /**
     * Asynchronously compiles (or loads verified cached) generated host C11 source exporting
     * {@code entrySymbol} and {@code goldleaf_worldgen_abi_version()} on the background executor
     * ({@code S-005}).
     */
    public CompletableFuture<Optional<LoadedAotLibrary>> compileSourceAsync(final String cSource, final String entrySymbol) {
        Objects.requireNonNull(cSource, "cSource");
        Objects.requireNonNull(entrySymbol, "entrySymbol");
        if (!this.config.enabled() || this.closed.get()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return CompletableFuture.supplyAsync(() -> compileSourceSync(cSource, entrySymbol, entrySymbol), this.compilerExecutor);
    }

    Optional<LoadedAotLibrary> compileOrLoadSync(final ConceptModule module, final EmitOptions options) {
        if (!this.config.enabled() || this.closed.get()) {
            return Optional.empty();
        }
        final TranspiledArtifact artifact;
        try {
            artifact = ConceptBackendEmitter.resolveBackend(CpuSimdCBackendEmitter.BACKEND_ID).emit(module, options);
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-AOT S-004] Strict IR-only C11 emission rejected module: {}", ex.getMessage());
            return Optional.empty();
        }
        return compileArtifactSync(artifact);
    }

    Optional<LoadedAotLibrary> compileArtifactSync(final TranspiledArtifact artifact) {
        return compileSourceSync(artifact.sourceCode(), artifact.entryFunctionName(), artifact.kernel3DName());
    }

    Optional<LoadedAotLibrary> compileSourceSync(final String cSource, final String entrySymbol, final String kernelSymbol) {
        if (!this.config.enabled() || this.closed.get()) {
            return Optional.empty();
        }
        final String compiler = resolveCompiler(this.config.compilerExecutable());
        final String cacheKey = computeCacheKey(cSource, compiler == null ? "none" : compiler);

        synchronized (this.loadedLru) {
            final LoadedAotLibrary cached = this.loadedLru.get(cacheKey);
            if (cached != null && !cached.isClosed()) {
                return Optional.of(cached);
            }
        }

        final Object lock = this.keyLocks.computeIfAbsent(cacheKey, k -> new Object());
        synchronized (lock) {
            synchronized (this.loadedLru) {
                final LoadedAotLibrary cached = this.loadedLru.get(cacheKey);
                if (cached != null && !cached.isClosed()) {
                    return Optional.of(cached);
                }
            }
            try {
                ensureSecureCacheDir();
                final String libExt = isWindowsHost() ? ".dll" : ".so";
                final Path soPath = this.cacheDir.resolve(cacheKey + libExt);
                final Path shaPath = this.cacheDir.resolve(cacheKey + ".sha256");

                if (Files.isRegularFile(soPath) && Files.isRegularFile(shaPath)) {
                    if (!verifyDigest(soPath, shaPath)) {
                        LOGGER.warn("[GoldLeaf-AOT S-004] Corrupt or tampered cached AOT library '{}' rejected (SHA-256 mismatch); falling back to Tier 0 Java.", soPath.getFileName());
                        return Optional.empty();
                    }
                } else {
                    if (compiler == null) {
                        LOGGER.warn("[GoldLeaf-AOT S-004] No host C compiler available for datapack AOT compilation; falling back to Tier 0 Java.");
                        return Optional.empty();
                    }
                    if (!compileToCacheLocked(compiler, cacheKey, cSource, soPath, shaPath)) {
                        return Optional.empty();
                    }
                    if (!verifyDigest(soPath, shaPath)) {
                        LOGGER.warn("[GoldLeaf-AOT S-004] Post-compile SHA-256 verification failed for '{}'; falling back to Tier 0 Java.", soPath.getFileName());
                        return Optional.empty();
                    }
                }

                return loadAndRegisterLibrary(cacheKey, entrySymbol, kernelSymbol, soPath);
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                LOGGER.warn("[GoldLeaf-AOT S-004] Datapack AOT compilation/load interrupted for key '{}': {}", cacheKey, ex.getMessage());
                return Optional.empty();
            } catch (final Exception ex) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Datapack AOT compilation/load failed for key '{}': {}", cacheKey, ex.getMessage());
                return Optional.empty();
            }
        }
    }

    private boolean compileToCacheLocked(
        final String compiler,
        final String cacheKey,
        final String cSource,
        final Path finalSoPath,
        final Path finalShaPath
    ) throws IOException, InterruptedException {
        final Path tmpSrc = Files.createTempFile(this.cacheDir, cacheKey + "_", ".c");
        final String tmpLibSuffix = isWindowsHost() ? ".dll.tmp" : ".so.tmp";
        final Path tmpSo = Files.createTempFile(this.cacheDir, cacheKey + "_", tmpLibSuffix);
        final Path tmpSha = Files.createTempFile(this.cacheDir, cacheKey + "_", ".sha256.tmp");
        try {
            Files.writeString(tmpSrc, cSource, StandardCharsets.UTF_8);
            setOwnerOnlyFilePerms(tmpSrc);

            final long maxMemKb = (long) this.config.maxMemMb() * 1024L;
            final List<String> cmd = buildSandboxedCompileCommand(compiler, tmpSrc, tmpSo, maxMemKb);
            final Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            final boolean finished;
            try {
                finished = proc.waitFor(this.config.timeoutSec(), TimeUnit.SECONDS);
            } catch (final InterruptedException ex) {
                proc.destroyForcibly();
                Thread.currentThread().interrupt();
                return false;
            }
            if (!finished) {
                proc.destroyForcibly();
                LOGGER.warn("[GoldLeaf-AOT S-004] Datapack AOT compile timed out after {}s for '{}'; falling back to Tier 0 Java.",
                    this.config.timeoutSec(), cacheKey);
                return false;
            }
            final String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (proc.exitValue() != 0) {
                LOGGER.warn("[GoldLeaf-AOT S-004] Datapack AOT compile exited with {} for '{}': {}",
                    proc.exitValue(), cacheKey, output.trim());
                return false;
            }
            setOwnerOnlyFilePerms(tmpSo);
            final String digest = sha256Hex(Files.readAllBytes(tmpSo));
            Files.writeString(tmpSha, digest, StandardCharsets.UTF_8);
            setOwnerOnlyFilePerms(tmpSha);

            atomicMove(tmpSo, finalSoPath);
            atomicMove(tmpSha, finalShaPath);
            return true;
        } finally {
            Files.deleteIfExists(tmpSrc);
            Files.deleteIfExists(tmpSo);
            Files.deleteIfExists(tmpSha);
        }
    }

    private Optional<LoadedAotLibrary> loadAndRegisterLibrary(
        final String cacheKey,
        final String entrySymbol,
        final String kernel3DSymbol,
        final Path soPath
    ) {
        final Arena arena = Arena.ofShared();
        try {
            final SymbolLookup lookup = SymbolLookup.libraryLookup(soPath, arena);
            final MethodHandle abiFn = Linker.nativeLinker().downcallHandle(
                lookup.findOrThrow("goldleaf_worldgen_abi_version"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT)
            );
            final int abi = (int) abiFn.invokeExact();
            if (abi != CpuSimdCBackendEmitter.ABI_VERSION) {
                arena.close();
                LOGGER.warn("[GoldLeaf-AOT S-004] AOT library '{}' ABI mismatch (got {}, expected {}); falling back to Tier 0 Java.",
                    cacheKey, abi, CpuSimdCBackendEmitter.ABI_VERSION);
                return Optional.empty();
            }

            final LoadedAotLibrary loaded = new LoadedAotLibrary(
                cacheKey,
                entrySymbol,
                kernel3DSymbol,
                arena,
                lookup
            );

            final List<LoadedAotLibrary> toEvict = new ArrayList<>();
            synchronized (this.loadedLru) {
                if (this.closed.get()) {
                    toEvict.add(loaded);
                } else {
                    final LoadedAotLibrary prev = this.loadedLru.put(cacheKey, loaded);
                    if (prev != null && prev != loaded) {
                        toEvict.add(prev);
                    }
                    while (this.loadedLru.size() > this.config.maxLoadedLibs()) {
                        final Map.Entry<String, LoadedAotLibrary> eldest = this.loadedLru.entrySet().iterator().next();
                        this.loadedLru.remove(eldest.getKey());
                        toEvict.add(eldest.getValue());
                        this.evictedCount.incrementAndGet();
                    }
                }
            }
            for (final LoadedAotLibrary ev : toEvict) {
                ev.retireAndClose();
            }
            if (this.closed.get()) {
                return Optional.empty();
            }
            return Optional.of(loaded);
        } catch (final Throwable t) {
            arena.close();
            LOGGER.warn("[GoldLeaf-AOT S-004] Failed loading AOT library '{}': {}", cacheKey, t.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        this.compilerExecutor.shutdownNow();
        final List<LoadedAotLibrary> all;
        synchronized (this.loadedLru) {
            all = new ArrayList<>(this.loadedLru.values());
            this.loadedLru.clear();
        }
        for (final LoadedAotLibrary lib : all) {
            lib.retireAndClose();
        }
    }

    private void ensureSecureCacheDir() throws IOException {
        Files.createDirectories(this.cacheDir);
        try {
            Files.setPosixFilePermissions(this.cacheDir, OWNER_DIR_PERMS);
        } catch (final UnsupportedOperationException ignored) {
            // Non-POSIX filesystem
        }
    }

    private static void setOwnerOnlyFilePerms(final Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, OWNER_FILE_PERMS);
        } catch (final UnsupportedOperationException ignored) {
            // Non-POSIX filesystem
        }
    }

    private static boolean isWindowsHost() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static List<String> buildSandboxedCompileCommand(
        final String compiler,
        final Path srcPath,
        final Path outSoPath,
        final long maxMemKb
    ) {
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("linux") && Files.isExecutable(Path.of("/bin/sh"))) {
            // Strictly positional arguments: zero user/datapack strings interpolated into the shell command.
            // Works on x86_64 as well as nonstandard CPU architectures (aarch64, riscv64, ppc64le) via -march=native.
            return List.of(
                "/bin/sh", "-c",
                "ulimit -v " + maxMemKb + " 2>/dev/null || true; exec \"$1\" -std=c11 -O3 -ftree-vectorize -march=native -ffp-contract=off -fno-math-errno -fno-trapping-math -shared -fPIC -fvisibility=hidden -Wall -Wextra -Werror -Wno-unused-function -Wno-unused-variable -Wno-unused-but-set-variable -Wno-sign-compare -Wno-parentheses-equality \"$2\" -lm -o \"$3\"",
                "goldleaf-aot",
                compiler,
                srcPath.toString(),
                outSoPath.toString()
            );
        }
        if (os.contains("win")) {
            return List.of(
                compiler,
                "-std=c11", "-O3", "-ftree-vectorize", "-march=native", "-ffp-contract=off", "-fno-math-errno", "-fno-trapping-math",
                "-shared", "-static-libgcc",
                "-Wall", "-Wextra", "-Werror", "-Wno-unused-function", "-Wno-unused-variable", "-Wno-unused-but-set-variable", "-Wno-sign-compare", "-Wno-parentheses-equality",
                srcPath.toString(), "-lm", "-o", outSoPath.toString()
            );
        }
        return List.of(
            compiler,
            "-std=c11", "-O3", "-ftree-vectorize", "-march=native", "-ffp-contract=off", "-fno-math-errno", "-fno-trapping-math",
            "-shared", "-fPIC", "-fvisibility=hidden",
            "-Wall", "-Wextra", "-Werror", "-Wno-unused-function", "-Wno-unused-variable", "-Wno-unused-but-set-variable", "-Wno-sign-compare", "-Wno-parentheses-equality",
            srcPath.toString(), "-lm", "-o", outSoPath.toString()
        );
    }

    private static @Nullable String resolveCompiler(final @Nullable String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            final Path p = Path.of(explicit);
            return Files.isExecutable(p) ? p.toString() : null;
        }
        if (isWindowsHost()) {
            final List<String> winCandidates = new ArrayList<>(List.of(
                "C:\\Program Files\\LLVM\\bin\\clang.exe",
                "C:\\msys64\\ucrt64\\bin\\clang.exe",
                "C:\\msys64\\ucrt64\\bin\\gcc.exe",
                "C:\\msys64\\mingw64\\bin\\gcc.exe"
            ));
            final String pathEnv = System.getenv("PATH");
            if (pathEnv != null && !pathEnv.isBlank()) {
                for (final String dir : pathEnv.split(";")) {
                    if (!dir.isBlank()) {
                        winCandidates.add(dir + "\\clang.exe");
                        winCandidates.add(dir + "\\gcc.exe");
                    }
                }
            }
            for (final String candidate : winCandidates) {
                try {
                    if (Files.isExecutable(Path.of(candidate))) {
                        return candidate;
                    }
                } catch (final RuntimeException ignored) {
                    // Skip malformed PATH entry
                }
            }
            return null;
        }
        for (final String candidate : List.of("/usr/bin/clang", "/usr/bin/gcc", "/usr/local/bin/clang", "/usr/local/bin/gcc")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean verifyDigest(final Path soPath, final Path shaPath) throws IOException {
        final String expected = Files.readString(shaPath, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
        if (expected.length() != 64) {
            return false;
        }
        final String actual = sha256Hex(Files.readAllBytes(soPath));
        return expected.equals(actual);
    }

    private static void atomicMove(final Path src, final Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException ex) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static String computeCacheKey(final String cSource, final String compilerId) {
        final String os = System.getProperty("os.name", "unknown").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        final String arch = System.getProperty("os.arch", "unknown").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        final String payload = os + "|" + arch + "|" + compilerId + "|" + CpuSimdCBackendEmitter.ABI_VERSION + "|" + cSource;
        return "gl_aot_" + sha256Hex(payload.getBytes(StandardCharsets.UTF_8)).substring(0, 24);
    }

    private static String sha256Hex(final byte[] bytes) {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
