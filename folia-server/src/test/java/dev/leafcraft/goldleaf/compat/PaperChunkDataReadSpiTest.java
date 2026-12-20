package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.storage.GoldLeafChunkDataReadService;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.papermc.paper.spi.PaperChunkDataReadSpi;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ChunkNbtData;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ReadSource;
import io.papermc.paper.spi.PaperChunkDataReadSpi.RegionCoord;
import io.papermc.paper.spi.PaperChunkDataReadSpi.RegionNbtSnapshot;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for non-hydrating {@link PaperChunkDataReadSpi} and
 * {@link GoldLeafChunkDataReadService} ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-044} §8.1,
 * {@code S-002}, {@code S-005}).
 */
final class PaperChunkDataReadSpiTest {

    @AfterEach
    void tearDown() {
        PaperChunkDataReadSpi.resetDefault();
    }

    @Test
    void readsColdLcaChunksAndListsRegionsWithoutHydration(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        final LcaRegionFileStorage lcaStorage = new LcaRegionFileStorage(regionDir);
        final LcaRegionStorageProvider provider = new LcaRegionStorageProvider(regionDir, lcaStorage);
        try {
            final CompoundTag chunkTag = new CompoundTag();
            chunkTag.putInt("DataVersion", 4189);
            chunkTag.putInt("xPos", 2);
            chunkTag.putInt("zPos", 3);
            chunkTag.putString("Status", "minecraft:full");
            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                NbtIo.write(chunkTag, dos);
            }
            final byte[] expectedNbt = baos.toByteArray();
            lcaStorage.writeChunkNbtBytes(2, 3, expectedNbt, 0, expectedNbt.length);
            lcaStorage.flush();

            final GoldLeafChunkDataReadService service = new GoldLeafChunkDataReadService(
                world -> "world".equals(world) ? provider : null,
                Runnable::run
            );
            PaperChunkDataReadSpi.register(service);

            final List<RegionCoord> regions = PaperChunkDataReadSpi.listPopulatedRegionsAsync("world").join();
            assertEquals(List.of(new RegionCoord(0, 0)), regions);

            final Optional<ChunkNbtData> single = PaperChunkDataReadSpi.readChunkNbtAsync("world", 2, 3).join();
            assertTrue(single.isPresent(), "Expected written .lca chunk (2,3) to be readable without hydration");
            assertEquals(ReadSource.COLD_DISK, single.get().source());
            assertTrue(single.get().uncompressedNbtBytes().length > 0);

            final Optional<ChunkNbtData> missing = PaperChunkDataReadSpi.readChunkNbtAsync("world", 9, 9).join();
            assertTrue(missing.isEmpty(), "Unpopulated chunk must return Optional.empty()");

            final RegionNbtSnapshot snap = PaperChunkDataReadSpi.readRegionNbtAsync("world", 0, 0).join();
            final int idx = RegionNbtSnapshot.localIndex(2, 3);
            assertTrue(snap.chunksByLocalIndex().containsKey(idx));
            assertArrayEquals(single.get().uncompressedNbtBytes(), snap.chunksByLocalIndex().get(idx));
        } finally {
            provider.close();
        }
    }

    @Test
    void scanRegionFolderListsBothLcaAndMcaWithoutDuplicates(@TempDir final Path tempDir) throws Exception {
        Files.createFile(tempDir.resolve("r.0.0.lca"));
        Files.createFile(tempDir.resolve("r.-1.2.lca"));
        Files.createFile(tempDir.resolve("r.0.0.mca"));
        Files.createFile(tempDir.resolve("r.3.-4.mca"));
        Files.createFile(tempDir.resolve("ignore.txt"));

        final List<RegionCoord> coords = GoldLeafChunkDataReadService.scanRegionFolder(tempDir);
        assertEquals(
            List.of(new RegionCoord(-1, 2), new RegionCoord(0, 0), new RegionCoord(3, -4)),
            coords
        );
    }

    @Test
    void resolvesWorldNameForRegisteredRegionFolderWithoutInternalLeaks(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("dimensions/minecraft/overworld/region");
        final Path otherDir = tempDir.resolve("dimensions/minecraft/the_nether/region");
        Files.createDirectories(regionDir);
        Files.createDirectories(otherDir);

        assertTrue(PaperChunkDataReadSpi.resolveWorldNameForRegionFolder(regionDir).isEmpty(),
            "Unregistered SPI must return Optional.empty()");
        assertTrue(PaperChunkDataReadSpi.resolveWorldNameForRegionFolder(null).isEmpty(),
            "Null region folder must return Optional.empty()");

        final LcaRegionFileStorage lcaStorage = new LcaRegionFileStorage(regionDir);
        final String testWorldId = "test:spi-folder-resolution";
        final LcaRegionStorageProvider provider = new LcaRegionStorageProvider(regionDir, lcaStorage, testWorldId, true);
        try {
            LcaResidencyManager.global().registerStorageProvider(testWorldId, provider);
            PaperChunkDataReadSpi.register(new GoldLeafChunkDataReadService(
                world -> testWorldId.equals(world) ? provider : null,
                Runnable::run
            ));

            assertEquals(
                Optional.of(testWorldId),
                PaperChunkDataReadSpi.resolveWorldNameForRegionFolder(regionDir)
            );
            assertTrue(
                PaperChunkDataReadSpi.resolveWorldNameForRegionFolder(otherDir).isEmpty(),
                "Unregistered region folder must return Optional.empty()"
            );
        } finally {
            LcaResidencyManager.global().unregisterStorageProvider(testWorldId, provider);
            provider.close();
        }
    }
}
