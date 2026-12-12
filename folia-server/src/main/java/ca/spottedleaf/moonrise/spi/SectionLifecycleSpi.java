package ca.spottedleaf.moonrise.spi;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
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
     * Returns {@code true} when strict active off-heap Mode A residency
     * ({@code storage.lca-active-mode-a-strict}) is enabled, preventing active sections from
     * unpacking to Java-heap {@code SimpleBitStorage} ({@code goldleaf-ADR-040}).
     *
     * @return {@code true} if strict active Mode A residency is enabled
     */
    default boolean isStrictActiveModeAEnabled() {
        return false;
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

    static boolean strictActiveModeAEnabled() {
        final SectionLifecycleSpi spi = Holder.current;
        return spi != null && spi.isStrictActiveModeAEnabled();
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

    static @Nullable SectionLifecycleSpi get() {
        return Holder.current;
    }

    static void register(final @Nullable SectionLifecycleSpi spi) {
        Holder.current = spi;
    }

    static void resetDefault() {
        Holder.current = null;
    }

    final class Holder {
        private static volatile @Nullable SectionLifecycleSpi current;

        private Holder() {
        }
    }
}
