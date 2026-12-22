package ca.spottedleaf.moonrise.spi;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate SPI for per-section 4-state lifecycle transitions
 * ({@code UNIFORM / COLD_LCA / WARM_SPARSE / HOT_MUTABLE}) and hysteresis compaction
 * ({@code goldleaf-ADR-005} Stage 4, {@code leafanvil-ADR-002}, {@code leafanvil-ADR-006}).
 *
 * <p>Hooks are invoked strictly on the chunk's owning region tick thread ({@code F-001..F-003})
 * and must never block or perform heavy encoding synchronously ({@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-037, goldleaf-ADR-039, goldleaf-ADR-040, leafanvil-ADR-002, leafanvil-ADR-006
 */
public interface SectionLifecycleSpi {

    /**
     * JVM system property override forcing fail-closed {@link IllegalStateException} throws on
     * any Java-heap 4,096-entry {@code PalettedContainer<BlockState>} / {@code SimpleBitStorage}
     * allocation or cold-to-mutable promotion ({@code goldleaf-ADR-040}, {@code goldleaf-ADR-045},
     * {@code S-004}).
     */
    String DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP = "goldleaf.storage.disallowJavaBlockSectionHeap";

    /**
     * Invoked on the owning region tick thread when a chunk downgrades out of
     * {@code ENTITY_TICKING} (or {@code BLOCK_TICKING}) into a colder full status.
     *
     * @param world owning server level
     * @param chunk downgraded chunk
     */
    void onChunkDowngraded(ServerLevel world, LevelChunk chunk);

    /**
     * Invoked on the owning region tick thread when a freshly generated {@code ProtoChunk}
     * completes conversion to a live {@link LevelChunk} in {@code ChunkFullTask}.
     *
     * @param world owning server level
     * @param chunk newly generated full chunk
     */
    void onGeneratedChunkFull(ServerLevel world, LevelChunk chunk);

    /**
     * Invoked on the owning region tick thread when a disk-loaded chunk ({@code ImposterProtoChunk})
     * completes {@code FULL} status in {@code ChunkFullTask}.
     *
     * @param world owning server level
     * @param chunk disk-loaded full chunk
     */
    default void onLoadedChunkFull(ServerLevel world, LevelChunk chunk) {
    }

    /**
     * Invoked on the owning region tick thread when a chunk promotes to
     * {@code FullChunkStatus.BLOCK_TICKING} (or higher), clearing outer-ring read-only guards
     * ({@code goldleaf-ADR-037}).
     *
     * @param world owning server level
     * @param chunk promoted chunk
     */
    default void onChunkPromotedToTicking(ServerLevel world, LevelChunk chunk) {
    }

    /**
     * Invoked when a chunk unloads so any off-heap sparse descriptor resources (such as compact
     * off-heap Starlight light buffers and unmaterialized section leases) are deterministically
     * released ({@code goldleaf-ADR-040}, {@code S-002}).
     *
     * @param world owning server level (may be {@code null} in synthetic tests)
     * @param chunk unloaded chunk
     */
    default void onChunkUnloaded(@Nullable ServerLevel world, ChunkAccess chunk) {
    }

    /**
     * Returns {@code true} when strict active off-heap `.lca` residency
     * ({@code storage.lca-active-strict}) is enabled, preventing active sections from
     * unpacking to Java-heap {@code SimpleBitStorage} ({@code goldleaf-ADR-040}).
     *
     * @return {@code true} if strict active `.lca` residency is enabled
     */
    default boolean isStrictActiveLcaEnabled() {
        return false;
    }

    /**
     * Returns {@code true} when Java-heap 4,096-entry {@code PalettedContainer<BlockState>} /
     * {@code SimpleBitStorage} allocation and cold-to-mutable promotion are disallowed by
     * configuration ({@code storage.disallow-java-block-section-heap}, {@code goldleaf-ADR-040},
     * {@code goldleaf-ADR-045}, {@code S-004}).
     *
     * @return {@code true} if Java-heap block section allocation or promotion must throw
     */
    default boolean isJavaBlockSectionHeapDisallowed() {
        return false;
    }

    /**
     * Returns the current unified off-heap slab budget occupancy ratio in {@code [0.0, 1.0]},
     * used by Layer 1 chunk unload draining to accelerate retirement before off-heap slabs
     * saturate ({@code goldleaf-ADR-045}, {@code goldleaf-ADR-053}, {@code S-002}).
     *
     * @return unified off-heap slab occupancy ratio in {@code [0.0, 1.0]}
     */
    default double offHeapSlabOccupancyRatio() {
        return 0.0d;
    }

    /**
     * Enqueues a non-blocking off-tick repack of an active section (either a hot-read
     * {@code Delta-Roaring} section or a dirty-threshold active section) into an off-heap
     * {@code ActiveSlab} {@code BLOCK_MODE_FLAT_BITPACK} slice ({@code goldleaf-ADR-040},
     * {@code S-005}).
     *
     * @param world           owning server level
     * @param chunk           owning chunk
     * @param sectionIdx      0-based section index
     * @param expectedEpoch   section mutation epoch observed at enqueue time
     * @param currentBacking  current cold section backing
     * @param dirtyCompaction true if triggered by active dirty-overlay threshold, or false for hot-read promotion
     * @return {@code true} if accepted for off-tick repack, {@code false} if rejected/over-budget
     */
    default boolean enqueueActiveOffHeapRepack(
        @Nullable ServerLevel world,
        ChunkAccess chunk,
        int sectionIdx,
        int expectedEpoch,
        ColdSectionBackingSpi<BlockState> currentBacking,
        boolean dirtyCompaction
    ) {
        return false;
    }

    /**
     * Allocates a fresh off-heap flat-bitpack section backing initialized to {@code uniformState}
     * with voxel {@code pos12} set to {@code newState}, keeping uniform/air sections off-heap on
     * first mutation without materializing a heap container ({@code goldleaf-ADR-045}, {@code S-004}).
     *
     * @param uniformState     existing uniform state filling all 4,096 voxels prior to mutation
     * @param newState         new block state written at {@code pos12}
     * @param pos12            section-local {@code (y << 8) | (z << 4) | x} voxel index
     * @param exclusiveMutable true for unpublished single-writer {@code ProtoChunk} sections
     * @return allocated off-heap backing, or {@code null} fail-closed if disabled or over budget
     */
    default @Nullable ColdSectionBackingSpi<BlockState> allocateOffHeapFlatFromUniform(
        BlockState uniformState,
        BlockState newState,
        int pos12,
        boolean exclusiveMutable
    ) {
        return null;
    }

    /**
     * Lazily mounts a pooled unpacked off-heap working buffer on an unpublished {@code ProtoChunk}
     * section during an active {@code FEATURES} working scope ({@code goldleaf-ADR-045},
     * {@code S-002}, {@code S-004}).
     *
     * @param section        target unpublished section
     * @param currentBacking existing cold backing, or {@code null} when currently uniform
     * @param uniformState   current uniform block state when {@code currentBacking} is {@code null}
     * @return mounted working backing, or {@code null} if no working scope is active or pool is full
     */
    default @Nullable ColdSectionBackingSpi<BlockState> acquireFeatureWorkingBacking(
        LevelChunkSection section,
        @Nullable ColdSectionBackingSpi<BlockState> currentBacking,
        @Nullable BlockState uniformState
    ) {
        return null;
    }

    /**
     * Adopts all off-heap section backings currently attached to {@code chunk} into {@code chunk}'s
     * single chunk-level off-heap lease group ({@code goldleaf-ADR-053}, {@code S-002}).
     *
     * @param chunk chunk whose section leases should be consolidated
     */
    default void onAdoptChunkSectionLeases(ChunkAccess chunk) {
    }

    static void notifyChunkDowngraded(final ServerLevel world, final LevelChunk chunk) {
        final SectionLifecycleSpi spi = Holder.current;
        if (spi != null && world != null && chunk != null) {
            spi.onChunkDowngraded(world, chunk);
        }
    }

    static void notifyGeneratedChunkFull(final ServerLevel world, final LevelChunk chunk) {
        final SectionLifecycleSpi spi = Holder.current;
        if (spi != null && world != null && chunk != null) {
            spi.onGeneratedChunkFull(world, chunk);
        }
    }

    static void notifyLoadedChunkFull(final ServerLevel world, final LevelChunk chunk) {
        final SectionLifecycleSpi spi = Holder.current;
        if (spi != null && world != null && chunk != null) {
            spi.onLoadedChunkFull(world, chunk);
        }
    }

    static void notifyChunkPromotedToTicking(final ServerLevel world, final LevelChunk chunk) {
        final SectionLifecycleSpi spi = Holder.current;
        if (spi != null && world != null && chunk != null) {
            spi.onChunkPromotedToTicking(world, chunk);
        }
    }

    static void notifyChunkUnloaded(final @Nullable ServerLevel world, final @Nullable ChunkAccess chunk) {
        if (chunk == null) {
            return;
        }
        final SparseLcaChunkDescriptorSpi desc = chunk.paper$getSparseDescriptor();
        if (desc != null) {
            desc.releaseOffHeapResources();
        }
        final SectionLifecycleSpi spi = Holder.current;
        if (spi != null) {
            spi.onChunkUnloaded(world, chunk);
        }
    }

    static boolean strictActiveLcaEnabled() {
        return Holder.strictActiveLcaCached;
    }

    static void refreshStrictActiveLcaCache(final boolean enabled) {
        Holder.strictActiveLcaCached = Holder.current != null && enabled;
    }

    static boolean disallowJavaBlockSectionHeapEnabled() {
        return Holder.disallowJavaBlockSectionHeapCached;
    }

    static double currentOffHeapSlabOccupancyRatio() {
        final SectionLifecycleSpi spi = Holder.current;
        return spi != null ? spi.offHeapSlabOccupancyRatio() : 0.0d;
    }

    static void refreshJavaBlockSectionHeapDisallowedCache(final boolean enabled) {
        Holder.disallowJavaBlockSectionHeapCached =
            Boolean.getBoolean(DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP)
                || (Holder.current != null && enabled);
    }

    static void assertJavaBlockSectionHeapAllowed(final String operation) {
        if (Holder.disallowJavaBlockSectionHeapCached) {
            throw new IllegalStateException(
                "[GoldLeaf Strict Off-Heap Violation] Java-heap block section allocation/promotion "
                    + "disallowed by storage.disallow-java-block-section-heap (op=" + operation + ")"
            );
        }
    }

    static boolean requestActiveOffHeapRepack(
        final @Nullable ServerLevel world,
        final @Nullable ChunkAccess chunk,
        final int sectionIdx,
        final int expectedEpoch,
        final ColdSectionBackingSpi<BlockState> currentBacking,
        final boolean dirtyCompaction
    ) {
        final SectionLifecycleSpi spi = Holder.current;
        if (spi == null || chunk == null || currentBacking == null) {
            return false;
        }
        return spi.enqueueActiveOffHeapRepack(world, chunk, sectionIdx, expectedEpoch, currentBacking, dirtyCompaction);
    }

    static @Nullable ColdSectionBackingSpi<BlockState> tryAllocateOffHeapFlatFromUniform(
        final BlockState uniformState,
        final BlockState newState,
        final int pos12,
        final boolean exclusiveMutable
    ) {
        final SectionLifecycleSpi spi = Holder.current;
        if (spi == null || uniformState == null || newState == null) {
            return null;
        }
        return spi.allocateOffHeapFlatFromUniform(uniformState, newState, pos12, exclusiveMutable);
    }

    static @Nullable ColdSectionBackingSpi<BlockState> tryAcquireFeatureWorkingBacking(
        final LevelChunkSection section,
        final @Nullable ColdSectionBackingSpi<BlockState> currentBacking,
        final @Nullable BlockState uniformState
    ) {
        final SectionLifecycleSpi spi = Holder.current;
        if (spi == null || section == null) {
            return null;
        }
        return spi.acquireFeatureWorkingBacking(section, currentBacking, uniformState);
    }

    static void adoptChunkSectionLeases(final @Nullable ChunkAccess chunk) {
        final SectionLifecycleSpi spi = Holder.current;
        if (spi != null && chunk != null) {
            spi.onAdoptChunkSectionLeases(chunk);
        }
    }

    static @Nullable SectionLifecycleSpi get() {
        return Holder.current;
    }

    static void register(final @Nullable SectionLifecycleSpi spi) {
        Holder.current = spi;
        Holder.strictActiveLcaCached = spi != null && spi.isStrictActiveLcaEnabled();
        Holder.disallowJavaBlockSectionHeapCached =
            Boolean.getBoolean(DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP)
                || (spi != null && spi.isJavaBlockSectionHeapDisallowed());
    }

    static void resetDefault() {
        Holder.current = null;
        Holder.strictActiveLcaCached = false;
        Holder.disallowJavaBlockSectionHeapCached =
            Boolean.getBoolean(DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP);
    }

    final class Holder {
        private static volatile @Nullable SectionLifecycleSpi current;
        private static volatile boolean strictActiveLcaCached;
        private static volatile boolean disallowJavaBlockSectionHeapCached =
            Boolean.getBoolean(DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP);

        private Holder() {
        }
    }
}
