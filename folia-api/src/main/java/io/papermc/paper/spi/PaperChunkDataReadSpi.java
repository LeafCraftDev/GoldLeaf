package io.papermc.paper.spi;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 non-hydrating async chunk and region NBT read SPI ({@code goldleaf-ADR-044} §8.1,
 * {@code goldleaf-ADR-005}, {@code S-002}, {@code S-005}).
 *
 * <p>Allows map renderers, exporters, and external world-scanning plugins to read raw uncompressed
 * Mojang chunk NBT directly from GoldLeaf's active {@code .lca} / {@code .mca} storage backend
 * off-tick without activating Folia regionizers, acquiring chunk tickets, or parsing on-disk
 * {@code .mca} sectors manually.</p>
 *
 * <p>All methods return immediately without blocking tick threads and degrade cleanly when no
 * Layer 2 provider is registered.</p>
 */
public final class PaperChunkDataReadSpi {

    /**
     * Source backing tier from which the chunk NBT snapshot was read.
     */
    public enum ReadSource {
        /**
         * Served from an in-memory live chunk or residency cache.
         */
        HOT_MEMORY,
        /**
         * Served directly from cold on-disk {@code .lca} or {@code .mca} storage off-tick.
         */
        COLD_DISK,
        /**
         * Served from a remote shard or cold-storage replica.
         */
        REMOTE_REPLICA,
        /**
         * Reconstructed off-tick from GoldLeaf's historical 4D snapshot archive ({@code goldleaf-ADR-054}).
         */
        HISTORICAL_ARCHIVE
    }

    /**
     * Region coordinate pair {@code (regionX, regionZ)} matching {@code r.<x>.<z>.(lca|mca)}.
     *
     * @param regionX region X coordinate ({@code chunkX >> 5})
     * @param regionZ region Z coordinate ({@code chunkZ >> 5})
     */
    public record RegionCoord(int regionX, int regionZ) {
    }

    /**
     * Uncompressed Mojang chunk NBT payload for a single chunk.
     *
     * @param worldName            world name or canonical dimension identifier
     * @param chunkX               chunk X coordinate
     * @param chunkZ               chunk Z coordinate
     * @param source               backing tier that supplied the payload
     * @param uncompressedNbtBytes raw uncompressed Mojang NBT compound bytes
     */
    public record ChunkNbtData(
        String worldName,
        int chunkX,
        int chunkZ,
        ReadSource source,
        byte[] uncompressedNbtBytes
    ) {
        /**
         * Validates non-null chunk metadata and payload bytes.
         *
         * @param worldName            world name or canonical dimension identifier
         * @param chunkX               chunk X coordinate
         * @param chunkZ               chunk Z coordinate
         * @param source               backing tier that supplied the payload
         * @param uncompressedNbtBytes raw uncompressed Mojang NBT compound bytes
         */
        public ChunkNbtData {
            Objects.requireNonNull(worldName, "worldName");
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(uncompressedNbtBytes, "uncompressedNbtBytes");
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ChunkNbtData other)) {
                return false;
            }
            return this.chunkX == other.chunkX
                && this.chunkZ == other.chunkZ
                && this.worldName.equals(other.worldName)
                && this.source == other.source
                && Arrays.equals(this.uncompressedNbtBytes, other.uncompressedNbtBytes);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.worldName, this.chunkX, this.chunkZ, this.source);
            return 31 * result + Arrays.hashCode(this.uncompressedNbtBytes);
        }

        @Override
        public String toString() {
            return "ChunkNbtData[worldName=" + this.worldName
                + ", chunkX=" + this.chunkX
                + ", chunkZ=" + this.chunkZ
                + ", source=" + this.source
                + ", uncompressedNbtBytes=" + Arrays.toString(this.uncompressedNbtBytes) + "]";
        }
    }

    /**
     * Uncompressed Mojang chunk NBT payloads for every populated chunk in a {@code 32x32} region,
     * keyed by region-local index {@code ((chunkZ & 31) << 5) | (chunkX & 31)}.
     *
     * @param worldName          world name or canonical dimension identifier
     * @param regionX            region X coordinate
     * @param regionZ            region Z coordinate
     * @param chunksByLocalIndex immutable map from region-local chunk index ({@code 0..1023}) to uncompressed NBT bytes
     */
    public record RegionNbtSnapshot(
        String worldName,
        int regionX,
        int regionZ,
        Map<Integer, byte[]> chunksByLocalIndex
    ) {
        /**
         * Validates the world name and freezes the per-chunk NBT payload map.
         *
         * @param worldName          world name or canonical dimension identifier
         * @param regionX            region X coordinate
         * @param regionZ            region Z coordinate
         * @param chunksByLocalIndex per-chunk uncompressed NBT bytes keyed by region-local index
         */
        public RegionNbtSnapshot {
            Objects.requireNonNull(worldName, "worldName");
            chunksByLocalIndex = chunksByLocalIndex == null ? Map.of() : Map.copyOf(chunksByLocalIndex);
        }

        /**
         * Computes the region-local index ({@code 0..1023}) for chunk coordinates {@code (chunkX, chunkZ)}.
         *
         * @param chunkX chunk X coordinate
         * @param chunkZ chunk Z coordinate
         * @return region-local index {@code ((chunkZ & 31) << 5) | (chunkX & 31)}
         */
        public static int localIndex(final int chunkX, final int chunkZ) {
            return ((chunkZ & 31) << 5) | (chunkX & 31);
        }
    }

    /**
     * Layer 2 backend implementation of {@link PaperChunkDataReadSpi}.
     */
    public interface Provider {

        /**
         * Reads uncompressed Mojang NBT bytes for a single chunk off-tick without loading or ticketing the chunk.
         *
         * @param worldName world name or canonical dimension identifier
         * @param chunkX    chunk X coordinate
         * @param chunkZ    chunk Z coordinate
         * @return future completing with the chunk NBT payload if present
         */
        CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAsync(String worldName, int chunkX, int chunkZ);

        /**
         * Reads uncompressed Mojang NBT bytes for all populated chunks in a {@code 32x32} region off-tick.
         *
         * @param worldName world name or canonical dimension identifier
         * @param regionX   region X coordinate
         * @param regionZ   region Z coordinate
         * @return future completing with the region NBT snapshot
         */
        CompletableFuture<RegionNbtSnapshot> readRegionNbtAsync(String worldName, int regionX, int regionZ);

        /**
         * Lists all populated region coordinates discovered for the target world off-tick.
         *
         * @param worldName world name or canonical dimension identifier
         * @return future completing with sorted populated region coordinates
         */
        CompletableFuture<List<RegionCoord>> listPopulatedRegionsAsync(String worldName);

        /**
         * Reads uncompressed Mojang NBT bytes for a single chunk at or before {@code targetWallTimeMillis}
         * from the historical 4D snapshot archive off-tick without hydrating the chunk or acquiring tickets
         * ({@code goldleaf-ADR-044} §8.1, {@code goldleaf-ADR-054}, {@code S-002}, {@code S-005}).
         *
         * @param worldName            world name or canonical dimension identifier
         * @param chunkX               chunk X coordinate
         * @param chunkZ               chunk Z coordinate
         * @param targetWallTimeMillis target UTC epoch milliseconds (inclusive upper bound)
         * @return future completing with the reconstructed historical chunk NBT payload if available
         */
        default CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAtAsync(
            final String worldName,
            final int chunkX,
            final int chunkZ,
            final long targetWallTimeMillis
        ) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        /**
         * Resolves the canonical world identifier associated with an on-disk region directory.
         *
         * @param regionFolder path to a world's {@code region/} directory
         * @return resolved world identifier, if managed by the provider
         */
        default Optional<String> resolveWorldNameForRegionFolder(final Path regionFolder) {
            return Optional.empty();
        }
    }

    private static final Provider NOOP = new Provider() {
        @Override
        public CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAsync(
            final String worldName,
            final int chunkX,
            final int chunkZ
        ) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        @Override
        public CompletableFuture<RegionNbtSnapshot> readRegionNbtAsync(
            final String worldName,
            final int regionX,
            final int regionZ
        ) {
            return CompletableFuture.completedFuture(new RegionNbtSnapshot(worldName, regionX, regionZ, Map.of()));
        }

        @Override
        public CompletableFuture<List<RegionCoord>> listPopulatedRegionsAsync(final String worldName) {
            return CompletableFuture.completedFuture(List.of());
        }
    };

    private static volatile Provider provider = NOOP;

    private PaperChunkDataReadSpi() {
    }

    /**
     * Registers the active Layer 2 provider, or restores the no-op default if {@code impl} is {@code null}.
     *
     * @param impl provider implementation to bind, or {@code null} to reset
     */
    public static void register(final @Nullable Provider impl) {
        provider = impl != null ? impl : NOOP;
    }

    /**
     * Resets the SPI to its built-in no-op provider.
     */
    public static void resetDefault() {
        provider = NOOP;
    }

    /**
     * Returns whether a non-default Layer 2 provider is currently registered.
     *
     * @return {@code true} if a provider is active
     */
    public static boolean isRegistered() {
        return provider != NOOP;
    }

    /**
     * Returns the currently active provider (never {@code null}).
     *
     * @return active provider
     */
    public static Provider get() {
        return provider;
    }

    /**
     * Reads raw uncompressed Mojang chunk NBT off-tick without hydrating the chunk or acquiring tickets.
     *
     * @param worldName world name or canonical dimension identifier
     * @param chunkX    chunk X coordinate
     * @param chunkZ    chunk Z coordinate
     * @return future completing with the chunk NBT payload if present
     */
    public static CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAsync(
        final String worldName,
        final int chunkX,
        final int chunkZ
    ) {
        Objects.requireNonNull(worldName, "worldName");
        return provider.readChunkNbtAsync(worldName, chunkX, chunkZ);
    }

    /**
     * Reads raw uncompressed Mojang chunk NBT at or before {@code targetWallTimeMillis} off-tick
     * without hydrating the chunk or acquiring tickets ({@code goldleaf-ADR-044} §8.1,
     * {@code goldleaf-ADR-054}, {@code S-002}, {@code S-005}).
     *
     * @param worldName            world name or canonical dimension identifier
     * @param chunkX               chunk X coordinate
     * @param chunkZ               chunk Z coordinate
     * @param targetWallTimeMillis target UTC epoch milliseconds (inclusive upper bound)
     * @return future completing with the historical chunk NBT payload if present
     */
    public static CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAtAsync(
        final String worldName,
        final int chunkX,
        final int chunkZ,
        final long targetWallTimeMillis
    ) {
        Objects.requireNonNull(worldName, "worldName");
        return provider.readChunkNbtAtAsync(worldName, chunkX, chunkZ, targetWallTimeMillis);
    }

    /**
     * Reads raw uncompressed Mojang chunk NBT for every populated chunk in region {@code (regionX, regionZ)}
     * off-tick without hydrating chunks or acquiring tickets.
     *
     * @param worldName world name or canonical dimension identifier
     * @param regionX   region X coordinate
     * @param regionZ   region Z coordinate
     * @return future completing with the region NBT snapshot
     */
    public static CompletableFuture<RegionNbtSnapshot> readRegionNbtAsync(
        final String worldName,
        final int regionX,
        final int regionZ
    ) {
        Objects.requireNonNull(worldName, "worldName");
        return provider.readRegionNbtAsync(worldName, regionX, regionZ);
    }

    /**
     * Lists populated region coordinates for {@code worldName} off-tick.
     *
     * @param worldName world name or canonical dimension identifier
     * @return future completing with populated region coordinates
     */
    public static CompletableFuture<List<RegionCoord>> listPopulatedRegionsAsync(final String worldName) {
        Objects.requireNonNull(worldName, "worldName");
        return provider.listPopulatedRegionsAsync(worldName);
    }

    /**
     * Resolves the canonical world identifier associated with an on-disk region directory.
     *
     * @param regionFolder path to a world's {@code region/} directory
     * @return resolved world identifier, if managed by the active provider
     */
    public static Optional<String> resolveWorldNameForRegionFolder(final @Nullable Path regionFolder) {
        if (regionFolder == null) {
            return Optional.empty();
        }
        return provider.resolveWorldNameForRegionFolder(regionFolder);
    }
}
