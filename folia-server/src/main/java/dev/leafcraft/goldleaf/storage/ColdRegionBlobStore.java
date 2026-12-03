package dev.leafcraft.goldleaf.storage;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Layer 2 cold durable blob-store SPI for disaggregated sharded {@code .lca} region storage
 * ({@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Models the Colossus/origin blob tier behind each GoldLeaf shard's local NVMe working-set
 * cache: all operations execute strictly off-tick (Moonrise I/O threads or the background
 * {@link ShardedColdStorageCoordinator} daemon) and guarantee atomic commit semantics.</p>
 */
public interface ColdRegionBlobStore extends AutoCloseable {

    /**
     * Hydrates a cold {@code .lca} region blob into {@code localDestination} atomically if it
     * exists in the cold store.
     *
     * @param worldId          canonical dimension identifier (e.g., {@code "minecraft:overworld"})
     * @param storageCategory  storage folder category (e.g., {@code "region"}, {@code "entities"}, {@code "poi"})
     * @param regionX          32x32 region X coordinate
     * @param regionZ          32x32 region Z coordinate
     * @param localDestination target local NVMe {@code r.<rx>.<rz>.lca} path
     * @return {@code true} if the blob existed in the cold store and was hydrated to {@code localDestination}
     */
    boolean fetchRegionIfPresent(
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        Path localDestination
    ) throws IOException;

    /**
     * Atomically uploads a local {@code .lca} region file to the cold store.
     *
     * @param worldId         canonical dimension identifier
     * @param storageCategory storage folder category ({@code "region"}, {@code "entities"}, {@code "poi"})
     * @param regionX         32x32 region X coordinate
     * @param regionZ         32x32 region Z coordinate
     * @param localSource     local NVMe {@code r.<rx>.<rz>.lca} file to upload
     */
    void uploadRegionAtomic(
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        Path localSource
    ) throws IOException;

    /**
     * Returns {@code true} if the cold store currently holds a durable copy of the specified
     * region file.
     */
    boolean hasRegion(String worldId, String storageCategory, int regionX, int regionZ) throws IOException;

    @Override
    default void close() throws IOException {
    }
}
