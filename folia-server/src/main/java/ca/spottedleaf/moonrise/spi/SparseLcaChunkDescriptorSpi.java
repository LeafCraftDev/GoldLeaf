package ca.spottedleaf.moonrise.spi;

import ca.spottedleaf.moonrise.common.list.ShortList;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import io.papermc.paper.antixray.ChunkPacketInfo;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate SPI representing a compact chunk-level sparse residency descriptor
 * attached to {@link net.minecraft.world.level.chunk.ChunkAccess} ({@code goldleaf-ADR-040}).
 *
 * <p>Eliminates eager allocation of {@code 24 x LevelChunkSection},
 * {@code 48 x PalettedContainer}, and {@code 52 x SWMRNibbleArray} per loaded chunk while serving
 * all hot gameplay, collision, random-tick, Starlight light, and wire-encoding reads directly
 * without materializing Java section objects. Exposes strictly Layer 1 Moonrise/Minecraft types
 * ({@code GL-PATCH-001}).</p>
 *
 * @governedBy goldleaf-ADR-040, goldleaf-ADR-001
 * @trace S-002, S-004, S-005, F-001
 */
public interface SparseLcaChunkDescriptorSpi {

    /** Returned by compact light queries when the light layer has already materialized to SWMRNibbleArray[]. */
    int LIGHT_MATERIALIZED = -2;

    /** Returned by {@link #getSkyLightValue} when the section's sky nibble is Starlight NULL visible. */
    int LIGHT_NULL_VISIBLE = -1;

    int sectionCount();

    int nonEmptySectionBitmask();

    int fluidSectionBitmask();

    int tickingSectionBitmask();

    int specialCollidingSectionBitmask();

    boolean isSectionEmpty(int sectionIdx);

    boolean hasFluidInSection(int sectionIdx);

    boolean hasSpecialCollidingBlocks(int sectionIdx);

    short getNonEmptyBlockCount(int sectionIdx);

    short getFluidCount(int sectionIdx);

    short getTickingBlockCount(int sectionIdx);

    short getTickingFluidCount(int sectionIdx);

    short getSpecialCollidingBlocks(int sectionIdx);

    byte getLightOpacityHint(int sectionIdx);

    @Nullable ColdSectionBackingSpi<BlockState> getDirectBacking(int sectionIdx);

    @Nullable BlockState getUniformState(int sectionIdx);

    BlockState getBlockStateByIndex(int sectionIdx, int localIndex);

    FluidState getFluidStateByIndex(int sectionIdx, int localIndex);

    /**
     * Mutates a block directly in-place on an unmaterialized non-uniform cold section, updating
     * descriptor bitmasks, block/fluid/ticking/special counts, lazy {@code ShortList}, and section
     * epoch. Returns the previous {@link BlockState} if handled without section materialization,
     * or {@code null} if the caller should materialize the single target section (e.g., mutating a
     * uniform section to a distinct state).
     *
     * @param sectionIdx 0-based section index
     * @param localX     section-local X coordinate ({@code 0..15})
     * @param localY     section-local Y coordinate ({@code 0..15})
     * @param localZ     section-local Z coordinate ({@code 0..15})
     * @param state      new block state to write
     * @return previous block state if mutated in-place, or {@code null} to materialize the section
     */
    @Nullable BlockState setBlockStateInPlace(int sectionIdx, int localX, int localY, int localZ, BlockState state);

    Holder<Biome> getNoiseBiome(int sectionIdx, int quartX, int quartY, int quartZ);

    void setNoiseBiome(int sectionIdx, int quartX, int quartY, int quartZ, Holder<Biome> biome);

    @Nullable ShortList getTickingBlockList(int sectionIdx);

    int getSectionEpoch(int sectionIdx);

    void incrementSectionEpoch(int sectionIdx);

    boolean swapSectionBacking(
        int sectionIdx,
        int expectedEpoch,
        @Nullable ColdSectionBackingSpi<BlockState> next,
        @Nullable BlockState uniformFallback
    );

    /**
     * Returns the exact Vanilla wire serialized byte size of section {@code sectionIdx} without
     * materializing a {@link LevelChunkSection} or {@link PalettedContainer}.
     *
     * @param sectionIdx     0-based section index
     * @param blockGlobalMap global block-state registry map
     * @param biomeGlobalMap global biome registry map
     * @return exact Vanilla wire serialized byte size of the section
     */
    int getSectionSerializedSize(
        int sectionIdx,
        IdMap<BlockState> blockGlobalMap,
        IdMap<Holder<Biome>> biomeGlobalMap
    );

    /**
     * Writes section {@code sectionIdx} directly into {@code buffer} in Vanilla wire format
     * without materializing a {@link LevelChunkSection} or {@link PalettedContainer}.
     *
     * @param sectionIdx        0-based section index
     * @param buffer            destination packet byte buffer
     * @param blockGlobalMap    global block-state registry map
     * @param biomeGlobalMap    global biome registry map
     * @param chunkPacketInfo   optional Paper Anti-Xray packet info receiver
     * @param chunkSectionIndex 0-based chunk section index for Anti-Xray metadata
     */
    void writeSectionVanilla(
        int sectionIdx,
        FriendlyByteBuf buffer,
        IdMap<BlockState> blockGlobalMap,
        IdMap<Holder<Biome>> biomeGlobalMap,
        @Nullable ChunkPacketInfo<BlockState> chunkPacketInfo,
        int chunkSectionIndex
    );

    /**
     * Returns a newly constructed ephemeral {@link PalettedContainer} for the biome cells of
     * section {@code sectionIdx}, used by lazy section materialization and snapshot capture.
     *
     * @param sectionIdx 0-based section index
     * @param factory    paletted container factory
     * @return ephemeral biome paletted container for the section
     */
    PalettedContainer<Holder<Biome>> createBiomeContainer(int sectionIdx, PalettedContainerFactory factory);

    /**
     * Collects every unique biome present in section {@code sectionIdx} into {@code output}
     * without materializing a {@link LevelChunkSection}.
     *
     * @param sectionIdx 0-based section index
     * @param output     target set receiving each distinct biome in the section
     */
    void collectBiomesInPalette(int sectionIdx, Set<Holder<Biome>> output);

    /**
     * Returns {@code true} if compact off-heap light storage is currently active for at least one
     * light channel on this chunk.
     *
     * @return {@code true} if compact off-heap light storage is active
     */
    boolean hasCompactLight();

    boolean hasCompactSkyLight();

    boolean hasCompactBlockLight();

    int lightSectionCount();

    /**
     * Reads sky light from compact off-heap storage without materializing {@link SWMRNibbleArray}.
     * Returns {@code 0..15}, {@link #LIGHT_NULL_VISIBLE} if the section's sky nibble is NULL
     * visible, or {@link #LIGHT_MATERIALIZED} if sky nibbles were already materialized.
     *
     * @param lightSectionIdx 0-based light section index
     * @param localX          section-local X coordinate ({@code 0..15})
     * @param localY          section-local Y coordinate ({@code 0..15})
     * @param localZ          section-local Z coordinate ({@code 0..15})
     * @return sky light value ({@code 0..15}), {@link #LIGHT_NULL_VISIBLE}, or {@link #LIGHT_MATERIALIZED}
     */
    int getSkyLightValue(int lightSectionIdx, int localX, int localY, int localZ);

    /**
     * Reads block light from compact off-heap storage without materializing {@link SWMRNibbleArray}.
     * Returns {@code 0..15}, or {@link #LIGHT_MATERIALIZED} if block nibbles were already materialized.
     *
     * @param lightSectionIdx 0-based light section index
     * @param localX          section-local X coordinate ({@code 0..15})
     * @param localY          section-local Y coordinate ({@code 0..15})
     * @param localZ          section-local Z coordinate ({@code 0..15})
     * @return block light value ({@code 0..15}) or {@link #LIGHT_MATERIALIZED}
     */
    int getBlockLightValue(int lightSectionIdx, int localX, int localY, int localZ);

    boolean isSkyNibbleNullVisible(int lightSectionIdx);

    boolean isLightSectionInitialized(boolean sky, int lightSectionIdx);

    boolean isLightSectionUniformFull(boolean sky, int lightSectionIdx);

    /**
     * Converts compact light storage for section {@code lightSectionIdx} directly to a Vanilla
     * {@link DataLayer} (matching {@link SWMRNibbleArray#toVanillaNibble()}) without materializing
     * {@link SWMRNibbleArray}. Returns {@code null} when the section is NULL or HIDDEN.
     *
     * @param sky             true for sky light, or false for block light
     * @param lightSectionIdx 0-based light section index
     * @return Vanilla light data layer, or {@code null} if the section is NULL or HIDDEN
     */
    @Nullable DataLayer toVanillaLightLayer(boolean sky, int lightSectionIdx);

    /**
     * Lazily materializes the {@link SWMRNibbleArray} array for the requested channel ({@code sky}
     * or block light) and deterministically frees the compact off-heap light block once both
     * channels have been materialized ({@code S-002}).
     *
     * @param sky true for sky light, or false for block light
     * @return materialized Starlight nibble array for the requested channel
     */
    SWMRNibbleArray[] materializeLightNibbles(boolean sky);

    /**
     * Builds a Starlight {@link SWMRNibbleArray.SaveState} directly from compact light storage
     * for {@code SerializableChunkData.copyOf} without materializing {@link SWMRNibbleArray}.
     *
     * @param sky             true for sky light, or false for block light
     * @param lightSectionIdx 0-based light section index
     * @return Starlight save state, or {@code null} if uninitialized
     */
    SWMRNibbleArray.@Nullable SaveState getLightSaveState(boolean sky, int lightSectionIdx);

    /**
     * Lazily materializes a single {@link LevelChunkSection} bound directly to this descriptor's
     * backing / uniform state / ticking list / biome view ({@code states == null} until
     * {@code getStates()} is invoked).
     *
     * @param sectionIdx 0-based section index
     * @param factory    paletted container factory
     * @param level      owning level, if available
     * @param pos        chunk coordinates
     * @param sectionY   world section Y coordinate
     * @return materialized chunk section bound to this descriptor
     */
    LevelChunkSection materializeSection(
        int sectionIdx,
        PalettedContainerFactory factory,
        @Nullable Level level,
        ChunkPos pos,
        int sectionY
    );

    /**
     * Deterministically releases all off-heap resources (compact light {@code NativeBlock} and any
     * unmaterialized section slab leases) on chunk unload ({@code S-002}). Idempotent.
     */
    void releaseOffHeapResources();
}
