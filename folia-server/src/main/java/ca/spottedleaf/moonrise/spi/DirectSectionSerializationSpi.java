package ca.spottedleaf.moonrise.spi;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate direct-section serialization SPI for {@link SerializableChunkData}.
 *
 * <p>Allows a registered storage engine to bypass boxed {@code CompoundTag}/{@code ListTag}
 * section serialization when the chunk {@code DataVersion} matches the current server version,
 * while preserving Folia {@code redstoneGameTime} ticks, Starlight light-state metadata, and
 * fallback to vanilla NBT for legacy upgrades.</p>
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-030
 */
public interface DirectSectionSerializationSpi {

    default boolean supportsDataVersion(final int dataVersion) {
        return dataVersion == SharedConstants.getCurrentVersion().dataVersion().version();
    }

    @Nullable CompoundTag trySerializeDirect(SerializableChunkData data);

    default @Nullable CompoundTag trySerializeDirect(
        final SerializableChunkData data,
        final @Nullable String worldId
    ) {
        return this.trySerializeDirect(data);
    }

    default @Nullable SerializableChunkData tryDeserializeDirect(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final CompoundTag chunkData
    ) {
        return null;
    }

    /**
     * Direct off-heap chunk activation bypassing {@link SerializableChunkData}, intermediate
     * {@code DataLayer} wrappers, dead vanilla {@code queueSectionData} calls, and duplicate
     * Starlight light-array clones ({@code goldleaf-ADR-030}).
     *
     * @param level            target server level
     * @param containerFactory paletted container factory for block states and biomes
     * @param chunkPos         expected chunk coordinates
     * @param chunkData        carrier tag holding direct off-heap load attachment
     * @return activated {@link ProtoChunk}, or {@code null} to fall back fail-closed to
     *         {@code upgradeChunkTag} + {@link SerializableChunkData#parse}
     */
    default @Nullable ProtoChunk tryActivateDirectProtoChunk(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final ChunkPos chunkPos,
        final CompoundTag chunkData
    ) {
        return null;
    }

    default void onChunkSerialized(final SerializableChunkData data, final CompoundTag serializedTag) {
    }

    static @Nullable DirectSectionSerializationSpi get() {
        return Holder.current;
    }

    static void register(final @Nullable DirectSectionSerializationSpi serializer) {
        Holder.current = serializer;
    }

    static void resetDefault() {
        Holder.current = null;
    }

    final class Holder {
        private static volatile @Nullable DirectSectionSerializationSpi current;

        private Holder() {
        }
    }
}
