package dev.leafcraft.goldleaf.worldgen;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/**
 * Fixed {@code O(worker threads)} pooled unpacked off-heap working arena for unpublished
 * {@code ProtoChunk} feature generation ({@code goldleaf-ADR-030}, {@code goldleaf-ADR-045},
 * {@code goldleaf-ADR-053}).
 *
 * <p>Lazily unpacks mutated sections into aligned {@code 16 KiB} ({@code int32[4096]}) off-heap
 * runtime-state-ID buffers backed by {@link NativeOffHeapAllocator}, eliminating per-section
 * {@code ActiveSlab} promotion churn and cohort mixing while providing raw {@code int32_t*}
 * pointers for C11 feature passes. On {@link #endScope(Scope)} (always invoked in {@code finally}),
 * dirty sections commit once via C11 flat-bitpack into strictly immutable
 * {@code BLOCK_MODE_FLAT_BITPACK} slices in {@link GoldLeafActivePinnedArena} for O(1) neighbor
 * {@code FEATURES} and {@code LIGHT} reads (while {@code LcaDirectSectionSerializer} compresses
 * clean flat slices once to {@code BLOCK_MODE_DELTA_ROARING} on disk save), and clean mounts
 * restore the original backing with zero re-encoding ({@code S-001}, {@code S-002}, {@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-030, goldleaf-ADR-045, goldleaf-ADR-053
 * @trace S-001, S-002, S-004, S-005
 */
public final class OffHeapFeatureWorkingArena {

    public static final int SECTION_VOXELS = 4096;
    /**
     * Minimum existing dirty-overlay cardinality before a general {@code FEATURES} scope unpacks
     * an existing `.lca` section into a {@code 16 KiB} working buffer; sparser edits stay overlaid
     * on the untouched immutable {@code Delta-Roaring} base ({@code goldleaf-ADR-045}).
     */
    public static final int SPARSE_MOUNT_THRESHOLD = 64;
    private static final long SECTION_BYTES = (long) SECTION_VOXELS * Integer.BYTES;
    private static final int MAX_SLOTS_PER_WORKER = 256;

    private static final OffHeapFeatureWorkingArena GLOBAL =
        new OffHeapFeatureWorkingArena(GoldLeafActivePinnedArena.global());
    private static final org.slf4j.Logger LOGGER =
        org.slf4j.LoggerFactory.getLogger(OffHeapFeatureWorkingArena.class);
    private static final java.util.concurrent.atomic.AtomicInteger SATURATION_LOG_COUNT =
        new java.util.concurrent.atomic.AtomicInteger();

    private final GoldLeafActivePinnedArena slabArena;
    private final CopyOnWriteArrayList<WorkerPool> allPools = new CopyOnWriteArrayList<>();
    private final ThreadLocal<WorkerPool> workerPool = ThreadLocal.withInitial(() -> {
        final WorkerPool pool = new WorkerPool();
        this.allPools.add(pool);
        return pool;
    });
    private final ThreadLocal<@Nullable Scope> activeScope = new ThreadLocal<>();

    public OffHeapFeatureWorkingArena(final GoldLeafActivePinnedArena slabArena) {
        this.slabArena = Objects.requireNonNull(slabArena, "slabArena");
    }

    public static OffHeapFeatureWorkingArena global() {
        return GLOBAL;
    }

    /**
     * Begins a scoped single-writer {@code FEATURES} working session on the calling worker thread.
     * Callers MUST pair every returned non-null {@link Scope} with {@link #endScope(Scope)} in a
     * {@code finally} block ({@code S-002}).
     */
    public Scope beginScope(final @Nullable String worldId) {
        return beginScope(worldId, false);
    }

    /**
     * Begins a scoped single-writer working session on the calling worker thread.
     *
     * @param worldId    optional dimension identifier for slab attribution
     * @param forceMount when {@code true}, mounts even sparse sections (e.g. dense terrain fill or
     *                   native C11 feature kernels); when {@code false}, sparse writes below
     *                   {@link #SPARSE_MOUNT_THRESHOLD} stay overlaid on the `.lca` base
     */
    public Scope beginScope(final @Nullable String worldId, final boolean forceMount) {
        final Scope prev = this.activeScope.get();
        final WorkerPool pool = this.workerPool.get();
        final int baseSlot = prev != null ? prev.baseSlot + prev.mountedCount : 0;
        final Scope scope = new Scope(pool, prev, worldId, baseSlot, forceMount);
        this.activeScope.set(scope);
        return scope;
    }

    /**
     * Returns whether the calling thread currently holds an active working scope on this arena.
     */
    public boolean isScopeActive() {
        return this.activeScope.get() != null;
    }

    /**
     * Convenience helper for Layer 2 batch writers (such as {@link GpuOrePlacementEngine}):
     * returns the section's mounted {@link WorkingSectionBacking}, lazily mounting it into the
     * active scope if one is present on this thread.
     */
    public @Nullable WorkingSectionBacking tryMountSectionIfInScope(final LevelChunkSection section) {
        return tryMountSectionIfInScope(section, false);
    }

    /**
     * Convenience helper for Layer 2 batch writers: returns the section's mounted
     * {@link WorkingSectionBacking}, lazily mounting it into the active scope if one is present
     * on this thread and either {@code forceMount} is {@code true} or the section exceeds
     * {@link #SPARSE_MOUNT_THRESHOLD}.
     */
    public @Nullable WorkingSectionBacking tryMountSectionIfInScope(
        final LevelChunkSection section,
        final boolean forceMount
    ) {
        if (section == null || !section.paper$isUnpublishedProto()) {
            return null;
        }
        final ColdSectionBackingSpi<BlockState> cur = section.paper$getColdBackingDirect();
        if (cur instanceof WorkingSectionBacking wb) {
            return wb;
        }
        if (this.activeScope.get() == null) {
            return null;
        }
        final BlockState uniform = cur == null ? section.paper$getUniformStateFast() : null;
        if (cur == null && uniform == null) {
            return null;
        }
        final WorkingSectionBacking mounted = tryMountForCurrentScope(section, cur, uniform, forceMount);
        if (mounted != null) {
            section.paper$swapDirectBackingWithoutDetachingPrev(mounted);
        }
        return mounted;
    }

    /**
     * Lazily unpacks {@code currentBacking} (or {@code uniformState}) into a pooled {@code 16 KiB}
     * off-heap {@code int32[4096]} working slot bound to the calling thread's active {@link Scope}.
     *
     * @return mounted working backing, or {@code null} fail-closed when no scope is active, the
     *         section is sparse below {@link #SPARSE_MOUNT_THRESHOLD}, or the worker's bounded
     *         slot pool is exhausted ({@code S-004})
     */
    public @Nullable WorkingSectionBacking tryMountForCurrentScope(
        final LevelChunkSection section,
        final @Nullable ColdSectionBackingSpi<BlockState> currentBacking,
        final @Nullable BlockState uniformState
    ) {
        return tryMountForCurrentScope(section, currentBacking, uniformState, false);
    }

    public @Nullable WorkingSectionBacking tryMountForCurrentScope(
        final LevelChunkSection section,
        final @Nullable ColdSectionBackingSpi<BlockState> currentBacking,
        final @Nullable BlockState uniformState,
        final boolean forceMount
    ) {
        final Scope scope = this.activeScope.get();
        if (scope == null || section == null) {
            return null;
        }
        if (currentBacking instanceof WorkingSectionBacking already) {
            return already;
        }
        if (!forceMount && !scope.forceMount
            && currentBacking instanceof GoldLeafOffHeapBlockSectionBacking offHeap
            && offHeap.dirtyCount() < SPARSE_MOUNT_THRESHOLD) {
            return null;
        }
        final int slotIdx = scope.baseSlot + scope.mountedCount;
        if (slotIdx >= MAX_SLOTS_PER_WORKER) {
            return null;
        }
        final WorkerPool pool = scope.pool;
        final NativeOffHeapAllocator.NativeBlock block = pool.acquireSlotBlock(slotIdx);
        if (block == null) {
            return null;
        }
        final MemorySegment seg = block.segment();
        final int[] tmp = pool.tmpVoxels;
        final BlockState fallbackUniform;
        final boolean initialNoAir;
        if (currentBacking instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
            offHeap.unpackRuntimeVoxelsInto(tmp);
            fallbackUniform = offHeap.uniformFallback();
            initialNoAir = offHeap.isAllOpaqueNonEmitting();
        } else if (currentBacking != null) {
            boolean noAir = true;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final BlockState st = currentBacking.getByIndex(i);
                if (st == null || st.isAir()) {
                    noAir = false;
                    tmp[i] = 0;
                } else {
                    tmp[i] = Block.getId(st);
                }
            }
            fallbackUniform = currentBacking.uniformFallback();
            initialNoAir = noAir;
        } else {
            final BlockState u = uniformState != null ? uniformState : Blocks.AIR.defaultBlockState();
            Arrays.fill(tmp, Block.getId(u));
            fallbackUniform = u;
            initialNoAir = !u.isAir();
        }
        MemorySegment.copy(tmp, 0, seg, ValueLayout.JAVA_INT, 0L, SECTION_VOXELS);

        final WorkingSectionBacking working = new WorkingSectionBacking(seg, fallbackUniform, initialNoAir);
        scope.recordMount(section, currentBacking, uniformState, working);
        return working;
    }

    /**
     * Commits all dirty working slots once to compact immutable {@code BLOCK_MODE_DELTA_ROARING}
     * slices in {@link GoldLeafActivePinnedArena}, restores clean mounts untouched, and returns
     * every working slot to the worker's pool ({@code S-001}, {@code S-002}, {@code S-004}).
     */
    public void endScope(final @Nullable Scope scope) {
        if (scope == null) {
            return;
        }
        if (scope.prevScope == null) {
            this.activeScope.remove();
        } else {
            this.activeScope.set(scope.prevScope);
        }
        final WorkerPool pool = scope.pool;
        final int count = scope.mountedCount;
        try {
            for (int i = 0; i < count; i++) {
                final MountedEntry m = scope.entries[i];
                if (m == null) {
                    continue;
                }
                final WorkingSectionBacking working = m.working;
                final LevelChunkSection section = m.section;
                final ColdSectionBackingSpi<BlockState> origBacking = m.originalBacking;
                final BlockState origUniform = m.originalUniform;

                if (!working.isDirty()) {
                    if (origBacking != null) {
                        section.paper$swapDirectBackingWithoutDetachingPrev(origBacking);
                        working.markCommitted(origBacking, null);
                    } else {
                        final BlockState u = origUniform != null ? origUniform : Blocks.AIR.defaultBlockState();
                        section.paper$restoreUniformWithoutDetachingPrev(u);
                        working.markCommitted(null, u);
                    }
                    continue;
                }

                final int[] tmp = pool.tmpVoxels;
                MemorySegment.copy(working.voxelsSeg, ValueLayout.JAVA_INT, 0L, tmp, 0, SECTION_VOXELS);

                final int firstId = tmp[0];
                boolean uniform = true;
                for (int v = 1; v < SECTION_VOXELS; v++) {
                    if (tmp[v] != firstId) {
                        uniform = false;
                        break;
                    }
                }
                if (uniform) {
                    final BlockState resolved = Block.stateById(firstId);
                    final BlockState u = resolved != null ? resolved : Blocks.AIR.defaultBlockState();
                    section.paper$restoreUniformWithoutDetachingPrev(u);
                    working.markCommitted(null, u);
                    if (origBacking != null) {
                        origBacking.onDetachedFromContainer();
                    }
                    continue;
                }

                final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult res =
                    GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                        tmp,
                        this.slabArena,
                        Block::stateById,
                        Block::getId,
                        scope.worldId
                    );
                final GoldLeafOffHeapBlockSectionBacking committed = res != null ? res.compactedBacking() : null;
                if (committed != null) {
                    section.paper$swapDirectBackingWithoutDetachingPrev(committed);
                    working.markCommitted(committed, null);
                    if (origBacking != null) {
                        origBacking.onDetachedFromContainer();
                    }
                } else {
                    if (SATURATION_LOG_COUNT.getAndIncrement() < 5) {
                        LOGGER.warn(
                            "[OffHeapSaturationDiag] encodeFlatBitPackToActiveSlab returned null: "
                                + "globalReservedMiB={} globalLiveAllocMiB={} globalBudgetMiB={} budgetSpills={} "
                                + "arenaLiveMiB={} arenaPooledMiB={} retiredSlabs={} slabsAlloc={} slabsRecycled={} "
                                + "idleEvicted={} slicesEvacuated={}",
                            NativeOffHeapAllocator.totalReservedOffHeapBytes() / (1024L * 1024L),
                            NativeOffHeapAllocator.liveAllocatedBytes() / (1024L * 1024L),
                            NativeOffHeapAllocator.effectiveGlobalOffHeapBudgetBytes() / (1024L * 1024L),
                            NativeOffHeapAllocator.budgetSpills(),
                            this.slabArena.liveOffHeapBytes() / (1024L * 1024L),
                            this.slabArena.pooledOffHeapBytes() / (1024L * 1024L),
                            this.slabArena.retiredLiveSlabCount(),
                            this.slabArena.totalSlabsAllocated(),
                            this.slabArena.totalSlabsRecycled(),
                            this.slabArena.totalIdleSlabsEvicted(),
                            this.slabArena.totalSlicesEvacuated()
                        );
                    }
                    // Fail closed to PalettedContainer if ActiveSlab is saturated so zero mutations are lost (S-004).
                    section.paper$restoreUniformWithoutDetachingPrev(Blocks.AIR.defaultBlockState());
                    final PalettedContainer<BlockState> states = section.getStates();
                    for (int v = 0; v < SECTION_VOXELS; v++) {
                        final BlockState st = Block.stateById(tmp[v]);
                        states.set(v, st != null ? st : Blocks.AIR.defaultBlockState());
                    }
                    working.markCommitted(null, Blocks.AIR.defaultBlockState());
                    if (origBacking != null) {
                        origBacking.onDetachedFromContainer();
                    }
                }
            }
        } finally {
            scope.clearEntries();
        }
    }

    /**
     * Deterministically frees all pooled off-heap working slots on server shutdown ({@code S-002}).
     */
    public void drainForShutdown() {
        this.activeScope.remove();
        this.workerPool.remove();
        for (final WorkerPool pool : this.allPools) {
            pool.freeAll();
        }
        this.allPools.clear();
    }

    public static boolean isEnabledByConfig() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.storage != null
            && cfg.storage.lcaNativeSectionBacking
            && cfg.storage.lcaActiveStrict;
    }

    private static final class WorkerPool {
        final NativeOffHeapAllocator.@Nullable NativeBlock[] blocks =
            new NativeOffHeapAllocator.NativeBlock[MAX_SLOTS_PER_WORKER];
        final int[] tmpVoxels = new int[SECTION_VOXELS];

        NativeOffHeapAllocator.@Nullable NativeBlock acquireSlotBlock(final int slotIdx) {
            NativeOffHeapAllocator.NativeBlock block = this.blocks[slotIdx];
            if (block != null && !block.isFreed()) {
                return block;
            }
            block = NativeOffHeapAllocator.tryAllocateZeroed(SECTION_BYTES, 64L, false);
            if (block != null) {
                this.blocks[slotIdx] = block;
            }
            return block;
        }

        void freeAll() {
            for (int i = 0; i < this.blocks.length; i++) {
                final NativeOffHeapAllocator.NativeBlock b = this.blocks[i];
                if (b != null) {
                    this.blocks[i] = null;
                    b.freeNow();
                }
            }
        }
    }

    private static final class MountedEntry {
        final LevelChunkSection section;
        final @Nullable ColdSectionBackingSpi<BlockState> originalBacking;
        final @Nullable BlockState originalUniform;
        final WorkingSectionBacking working;

        MountedEntry(
            final LevelChunkSection section,
            final @Nullable ColdSectionBackingSpi<BlockState> originalBacking,
            final @Nullable BlockState originalUniform,
            final WorkingSectionBacking working
        ) {
            this.section = section;
            this.originalBacking = originalBacking;
            this.originalUniform = originalUniform;
            this.working = working;
        }
    }

    public static final class Scope {
        final WorkerPool pool;
        final @Nullable Scope prevScope;
        final @Nullable String worldId;
        final int baseSlot;
        final boolean forceMount;
        final MountedEntry[] entries = new MountedEntry[MAX_SLOTS_PER_WORKER];
        int mountedCount;

        Scope(
            final WorkerPool pool,
            final @Nullable Scope prevScope,
            final @Nullable String worldId,
            final int baseSlot,
            final boolean forceMount
        ) {
            this.pool = pool;
            this.prevScope = prevScope;
            this.worldId = worldId;
            this.baseSlot = baseSlot;
            this.forceMount = forceMount;
        }

        void recordMount(
            final LevelChunkSection section,
            final @Nullable ColdSectionBackingSpi<BlockState> originalBacking,
            final @Nullable BlockState originalUniform,
            final WorkingSectionBacking working
        ) {
            this.entries[this.mountedCount++] = new MountedEntry(section, originalBacking, originalUniform, working);
        }

        void clearEntries() {
            Arrays.fill(this.entries, 0, this.mountedCount, null);
            this.mountedCount = 0;
        }
    }

    /**
     * Transient single-writer {@code int32[4096]} off-heap working section backing mounted during
     * {@code FEATURES}. Delegates safely to {@code committedReplacement} / {@code committedUniform}
     * if any stale reference reads after unmount ({@code S-002}).
     */
    public static final class WorkingSectionBacking implements ColdSectionBackingSpi<BlockState> {
        final MemorySegment voxelsSeg;
        private final BlockState fallbackUniform;
        private boolean dirty;
        private boolean noAir;
        private volatile boolean unmounted;
        private volatile @Nullable ColdSectionBackingSpi<BlockState> committedReplacement;
        private volatile @Nullable BlockState committedUniform;

        WorkingSectionBacking(
            final MemorySegment voxelsSeg,
            final @Nullable BlockState fallbackUniform,
            final boolean initialNoAir
        ) {
            this.voxelsSeg = voxelsSeg;
            this.fallbackUniform = fallbackUniform != null ? fallbackUniform : Blocks.AIR.defaultBlockState();
            this.noAir = initialNoAir;
        }

        public MemorySegment voxelsSegment() {
            return this.voxelsSeg;
        }

        public boolean hasNoAir() {
            return !this.unmounted && this.noAir;
        }

        public boolean isDirty() {
            return this.dirty;
        }

        public void markDirty() {
            this.dirty = true;
        }

        void markCommitted(
            final @Nullable ColdSectionBackingSpi<BlockState> replacement,
            final @Nullable BlockState uniform
        ) {
            this.committedReplacement = replacement;
            this.committedUniform = uniform;
            this.unmounted = true;
        }

        @Override
        public boolean isFeatureWorkingBacking() {
            return !this.unmounted;
        }

        @Override
        public BlockState get(final int x, final int y, final int z) {
            return getByIndex(((y & 15) << 8) | ((z & 15) << 4) | (x & 15));
        }

        @Override
        @SuppressWarnings("java:S2583") // Block.stateById() is @NullMarked but returns null for invalid/corrupt IDs
        public BlockState getByIndex(final int index) {
            if (this.unmounted) {
                final ColdSectionBackingSpi<BlockState> repl = this.committedReplacement;
                if (repl != null) {
                    return repl.getByIndex(index);
                }
                final BlockState u = this.committedUniform;
                return u != null ? u : this.fallbackUniform;
            }
            final int id = this.voxelsSeg.get(ValueLayout.JAVA_INT, (long) (index & 0xFFF) << 2);
            final BlockState st = Block.stateById(id);
            return st != null ? st : this.fallbackUniform;
        }

        @Override
        public void set(final int x, final int y, final int z, final BlockState value) {
            setByIndex(((y & 15) << 8) | ((z & 15) << 4) | (x & 15), value);
        }

        @Override
        public void setByIndex(final int index, final BlockState value) {
            Objects.requireNonNull(value, "value");
            if (this.unmounted) {
                final ColdSectionBackingSpi<BlockState> repl = this.committedReplacement;
                if (repl != null) {
                    repl.setByIndex(index, value);
                }
                return;
            }
            final long off = (long) (index & 0xFFF) << 2;
            final int newId = Block.getId(value);
            if (this.voxelsSeg.get(ValueLayout.JAVA_INT, off) != newId) {
                this.voxelsSeg.set(ValueLayout.JAVA_INT, off, newId);
                this.dirty = true;
                if (this.noAir && value.isAir()) {
                    this.noAir = false;
                }
            }
        }

        @Override
        @SuppressWarnings("java:S2583") // Block.stateById() is @NullMarked but returns null for invalid/corrupt IDs
        public BlockState getAndSet(final int x, final int y, final int z, final BlockState value) {
            Objects.requireNonNull(value, "value");
            final int pos12 = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            if (this.unmounted) {
                final ColdSectionBackingSpi<BlockState> repl = this.committedReplacement;
                return repl != null ? repl.getAndSet(x, y, z, value) : this.fallbackUniform;
            }
            final long off = (long) pos12 << 2;
            final int oldId = this.voxelsSeg.get(ValueLayout.JAVA_INT, off);
            final int newId = Block.getId(value);
            if (oldId == newId) {
                return value;
            }
            this.voxelsSeg.set(ValueLayout.JAVA_INT, off, newId);
            this.dirty = true;
            if (this.noAir && value.isAir()) {
                this.noAir = false;
            }
            final BlockState prev = Block.stateById(oldId);
            return prev != null ? prev : this.fallbackUniform;
        }

        @Override
        public boolean maybeHas(final Predicate<BlockState> predicate) {
            Objects.requireNonNull(predicate, "predicate");
            if (this.unmounted) {
                final ColdSectionBackingSpi<BlockState> repl = this.committedReplacement;
                if (repl != null) {
                    return repl.maybeHas(predicate);
                }
                final BlockState u = this.committedUniform;
                return predicate.test(u != null ? u : this.fallbackUniform);
            }
            int lastId = -1;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int id = this.voxelsSeg.get(ValueLayout.JAVA_INT, (long) i << 2);
                if (id == lastId) {
                    continue;
                }
                lastId = id;
                final BlockState st = Block.stateById(id);
                if (st != null && predicate.test(st)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public void count(final PalettedContainer.CountConsumer<BlockState> output) {
            Objects.requireNonNull(output, "output");
            if (this.unmounted) {
                final ColdSectionBackingSpi<BlockState> repl = this.committedReplacement;
                if (repl != null) {
                    repl.count(output);
                } else {
                    final BlockState u = this.committedUniform;
                    output.accept(u != null ? u : this.fallbackUniform, SECTION_VOXELS);
                }
                return;
            }
            final it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap counts =
                new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(16);
            for (int i = 0; i < SECTION_VOXELS; i++) {
                counts.addTo(this.voxelsSeg.get(ValueLayout.JAVA_INT, (long) i << 2), 1);
            }
            counts.int2IntEntrySet().fastForEach(e -> {
                final BlockState st = Block.stateById(e.getIntKey());
                if (st != null) {
                    output.accept(st, e.getIntValue());
                }
            });
        }

        @Override
        public void forEachDistinct(final Consumer<BlockState> consumer) {
            Objects.requireNonNull(consumer, "consumer");
            if (this.unmounted) {
                final ColdSectionBackingSpi<BlockState> repl = this.committedReplacement;
                if (repl != null) {
                    repl.forEachDistinct(consumer);
                } else {
                    final BlockState u = this.committedUniform;
                    consumer.accept(u != null ? u : this.fallbackUniform);
                }
                return;
            }
            final it.unimi.dsi.fastutil.ints.IntOpenHashSet seen =
                new it.unimi.dsi.fastutil.ints.IntOpenHashSet(16);
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int id = this.voxelsSeg.get(ValueLayout.JAVA_INT, (long) i << 2);
                if (seen.add(id)) {
                    final BlockState st = Block.stateById(id);
                    if (st != null) {
                        consumer.accept(st);
                    }
                }
            }
        }

        @Override
        public int getSerializedSize(final IdMap<BlockState> globalMap) {
            final PalettedContainer<BlockState> tmp = new PalettedContainer<>(
                this.fallbackUniform,
                net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
                null
            );
            copyInto(tmp);
            return tmp.getSerializedSize();
        }

        @Override
        public void writeVanilla(final FriendlyByteBuf buffer, final IdMap<BlockState> globalMap) {
            final PalettedContainer<BlockState> tmp = new PalettedContainer<>(
                this.fallbackUniform,
                net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
                null
            );
            copyInto(tmp);
            tmp.write(buffer, null, 0);
        }

        @Override
        public boolean isCleanUniform() {
            return false;
        }

        @Override
        public BlockState uniformFallback() {
            return this.fallbackUniform;
        }

        @Override
        @SuppressWarnings("java:S2583") // Block.stateById() is @NullMarked but returns null for invalid/corrupt IDs
        public void copyInto(final PalettedContainer<BlockState> destination) {
            if (this.unmounted) {
                final ColdSectionBackingSpi<BlockState> repl = this.committedReplacement;
                if (repl != null) {
                    repl.copyInto(destination);
                } else {
                    final BlockState u = this.committedUniform;
                    destination.paper$installUniform(u != null ? u : this.fallbackUniform);
                }
                return;
            }
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final BlockState st = Block.stateById(this.voxelsSeg.get(ValueLayout.JAVA_INT, (long) i << 2));
                destination.set(i, st != null ? st : this.fallbackUniform);
            }
        }

        @Override
        public void forEachMatchingCoordinate(final Predicate<BlockState> predicate, final IntConsumer pos12Consumer) {
            Objects.requireNonNull(predicate, "predicate");
            Objects.requireNonNull(pos12Consumer, "pos12Consumer");
            if (this.unmounted) {
                final ColdSectionBackingSpi<BlockState> repl = this.committedReplacement;
                if (repl != null) {
                    repl.forEachMatchingCoordinate(predicate, pos12Consumer);
                }
                return;
            }
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final BlockState st = Block.stateById(this.voxelsSeg.get(ValueLayout.JAVA_INT, (long) i << 2));
                if (st != null && predicate.test(st)) {
                    pos12Consumer.accept(i);
                }
            }
        }

        @Override
        public int dirtyCount() {
            return 0;
        }

        @Override
        public boolean shouldPromoteToHotMutable() {
            return false;
        }

        @Override
        public boolean tryDemoteCleanToCold() {
            return false;
        }

        @Override
        public @Nullable ColdSectionBackingSpi<BlockState> snapshotCopy() {
            return null;
        }

        @Override
        public void releaseSnapshotLease() {
        }
    }
}
