package ca.spottedleaf.moonrise.spi;

import io.papermc.paper.antixray.ChunkPacketInfo;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate immutable cold-section backing SPI for {@link PalettedContainer}.
 *
 * <p>Allows a storage engine to back a live {@link PalettedContainer} directly with an immutable
 * compressed section frame plus a bounded sparse dirty overlay while evicting vanilla's
 * {@code SimpleBitStorage} {@code long[]} array to a {@code 0-bit} {@code ZeroBitStorage} shell.
 * Reads, writes, block-counting, vanilla packet serialization, and non-pinning ephemeral copies
 * delegate through this SPI without inflating {@code SimpleBitStorage} onto the live section.</p>
 *
 * @param <T> the container element type (e.g. {@code BlockState})
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-031, goldleaf-ADR-037, goldleaf-ADR-040
 */
public interface ColdSectionBackingSpi<T> {

    T get(int x, int y, int z);

    T getByIndex(int index);

    void set(int x, int y, int z, T value);

    void setByIndex(int index, T value);

    T getAndSet(int x, int y, int z, T value);

    boolean maybeHas(Predicate<T> predicate);

    void count(PalettedContainer.CountConsumer<T> output);

    void forEachDistinct(Consumer<T> consumer);

    int getSerializedSize(IdMap<T> globalMap);

    /**
     * Returns the exact Vanilla wire serialized byte size when Paper Anti-Xray
     * {@code presetValues} are present on the owning {@link PalettedContainer}.
     *
     * @param globalMap    global state-to-ID registry map
     * @param presetValues optional Paper Anti-Xray preset values array
     * @return exact Vanilla wire serialized byte size
     */
    default int getSerializedSize(final IdMap<T> globalMap, final T @Nullable [] presetValues) {
        return this.getSerializedSize(globalMap);
    }

    void writeVanilla(FriendlyByteBuf buffer, IdMap<T> globalMap);

    /**
     * Returns {@code true} if {@link #writeVanillaWithPresets} handles Paper Anti-Xray
     * {@code presetValues} directly with size matching {@link #getSerializedSize(IdMap, Object[])},
     * or {@code false} if {@link PalettedContainer} must fall back to an ephemeral materialized copy.
     *
     * @return {@code true} if direct preset wire serialization is supported
     */
    default boolean supportsWriteVanillaWithPresets() {
        return false;
    }

    /**
     * Writes Vanilla wire format directly while embedding {@code presetValues} and populating
     * Paper Anti-Xray {@code chunkPacketInfo} without materializing an ephemeral
     * {@link PalettedContainer}.
     *
     * @param buffer            destination packet byte buffer
     * @param globalMap         global state-to-ID registry map
     * @param chunkPacketInfo   optional Paper Anti-Xray packet info receiver
     * @param chunkSectionIndex 0-based section index within the chunk
     * @param presetValues      optional Paper Anti-Xray preset values array
     * @return {@code true} if handled directly, or {@code false} to fall back to ephemeral copy
     */
    default boolean writeVanillaWithPresets(
        final FriendlyByteBuf buffer,
        final IdMap<T> globalMap,
        final @Nullable ChunkPacketInfo<T> chunkPacketInfo,
        final int chunkSectionIndex,
        final T @Nullable [] presetValues
    ) {
        return false;
    }

    boolean isCleanUniform();

    T uniformFallback();

    /**
     * Populates {@code destination} (a freshly constructed ephemeral {@link PalettedContainer} with
     * no cold backing attached) with the complete current state of this section without pinning
     * {@code SimpleBitStorage} onto the live owner container.
     *
     * @param destination ephemeral target container to populate
     */
    void copyInto(PalettedContainer<T> destination);

    /**
     * Visits every section-local voxel coordinate {@code pos12 = (y << 8) | (z << 4) | x} whose
     * current value satisfies {@code predicate}. Invoked by {@code LevelChunkSection#recalcBlockCounts}
     * only when at least one randomly ticking block is present in the section.
     *
     * @param predicate     voxel state predicate
     * @param pos12Consumer callback receiving each matching packed 12-bit coordinate
     */
    void forEachMatchingCoordinate(Predicate<T> predicate, IntConsumer pos12Consumer);

    /**
     * Returns whether this backing is a transient pooled off-heap working buffer mounted for the
     * duration of a single-writer {@code ProtoChunk} generation scope.
     *
     * @return true if this backing is a transient feature working buffer
     */
    default boolean isFeatureWorkingBacking() {
        return false;
    }

    /**
     * Returns a 64-bit mask of {@code 4x4x4} Hilbert octants that may contain non-majority entries
     * (combining base minority occupancy and any sparse dirty overlay). Any octant with bit
     * {@code 0} is guaranteed uniformly equal to {@link #uniformFallback()}.
     *
     * @return 64-bit non-uniform octant mask, or {@code -1L} when unindexed/mixed
     */
    default long nonUniformOctantMask64() {
        return -1L;
    }

    /**
     * Returns the uniform state covering the inclusive section-local box
     * {@code [minLx..maxLx] x [minLy..maxLy] x [minLz..maxLz]} in O(1) when every overlapped
     * {@code 4x4x4} octant is uniformly {@link #uniformFallback()}, or {@code null} if mixed.
     *
     * @param minLx minimum local X (0..15)
     * @param maxLx maximum local X (0..15)
     * @param minLy minimum local Y (0..15)
     * @param maxLy maximum local Y (0..15)
     * @param minLz minimum local Z (0..15)
     * @param maxLz maximum local Z (0..15)
     * @return uniform state covering the box, or {@code null} if mixed/unknown
     */
    default @Nullable T uniformStateInBox(
        final int minLx,
        final int maxLx,
        final int minLy,
        final int maxLy,
        final int minLz,
        final int maxLz
    ) {
        return null;
    }

    /**
     * Returns {@code true} in O(1) when every state in this clean section is fully opaque and
     * non-light-emitting (implying zero air voxels).
     *
     * @return {@code true} if provably all-opaque non-emitting
     */
    default boolean isAllOpaqueNonEmitting() {
        return false;
    }

    /**
     * Returns the number of uncompacted dirty voxels currently held in the sparse overlay.
     *
     * @return dirty voxel count in the sparse overlay
     */
    int dirtyCount();

    /**
     * Returns {@code true} when sustained mutation density warrants promoting this individual
     * {@link PalettedContainer} from sparse overlay mode to native mutable {@code SimpleBitStorage}
     * ({@code HOT_MUTABLE}) so the CPU pays zero overlay overhead during bursts ({@code goldleaf-ADR-005}).
     *
     * @return {@code true} if this section should promote to {@code HOT_MUTABLE}
     */
    default boolean shouldPromoteToHotMutable() {
        return false;
    }

    /**
     * Returns {@code true} when sustained read density on a compressed Delta-Roaring section
     * warrants promoting this individual {@link PalettedContainer} to native {@code SimpleBitStorage}
     * ({@code HOT_MUTABLE}) so entity collision and pathfinding pay O(1) array reads.
     *
     * @return {@code true} if this section should promote to {@code HOT_MUTABLE} on read
     */
    default boolean shouldPromoteOnHotRead() {
        return false;
    }

    /**
     * Returns {@code true} when this cold section backing is already stored in O(1) direct-indexed
     * {@code BLOCK_MODE_FLAT_BITPACK} format ({@code goldleaf-ADR-040}).
     *
     * @return {@code true} if backed by flat bitpacked off-heap storage
     */
    default boolean isFlatBitPack() {
        return false;
    }

    /**
     * Returns {@code true} when sustained read density on a non-FlatBitPack cold section warrants
     * off-tick promotion into an off-heap {@code ActiveSlab} {@code BLOCK_MODE_FLAT_BITPACK} slice
     * under {@code storage.lca-active-strict} ({@code goldleaf-ADR-040}).
     *
     * @return {@code true} if this section should promote to off-heap flat bitpack
     */
    default boolean shouldPromoteToOffHeapFlatBitPack() {
        return false;
    }

    /**
     * Returns {@code true} when an active section's sparse dirty overlay has crossed its compaction
     * threshold and should compact off-tick into an off-heap {@code ActiveSlab}
     * {@code BLOCK_MODE_FLAT_BITPACK} slice rather than unpacking to Java-heap
     * {@code SimpleBitStorage} ({@code goldleaf-ADR-040}).
     *
     * @return {@code true} if the active dirty overlay should compact off-tick
     */
    default boolean shouldCompactActiveDirtyOverlay() {
        return false;
    }

    /**
     * Permanently seals an unpublished {@code ProtoChunk} exclusive off-heap flat section so all
     * subsequent post-publication mutations route through the concurrent dirty overlay
     * ({@code goldleaf-ADR-045}, {@code F-001}, {@code S-002}).
     */
    default void sealExclusiveFlatMutable() {
    }

    /**
     * Returns {@code true} when an unpublished {@code ProtoChunk} cold section backing (either
     * compressed Delta-Roaring or a narrow bit-width flat slice whose palette outgrew its bit
     * width) should promote synchronously off-heap to an exclusive wider flat bitpack slice
     * ({@code goldleaf-ADR-045}).
     *
     * @return {@code true} if synchronous off-heap flat promotion should run
     */
    default boolean shouldPromoteToExclusiveFlatOffHeap() {
        return false;
    }

    /**
     * Promotes this unpublished {@code ProtoChunk} backing directly into an exclusive off-heap
     * flat bitpack slice (4-bit or 8-bit) containing all base voxels and dirty edits with a clean
     * overlay, failing closed to {@code null} if unsupported or over off-heap budget ({@code S-004}).
     *
     * @return newly allocated exclusive flat off-heap backing, or {@code null} to keep current backing
     */
    default @Nullable ColdSectionBackingSpi<T> tryPromoteToExclusiveFlatOffHeap() {
        return null;
    }

    /**
     * Marks whether this cold section belongs to a {@code FULL}-only outer-ring chunk
     * ({@code < FullChunkStatus.BLOCK_TICKING}). While {@code true}, {@link #shouldPromoteOnHotRead()}
     * returns {@code false} so read-only border accesses do not promote outer-ring chunks back onto
     * heap, while write-triggered {@link #shouldPromoteToHotMutable()} remains active
     * ({@code goldleaf-ADR-037}).
     *
     * @param outerRingReadOnly {@code true} while the owning chunk is below {@code BLOCK_TICKING}
     */
    default void setOuterRingReadOnly(final boolean outerRingReadOnly) {
    }

    /**
     * Returns whether read-triggered hot promotion is currently suppressed for this outer-ring section.
     *
     * @return {@code true} if outer-ring read-only suppression is active
     */
    default boolean isOuterRingReadOnly() {
        return false;
    }

    /**
     * Attempts an O(1), zero-re-encode demotion of a clean hydrated section back to compressed
     * {@code COLD_LCA} base-frame residency.
     *
     * @return {@code true} if demoted
     */
    default boolean tryDemoteCleanToCold() {
        return false;
    }

    /**
     * Returns an isolated lightweight snapshot of this cold backing for {@link PalettedContainer#copy()}
     * (e.g., {@code SerializableChunkData.copyOf} during {@code /stop} or {@code save-all}).
     *
     * @return isolated cold-backing snapshot, or {@code null} to fall back to ephemeral materialization
     */
    default @Nullable ColdSectionBackingSpi<T> snapshotCopy() {
        return null;
    }

    /**
     * Deterministically releases any off-heap slab lease held by a snapshot copy created via
     * {@link #snapshotCopy()} ({@code goldleaf-ADR-031}, {@code S-002}). Safe to call multiple
     * times; {@link java.lang.ref.Cleaner} remains as a leak-prevention backstop.
     */
    default void releaseSnapshotLease() {
    }

    /**
     * Notifies this cold backing that it has been detached from its owning {@code PalettedContainer}
     * (e.g., hot-promoted to mutable or replaced by a compacted backing), allowing evacuation
     * registries to drop tracking state immediately without prematurely invalidating in-flight
     * concurrent readers ({@code goldleaf-ADR-053}, {@code S-002}).
     */
    default void onDetachedFromContainer() {
    }

    /**
     * Returns a 2-bit Starlight light-opacity hint for this clean cold section:
     * {@code 0} = mixed/unknown (or dirty), {@code 1} = all-opaque non-emitting,
     * {@code 2} = all-transparent non-emitting.
     *
     * @return 2-bit light-opacity hint
     */
    default byte lightOpacityHint() {
        return 0;
    }

    /**
     * Bulk-packs 4,096 Starlight voxel light descriptors ({@code (emission << 4) | opacity}) into
     * {@code outVoxelInfo[secBase .. secBase + 4095]} without per-voxel random lookups.
     *
     * @param outVoxelInfo destination packed voxel light descriptor array
     * @param secBase      starting element offset for this section's 4,096 voxels
     * @return {@code -2} if unsupported (caller uses scalar {@link #getByIndex}), {@code -1} if any
     *         block is conditionally full-opaque (caller must fall back to Starlight), {@code 0} if
     *         packed with zero emitting blocks, or {@code 1} if packed with at least one emitting block
     */
    default int packLightVoxels(final byte[] outVoxelInfo, final int secBase) {
        return -2;
    }
}
