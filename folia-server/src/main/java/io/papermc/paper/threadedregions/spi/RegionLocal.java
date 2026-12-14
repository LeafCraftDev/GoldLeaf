package io.papermc.paper.threadedregions.spi;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 dense-slot {@code percpu}-style per-region extension descriptor backed by
 * {@link RegionizedWorldData#paper$extensions} ({@code goldleaf-ADR-046}, {@code REGION-01},
 * {@code REGION-02}, {@code REGION-06}).
 *
 * <p>Each {@code RegionLocal} occupies a bootstrap-frozen dense index {@code 0..N-1} so
 * {@link #get(RegionizedWorldData)} compiles to a single bounds-eliminated array load with zero
 * map lookup, zero synchronization, and zero per-tick allocation. State remains strictly confined
 * to the owning Folia region {@code TickThread} ({@code F-001}) unless an extension explicitly
 * documents lock-free / QSBR read semantics ({@code goldleaf-ADR-045}).</p>
 *
 * @param <T> per-region state type stored in this slot
 * @governedBy goldleaf-ADR-046, ADR-115
 * @trace REGION-01, REGION-02, REGION-06, F-001, S-002, S-004
 */
public final class RegionLocal<T> {

    /**
     * Explicit merge lifecycle policy declared by every {@link RegionLocal} descriptor.
     */
    public enum MergePolicy {
        /** Transfers or combines {@code from} state into {@code into}. */
        MERGE,
        /** Invalidates or marks {@code into} for lazy recomputation while cleaning {@code from}. */
        RECOMPUTE,
        /** Discards and cleans up {@code from} state without mutating {@code into}. */
        DISCARD_FROM
    }

    /**
     * Explicit split lifecycle policy declared by every {@link RegionLocal} descriptor.
     */
    public enum SplitPolicy {
        /** Partitions {@code from} entries by chunk key into the corresponding split targets. */
        PARTITION_BY_CHUNK,
        /** Invalidates {@code from} and all split targets so each recomputes lazily. */
        RECOMPUTE_EACH,
        /** Cleans {@code from} and leaves/resets split targets to clean initial state. */
        RESET_TARGET
    }

    /**
     * Callback executed during {@link RegionizedWorldData#REGION_CALLBACK} {@code merge}.
     *
     * @param <T> per-region state type
     */
    @FunctionalInterface
    public interface MergeHandler<T> {
        void onMerge(
            RegionLocal<T> local,
            RegionizedWorldData fromWorld,
            @Nullable T fromValue,
            RegionizedWorldData intoWorld,
            @Nullable T intoValue,
            long fromTickOffset,
            long fromRedstoneTimeOffset
        );

        /**
         * Discards {@code from} state via {@code sourceCleanup} (when non-null) and leaves
         * {@code into} untouched. Clears lazy slots on {@code from} to {@code null}.
         *
         * @param sourceCleanup cleanup callback invoked on non-null {@code from} state
         * @param <T>           per-region state type
         * @return merge handler discarding source state
         */
        static <T> MergeHandler<T> discardSource(final Consumer<T> sourceCleanup) {
            Objects.requireNonNull(sourceCleanup, "sourceCleanup");
            return (local, fromWorld, fromValue, intoWorld, intoValue, tickOff, redstoneOff) -> {
                if (fromValue != null) {
                    sourceCleanup.accept(fromValue);
                    if (local.isLazy()) {
                        local.set(fromWorld, null);
                    }
                }
            };
        }

        /**
         * Discards {@code from} state with no additional cleanup (clears lazy slot on {@code from}).
         *
         * @param <T> per-region state type
         * @return merge handler discarding source state
         */
        static <T> MergeHandler<T> discardSource() {
            return (local, fromWorld, fromValue, intoWorld, intoValue, tickOff, redstoneOff) -> {
                if (fromValue != null && local.isLazy()) {
                    local.set(fromWorld, null);
                }
            };
        }

        /**
         * Combines non-null {@code from} and {@code into} values via {@code combiner}.
         *
         * @param combiner callback combining source state into destination state
         * @param <T>      per-region state type
         * @return merge handler applying {@code combiner}
         */
        static <T> MergeHandler<T> mergeWith(final BiConsumer<T, T> combiner) {
            Objects.requireNonNull(combiner, "combiner");
            return (local, fromWorld, fromValue, intoWorld, intoValue, tickOff, redstoneOff) -> {
                if (fromValue != null && intoValue != null) {
                    combiner.accept(fromValue, intoValue);
                }
            };
        }

        /**
         * Cleans up {@code from} and marks/invalidates {@code into} for recomputation.
         *
         * @param cleanupFrom    cleanup callback invoked on non-null {@code from} state
         * @param invalidateInto invalidation callback invoked on non-null {@code into} state
         * @param <T>            per-region state type
         * @return merge handler cleaning source and invalidating destination
         */
        static <T> MergeHandler<T> recompute(
            final Consumer<T> cleanupFrom,
            final Consumer<T> invalidateInto
        ) {
            Objects.requireNonNull(cleanupFrom, "cleanupFrom");
            Objects.requireNonNull(invalidateInto, "invalidateInto");
            return (local, fromWorld, fromValue, intoWorld, intoValue, tickOff, redstoneOff) -> {
                if (fromValue != null) {
                    cleanupFrom.accept(fromValue);
                    if (local.isLazy()) {
                        local.set(fromWorld, null);
                    }
                }
                if (intoValue != null) {
                    invalidateInto.accept(intoValue);
                }
            };
        }
    }

    /**
     * Callback executed during {@link RegionizedWorldData#REGION_CALLBACK} {@code split}.
     *
     * @param <T> per-region state type
     */
    @FunctionalInterface
    public interface SplitHandler<T> {
        void onSplit(
            RegionLocal<T> local,
            RegionizedWorldData fromWorld,
            @Nullable T fromValue,
            int chunkToRegionShift,
            Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData,
            ReferenceOpenHashSet<RegionizedWorldData> dataSet
        );

        /**
         * Resets {@code from} and every target in {@code dataSet} via {@code resetAction}.
         *
         * @param resetAction reset callback invoked on source and target state instances
         * @param <T>         per-region state type
         * @return split handler resetting source and all split targets
         */
        static <T> SplitHandler<T> resetTargets(final Consumer<T> resetAction) {
            Objects.requireNonNull(resetAction, "resetAction");
            return (local, fromWorld, fromValue, shift, regionToData, dataSet) -> {
                if (fromValue != null) {
                    resetAction.accept(fromValue);
                    if (local.isLazy()) {
                        local.set(fromWorld, null);
                    }
                }
                for (final RegionizedWorldData target : dataSet) {
                    final T targetVal = local.get(target);
                    if (targetVal != null) {
                        resetAction.accept(targetVal);
                        if (local.isLazy()) {
                            local.set(target, null);
                        }
                    }
                }
            };
        }

        /**
         * Invalidates {@code from} and every target in {@code dataSet} via {@code invalidateAction}.
         *
         * @param invalidateAction invalidation callback invoked on source and target state instances
         * @param <T>              per-region state type
         * @return split handler invalidating source and all split targets
         */
        static <T> SplitHandler<T> recomputeEach(final Consumer<T> invalidateAction) {
            return resetTargets(invalidateAction);
        }

        /**
         * Functional callback for partitioning {@code fromValue} across split targets.
         *
         * @param <T> per-region state type
         */
        @FunctionalInterface
        interface PartitionAction<T> {
            void partition(
                RegionLocal<T> local,
                T fromValue,
                int chunkToRegionShift,
                Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData
            );
        }

        /**
         * Partitions non-null {@code fromValue} into split target regions by chunk key.
         *
         * @param action partitioning callback
         * @param <T>    per-region state type
         * @return split handler delegating to {@code action}
         */
        static <T> SplitHandler<T> partitionByChunk(final PartitionAction<T> action) {
            Objects.requireNonNull(action, "action");
            return (local, fromWorld, fromValue, shift, regionToData, dataSet) -> {
                if (fromValue != null) {
                    action.partition(local, fromValue, shift, regionToData);
                }
            };
        }
    }

    private static final Consumer<Object> NO_OP_CONSUMER = ignored -> {
    };

    final int slotId;
    final String name;
    final boolean lazy;
    final MergePolicy mergePolicy;
    final SplitPolicy splitPolicy;
    final Function<RegionizedWorldData, @Nullable T> factory;
    final MergeHandler<T> onMerge;
    final SplitHandler<T> onSplit;
    final Consumer<T> onReset;
    final Consumer<T> onRebind;
    final Consumer<T> onDestroy;

    @SuppressWarnings("unchecked")
    RegionLocal(
        final int slotId,
        final String name,
        final boolean lazy,
        final Function<RegionizedWorldData, @Nullable T> factory,
        final MergePolicy mergePolicy,
        final MergeHandler<T> onMerge,
        final SplitPolicy splitPolicy,
        final SplitHandler<T> onSplit,
        final Consumer<T> onReset,
        final @Nullable Consumer<T> onRebind,
        final Consumer<T> onDestroy
    ) {
        this.slotId = slotId;
        this.name = Objects.requireNonNull(name, "name");
        this.lazy = lazy;
        this.factory = Objects.requireNonNull(factory, "factory");
        this.mergePolicy = Objects.requireNonNull(mergePolicy, "mergePolicy");
        this.onMerge = Objects.requireNonNull(onMerge, "onMerge");
        this.splitPolicy = Objects.requireNonNull(splitPolicy, "splitPolicy");
        this.onSplit = Objects.requireNonNull(onSplit, "onSplit");
        this.onReset = Objects.requireNonNull(onReset, "onReset");
        this.onRebind = onRebind != null ? onRebind : (Consumer<T>) NO_OP_CONSUMER;
        this.onDestroy = Objects.requireNonNull(onDestroy, "onDestroy");
    }

    public int slotId() {
        return this.slotId;
    }

    public String name() {
        return this.name;
    }

    public boolean isLazy() {
        return this.lazy;
    }

    public MergePolicy mergePolicy() {
        return this.mergePolicy;
    }

    public SplitPolicy splitPolicy() {
        return this.splitPolicy;
    }

    public Function<RegionizedWorldData, @Nullable T> factory() {
        return this.factory;
    }

    public MergeHandler<T> onMerge() {
        return this.onMerge;
    }

    public SplitHandler<T> onSplit() {
        return this.onSplit;
    }

    public Consumer<T> onReset() {
        return this.onReset;
    }

    public Consumer<T> onRebind() {
        return this.onRebind;
    }

    public Consumer<T> onDestroy() {
        return this.onDestroy;
    }

    /**
     * Zero-overhead {@code O(1)} direct slot load on {@link RegionizedWorldData#paper$extensions}
     * ({@code REGION-02}).
     *
     * @param data owning region's world data
     * @return extension value stored in this slot (may be {@code null} for lazy slots)
     */
    @SuppressWarnings("unchecked")
    public @Nullable T get(final RegionizedWorldData data) {
        return (T) data.paper$extensions[this.slotId];
    }

    /**
     * Stores {@code value} into this slot on {@code data}.
     *
     * @param data  owning region's world data
     * @param value new slot value (or {@code null} to clear a lazy slot)
     */
    public void set(final RegionizedWorldData data, final @Nullable T value) {
        data.paper$extensions[this.slotId] = value;
    }

    /**
     * Returns the current value stored in this slot, or initializes and stores one via
     * {@code supplier} on first access (for lazy off-heap/heavy slots).
     *
     * @param data     owning region's world data
     * @param supplier non-null supplier producing the initial value
     * @return existing or newly created slot value
     */
    @SuppressWarnings("unchecked")
    public T getOrCreate(final RegionizedWorldData data, final Supplier<T> supplier) {
        final Object[] extensions = data.paper$extensions;
        T value = (T) extensions[this.slotId];
        if (value == null) {
            value = Objects.requireNonNull(supplier.get(), "RegionLocal supplier returned null");
            extensions[this.slotId] = value;
        }
        return value;
    }

    @Override
    public String toString() {
        return "RegionLocal[slot=" + this.slotId + ", name=" + this.name + ", lazy=" + this.lazy + "]";
    }
}
