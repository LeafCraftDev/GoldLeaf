package dev.leafcraft.goldleaf.bluemap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.world.ChunkConsumer;
import de.bluecolored.bluemap.core.world.Region;
import de.bluecolored.bluemap.core.world.mca.ChunkLoader;
import de.bluecolored.bluemap.core.world.mca.region.RegionType;
import io.papermc.paper.spi.PaperChunkDataReadSpi;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ChunkNbtData;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ReadSource;
import io.papermc.paper.spi.PaperChunkDataReadSpi.RegionCoord;
import io.papermc.paper.spi.PaperChunkDataReadSpi.RegionNbtSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link LeafAnvilBlueMapAddon}, {@link LcaRegionType}, and
 * {@link LcaBlueMapRegion} ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-044} §8.1).
 */
final class LcaBlueMapAddonTest {

    private record DecodedChunk(byte[] payload, Compression compression) {
    }

    private static final DecodedChunk EMPTY = new DecodedChunk(new byte[0], Compression.NONE);
    private static final DecodedChunk ERRORED = new DecodedChunk(new byte[]{-1}, Compression.NONE);

    private static final ChunkLoader<DecodedChunk> TEST_LOADER = new ChunkLoader<>() {
        @Override
        public DecodedChunk load(
            final byte[] data,
            final int offset,
            final int length,
            final Compression compression
        ) {
            final byte[] copy = new byte[length];
            System.arraycopy(data, offset, copy, 0, length);
            return new DecodedChunk(copy, compression);
        }

        @Override
        public DecodedChunk emptyChunk() {
            return EMPTY;
        }

        @Override
        public DecodedChunk erroredChunk() {
            return ERRORED;
        }
    };

    @AfterEach
    void tearDown() {
        PaperChunkDataReadSpi.resetDefault();
    }

    @Test
    void addonRegistersLcaRegionTypeAndResolvesNegativeQuadrantFilenames(@TempDir final Path tempDir) throws Exception {
        final LeafAnvilBlueMapAddon addon = new LeafAnvilBlueMapAddon();
        addon.run();
        addon.run(); // idempotent

        assertSame(LcaRegionType.INSTANCE, RegionType.REGISTRY.get(LcaRegionType.KEY));
        assertSame(LcaRegionType.INSTANCE, RegionType.forFileName("r.0.0.lca"));
        assertSame(LcaRegionType.INSTANCE, RegionType.forFileName("r.-1.-2.lca"));
        assertEquals(new Vector2i(-1, -2), RegionType.regionForFileName("r.-1.-2.lca"));
        assertNull(LcaRegionType.INSTANCE.getRegionFromFileName("r.0.0.mca"));
        assertNull(LcaRegionType.INSTANCE.getRegionFromFileName("not-a-region.lca"));

        final Path lcaFile = tempDir.resolve("r.-1.0.lca");
        Files.write(lcaFile, new byte[]{1, 2, 3, 4});
        final Region<DecodedChunk> loaded = RegionType.loadRegion(TEST_LOADER, tempDir, -1, 0);
        assertInstanceOf(LcaBlueMapRegion.class, loaded);
        assertTrue(loaded.exists());
    }

    @Test
    void loadsAndIteratesUncompressedChunksWithFilterAndFingerprintUpdates(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);
        final Path regionFile = regionDir.resolve("r.-1.0.lca");
        Files.write(regionFile, new byte[]{10, 20, 30, 40});
        Files.setLastModifiedTime(regionFile, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));

        final byte[] chunkA = "CHUNK_A_NBT".getBytes(StandardCharsets.UTF_8);
        final byte[] chunkB = "CHUNK_B_NBT".getBytes(StandardCharsets.UTF_8);
        final int idxA = RegionNbtSnapshot.localIndex(-30, 5); // local (2, 5)
        final int idxB = RegionNbtSnapshot.localIndex(-1, 31); // local (31, 31)

        PaperChunkDataReadSpi.register(new PaperChunkDataReadSpi.Provider() {
            @Override
            public CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAsync(
                final String worldName,
                final int chunkX,
                final int chunkZ
            ) {
                if ("minecraft:overworld".equals(worldName) && chunkX == -30 && chunkZ == 5) {
                    return CompletableFuture.completedFuture(
                        Optional.of(new ChunkNbtData(worldName, chunkX, chunkZ, ReadSource.COLD_DISK, chunkA))
                    );
                }
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public CompletableFuture<RegionNbtSnapshot> readRegionNbtAsync(
                final String worldName,
                final int regionX,
                final int regionZ
            ) {
                if ("minecraft:overworld".equals(worldName) && regionX == -1 && regionZ == 0) {
                    final Map<Integer, byte[]> map = new LinkedHashMap<>();
                    map.put(idxA, chunkA);
                    map.put(idxB, chunkB);
                    return CompletableFuture.completedFuture(
                        new RegionNbtSnapshot(worldName, regionX, regionZ, map)
                    );
                }
                return CompletableFuture.completedFuture(new RegionNbtSnapshot(worldName, regionX, regionZ, Map.of()));
            }

            @Override
            public CompletableFuture<List<RegionCoord>> listPopulatedRegionsAsync(final String worldName) {
                return CompletableFuture.completedFuture(List.of(new RegionCoord(-1, 0)));
            }

            @Override
            public Optional<String> resolveWorldNameForRegionFolder(final Path folder) {
                return folder.toAbsolutePath().normalize().equals(regionDir.toAbsolutePath().normalize())
                    ? Optional.of("minecraft:overworld")
                    : Optional.empty();
            }
        });

        final LcaBlueMapRegion<DecodedChunk> region = new LcaBlueMapRegion<>(TEST_LOADER, regionFile);

        // Single-chunk load uses Compression.NONE
        final DecodedChunk single = region.loadChunk(-30, 5);
        assertEquals(Compression.NONE, single.compression());
        assertArrayEquals(chunkA, single.payload());
        assertSame(EMPTY, region.loadChunk(-10, 10));

        // Full iteration respects ChunkConsumer#filter and delivers exact global chunk coordinates
        final List<String> accepted = new ArrayList<>();
        region.iterateAllChunks(new ChunkConsumer<>() {
            @Override
            public boolean filter(final int chunkX, final int chunkZ, final int timestamp) {
                assertEquals(1_700_000_000, timestamp);
                return chunkX == -30 && chunkZ == 5;
            }

            @Override
            public void accept(final int chunkX, final int chunkZ, final DecodedChunk chunk) {
                assertEquals(Compression.NONE, chunk.compression());
                accepted.add(chunkX + "," + chunkZ + ":" + new String(chunk.payload(), StandardCharsets.UTF_8));
            }
        });
        assertEquals(List.of("-30,5:CHUNK_A_NBT"), accepted);

        // Fingerprint changes deterministically when the .lca file is modified (drives bluemap update)
        final long fpBefore = region.fingerprint();
        assertNotEquals(0L, fpBefore);
        Files.write(regionFile, new byte[]{10, 20, 30, 40, 50, 60});
        Files.setLastModifiedTime(regionFile, FileTime.from(Instant.ofEpochSecond(1_700_000_120L)));
        final long fpAfter = region.fingerprint();
        assertNotEquals(fpBefore, fpAfter);

        // Unregistered world folder fails gracefully to empty chunks without throwing
        PaperChunkDataReadSpi.resetDefault();
        assertSame(EMPTY, region.loadChunk(-30, 5));
        final List<String> unmapped = new ArrayList<>();
        region.iterateAllChunks((cx, cz, chunk) -> unmapped.add(cx + "," + cz));
        assertTrue(unmapped.isEmpty());
    }

    @Test
    void propagatesIoFailuresThroughConsumerFailAndRejectsInvalidFilename(@TempDir final Path tempDir) throws Exception {
        assertThrows(IllegalArgumentException.class,
            () -> new LcaBlueMapRegion<>(TEST_LOADER, tempDir.resolve("r.0.0.mca")));

        final Path regionFile = tempDir.resolve("r.0.0.lca");
        Files.write(regionFile, new byte[]{1, 2, 3});
        assertFalse(new LcaBlueMapRegion<>(TEST_LOADER, tempDir.resolve("r.9.9.lca")).exists());

        final ChunkLoader<DecodedChunk> failingLoader = new ChunkLoader<>() {
            @Override
            public DecodedChunk load(final byte[] data, final int off, final int len, final Compression c)
                throws IOException {
                throw new IOException("corrupt chunk payload");
            }

            @Override
            public DecodedChunk emptyChunk() {
                return EMPTY;
            }

            @Override
            public DecodedChunk erroredChunk() {
                return ERRORED;
            }
        };

        PaperChunkDataReadSpi.register(new PaperChunkDataReadSpi.Provider() {
            @Override
            public CompletableFuture<Optional<ChunkNbtData>> readChunkNbtAsync(final String w, final int x, final int z) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public CompletableFuture<RegionNbtSnapshot> readRegionNbtAsync(final String w, final int rx, final int rz) {
                return CompletableFuture.completedFuture(
                    new RegionNbtSnapshot(w, rx, rz, Map.of(0, new byte[]{9, 9}))
                );
            }

            @Override
            public CompletableFuture<List<RegionCoord>> listPopulatedRegionsAsync(final String w) {
                return CompletableFuture.completedFuture(List.of());
            }

            @Override
            public Optional<String> resolveWorldNameForRegionFolder(final Path folder) {
                return Optional.of("world");
            }
        });

        final List<String> failures = new ArrayList<>();
        final LcaBlueMapRegion<DecodedChunk> region = new LcaBlueMapRegion<>(failingLoader, regionFile);
        region.iterateAllChunks(new ChunkConsumer<>() {
            @Override
            public void accept(final int chunkX, final int chunkZ, final DecodedChunk chunk) {
                throw new AssertionError("Should not accept failed chunk");
            }

            @Override
            public void fail(final int chunkX, final int chunkZ, final IOException exception) {
                failures.add(chunkX + "," + chunkZ + ":" + exception.getMessage());
            }
        });
        assertEquals(List.of("0,0:corrupt chunk payload"), failures);
    }
}
