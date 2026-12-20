package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link ColdLcaDirectBlockEditExecutor} and {@link CrossRegionBlockEditPipe.ChunkBatch#mergeFromOlder}
 * ({@code goldleaf-ADR-044} §8.3, {@code goldleaf-ADR-005}, {@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}).
 */
final class ColdLcaDirectBlockEditExecutorTest {

    private static final String WORLD_ID = "minecraft:overworld";

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void tearDown() {
        ColdLcaDirectBlockEditExecutor.resetMetricsForTest();
    }

    private static CompoundTag buildFullChunkTag(
        final int chunkX,
        final int chunkZ,
        final boolean withBlockEntity,
        final String status
    ) {
        final CompoundTag root = new CompoundTag();
        root.putInt("DataVersion", 4189);
        root.putInt("xPos", chunkX);
        root.putInt("zPos", chunkZ);
        root.putInt("yPos", -4);
        root.putString("Status", status);
        root.putLong("LastUpdate", 100L);
        root.putLong("InhabitedTime", 10L);
        root.putBoolean("isLightOn", true);

        final ListTag blockEntities = new ListTag();
        if (withBlockEntity) {
            final CompoundTag chest = new CompoundTag();
            chest.putString("id", "minecraft:chest");
            chest.putInt("x", (chunkX << 4) + 1);
            chest.putInt("y", 0);
            chest.putInt("z", (chunkZ << 4) + 1);
            blockEntities.add(chest);
        }
        root.put("block_entities", blockEntities);

        final ListTag sections = new ListTag();
        final CompoundTag sec0 = new CompoundTag();
        sec0.putByte("Y", (byte) 0);
        final CompoundTag blockStates = new CompoundTag();
        final ListTag palette = new ListTag();
        final CompoundTag stone = new CompoundTag();
        stone.putString("Name", "minecraft:stone");
        palette.add(stone);
        blockStates.put("palette", palette);
        sec0.put("block_states", blockStates);
        sections.add(sec0);
        root.put("sections", sections);
        return root;
    }

    private static void writeChunk(
        final LcaRegionStorageProvider provider,
        final int chunkX,
        final int chunkZ,
        final CompoundTag tag
    ) throws Exception {
        final MoonriseRegionFileIO.RegionDataController.WriteData wd = provider.startWrite(chunkX, chunkZ, tag);
        provider.finishWrite(chunkX, chunkZ, wd);
        provider.flush();
    }

    private static BlockState readBlockFromColdFrame(
        final LcaRegionStorageProvider provider,
        final int chunkX,
        final int chunkZ,
        final int worldX,
        final int worldY,
        final int worldZ
    ) throws Exception {
        final var lookup = LcaDirectSectionSerializer.canonicalToRuntimeStateLookup();
        final RawChunkFrameSnapshot frame = provider.readRawChunkFrame(chunkX, chunkZ, lookup);
        assertNotNull(frame, "Expected persisted .lca frame");
        final int secIdx = (worldY >> 4) - frame.minSectionY();
        final int entry16 = frame.sectionDirectoryEntry16(secIdx);
        if (entry16 == 0) {
            return Blocks.AIR.defaultBlockState();
        }
        if ((entry16 & 0x8000) != 0) {
            final int runtimeId = frame.resolveInlineUniformRuntimeStateId(secIdx, lookup);
            return Block.stateById(runtimeId);
        }
        final var section = frame.tryExtractBlockSection(secIdx, lookup);
        assertNotNull(section, "Expected decodable block section");
        final int yzx = ((worldY & 15) << 8) | ((worldZ & 15) << 4) | (worldX & 15);
        final int runtimeId = section.queryVoxelRuntimeId(yzx);
        return Block.stateById(runtimeId);
    }

    private static GoldLeafConfig.Storage lcaConfig() {
        final GoldLeafConfig.Storage cfg = new GoldLeafConfig.Storage();
        cfg.format = "lca";
        cfg.autoMigrateMca = false;
        return cfg;
    }

    @Test
    void coldCuboidUniformFillAndPartialTrimMutateLcaDirectlyAndClearStaleLight(@TempDir final Path dir) throws Exception {
        final Path regionDir = dir.resolve("region");
        Files.createDirectories(regionDir);

        try (LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(regionDir, lcaConfig(), WORLD_ID)) {
            writeChunk(provider, 2, 3, buildFullChunkTag(2, 3, false, "minecraft:full"));

            // 1. Full uniform section fill at y=16..31 (section Y=1) with DIAMOND_BLOCK
            final ColdLcaDirectBlockEditExecutor.ColdEditResult fillRes =
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider,
                    WORLD_ID,
                    WORLD_ID,
                    2,
                    3,
                    32, 16, 48,
                    47, 31, 63,
                    Blocks.DIAMOND_BLOCK.defaultBlockState(),
                    true,
                    () -> false,
                    () -> { }
                );
            assertEquals(ColdLcaDirectBlockEditExecutor.Outcome.APPLIED, fillRes.outcome());
            assertEquals(4096, fillRes.appliedBlocks());
            assertEquals(1, fillRes.sectionsTouched());
            assertEquals(1L, ColdLcaDirectBlockEditExecutor.coldChunksMutated());

            // Verify section Y=1 is diamond_block and section Y=0 remained untouched stone
            assertSame(Blocks.DIAMOND_BLOCK.defaultBlockState(), readBlockFromColdFrame(provider, 2, 3, 35, 20, 52));
            assertSame(Blocks.STONE.defaultBlockState(), readBlockFromColdFrame(provider, 2, 3, 35, 5, 52));

            // Verify isLightOn was cleared so Starlight relights on next load
            final RawChunkFrameSnapshot afterFill = provider.readRawChunkFrame(
                2, 3, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            assertNotNull(afterFill);
            assertFalse(afterFill.hasIsLightOn(), "triggerRelight=true must clear stale isLightOn in residual tail");

            // 2. Identical uniform fill is an O(1) no-op
            final ColdLcaDirectBlockEditExecutor.ColdEditResult noopRes =
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider,
                    WORLD_ID,
                    WORLD_ID,
                    2,
                    3,
                    32, 16, 48,
                    47, 31, 63,
                    Blocks.DIAMOND_BLOCK.defaultBlockState(),
                    true,
                    () -> false,
                    () -> { }
                );
            assertEquals(ColdLcaDirectBlockEditExecutor.Outcome.APPLIED, noopRes.outcome());
            assertEquals(0, noopRes.appliedBlocks());

            // 3. Partial-box trim to AIR inside section Y=0 (4x4x4 = 64 blocks)
            final ColdLcaDirectBlockEditExecutor.ColdEditResult trimRes =
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider,
                    WORLD_ID,
                    WORLD_ID,
                    2,
                    3,
                    34, 2, 50,
                    37, 5, 53,
                    Blocks.AIR.defaultBlockState(),
                    false,
                    () -> false,
                    () -> { }
                );
            assertEquals(ColdLcaDirectBlockEditExecutor.Outcome.APPLIED, trimRes.outcome());
            assertEquals(64, trimRes.appliedBlocks());
            assertEquals(1, trimRes.sectionsTouched());
            assertSame(Blocks.AIR.defaultBlockState(), readBlockFromColdFrame(provider, 2, 3, 35, 3, 51));
            assertSame(Blocks.STONE.defaultBlockState(), readBlockFromColdFrame(provider, 2, 3, 33, 3, 51));
        }
    }

    @Test
    void coldOpsAndCrossRegionChunkBatchPersistStatefulBlocksToLca(@TempDir final Path dir) throws Exception {
        final Path regionDir = dir.resolve("region");
        Files.createDirectories(regionDir);
        final BlockState southStairs = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.SOUTH);

        try (LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(regionDir, lcaConfig(), WORLD_ID)) {
            writeChunk(provider, 0, 0, buildFullChunkTag(0, 0, false, "minecraft:full"));

            // Sparse ops across two sections
            final List<ServerLevelBulkBlockEditExecutor.ResolvedBlockOp> ops = List.of(
                new ServerLevelBulkBlockEditExecutor.ResolvedBlockOp(1, 2, 3, Blocks.GOLD_BLOCK.defaultBlockState()),
                new ServerLevelBulkBlockEditExecutor.ResolvedBlockOp(4, 20, 5, southStairs)
            );
            final ColdLcaDirectBlockEditExecutor.ColdEditResult opsRes = ColdLcaDirectBlockEditExecutor.applyOpsCold(
                provider, WORLD_ID, WORLD_ID, 0, 0, ops, -64, 319, true, () -> false, () -> { }
            );
            assertEquals(ColdLcaDirectBlockEditExecutor.Outcome.APPLIED, opsRes.outcome());
            assertEquals(2, opsRes.appliedBlocks());
            assertEquals(2, opsRes.sectionsTouched());
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), readBlockFromColdFrame(provider, 0, 0, 1, 2, 3));
            assertSame(southStairs, readBlockFromColdFrame(provider, 0, 0, 4, 20, 5));

            // CrossRegionBlockEditPipe.ChunkBatch (sectionIdx 4 = sectionY 0, sectionIdx 6 = sectionY 2)
            final CrossRegionBlockEditPipe.ChunkBatch batch = new CrossRegionBlockEditPipe.ChunkBatch(24);
            batch.put(4, (1 << 8) | (2 << 4) | 3, Blocks.EMERALD_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS);
            for (int pos12 = 0; pos12 < 4096; pos12++) {
                batch.put(6, pos12, Blocks.IRON_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            final ColdLcaDirectBlockEditExecutor.ColdEditResult batchRes = ColdLcaDirectBlockEditExecutor.applyBatchCold(
                provider, WORLD_ID, WORLD_ID, 0, 0, batch, () -> false, () -> { }
            );
            assertEquals(ColdLcaDirectBlockEditExecutor.Outcome.APPLIED, batchRes.outcome());
            assertEquals(4097, batchRes.appliedBlocks());
            assertEquals(2, batchRes.sectionsTouched());
            assertSame(Blocks.EMERALD_BLOCK.defaultBlockState(), readBlockFromColdFrame(provider, 0, 0, 3, 1, 2));
            assertSame(Blocks.IRON_BLOCK.defaultBlockState(), readBlockFromColdFrame(provider, 0, 0, 7, 35, 9));
        }
    }

    @Test
    void failClosedGuardsRejectIneligibleChunksAndDetectPostCommitRace(@TempDir final Path dir) throws Exception {
        final Path regionDir = dir.resolve("region");
        Files.createDirectories(regionDir);

        try (LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(regionDir, lcaConfig(), WORLD_ID)) {
            writeChunk(provider, 0, 0, buildFullChunkTag(0, 0, false, "minecraft:full"));
            writeChunk(provider, 1, 0, buildFullChunkTag(1, 0, true, "minecraft:full"));
            writeChunk(provider, 2, 0, buildFullChunkTag(2, 0, false, "minecraft:features"));

            // Ungenerated chunk -> FALLBACK_LIVE
            assertEquals(
                ColdLcaDirectBlockEditExecutor.Outcome.FALLBACK_LIVE,
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider, WORLD_ID, WORLD_ID, 9, 9, 144, 0, 144, 159, 15, 159,
                    Blocks.STONE.defaultBlockState(), true, () -> false, () -> { }
                ).outcome()
            );
            // Existing block entity in chunk -> FALLBACK_LIVE (S-001)
            assertEquals(
                ColdLcaDirectBlockEditExecutor.Outcome.FALLBACK_LIVE,
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider, WORLD_ID, WORLD_ID, 1, 0, 16, 0, 0, 31, 15, 15,
                    Blocks.AIR.defaultBlockState(), true, () -> false, () -> { }
                ).outcome()
            );
            // Non-full proto-chunk -> FALLBACK_LIVE
            assertEquals(
                ColdLcaDirectBlockEditExecutor.Outcome.FALLBACK_LIVE,
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider, WORLD_ID, WORLD_ID, 2, 0, 32, 0, 0, 47, 15, 15,
                    Blocks.AIR.defaultBlockState(), true, () -> false, () -> { }
                ).outcome()
            );
            // Block-entity target state -> FALLBACK_LIVE
            assertEquals(
                ColdLcaDirectBlockEditExecutor.Outcome.FALLBACK_LIVE,
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider, WORLD_ID, WORLD_ID, 0, 0, 0, 0, 0, 1, 1, 1,
                    Blocks.CHEST.defaultBlockState(), true, () -> false, () -> { }
                ).outcome()
            );
            // Pre-existing live NewChunkHolder -> FALLBACK_LIVE without touching disk
            assertEquals(
                ColdLcaDirectBlockEditExecutor.Outcome.FALLBACK_LIVE,
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider, WORLD_ID, WORLD_ID, 0, 0, 0, 16, 0, 15, 31, 15,
                    Blocks.GOLD_BLOCK.defaultBlockState(), true, () -> true, () -> { }
                ).outcome()
            );
            assertSame(Blocks.AIR.defaultBlockState(), readBlockFromColdFrame(provider, 0, 0, 0, 16, 0));

            // DSN-1 post-commit race: live check returns false pre-read & pre-commit, true post-commit -> REPLAY_ON_LIVE
            final AtomicInteger liveChecks = new AtomicInteger();
            final ColdLcaDirectBlockEditExecutor.ColdEditResult raceRes =
                ColdLcaDirectBlockEditExecutor.applyCuboidCold(
                    provider, WORLD_ID, WORLD_ID, 0, 0, 0, 16, 0, 15, 31, 15,
                    Blocks.GOLD_BLOCK.defaultBlockState(), true,
                    () -> liveChecks.incrementAndGet() >= 3,
                    () -> { }
                );
            assertEquals(ColdLcaDirectBlockEditExecutor.Outcome.REPLAY_ON_LIVE, raceRes.outcome());
            assertEquals(1L, ColdLcaDirectBlockEditExecutor.coldPostCommitReplays());
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), readBlockFromColdFrame(provider, 0, 0, 0, 16, 0));
        }

        // Malformed compact residual tail fails closed (returns sentinel empty array)
        final byte[] truncated = ColdLcaDirectBlockEditExecutor.stripHeightmapsAndLightFromResidualTail(
            new byte[]{0x00}, true
        );
        assertNotNull(truncated);
        assertEquals(0, truncated.length);
    }

    @Test
    void chunkBatchMergeFromOlderPreservesStrictNewerWinsRyow() {
        final CrossRegionBlockEditPipe.ChunkBatch older = new CrossRegionBlockEditPipe.ChunkBatch(24);
        older.put(4, 10, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
        older.put(4, 20, Blocks.DIRT.defaultBlockState(), Block.UPDATE_CLIENTS);
        older.put(5, 30, Blocks.SAND.defaultBlockState(), Block.UPDATE_CLIENTS);

        final CrossRegionBlockEditPipe.ChunkBatch newer = new CrossRegionBlockEditPipe.ChunkBatch(24);
        newer.put(4, 10, Blocks.DIAMOND_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS);
        newer.put(4, 40, Blocks.GOLD_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS);

        newer.mergeFromOlder(older);

        assertSame(Blocks.DIAMOND_BLOCK.defaultBlockState(), newer.get(4, 10), "Newer write must win");
        assertSame(Blocks.DIRT.defaultBlockState(), newer.get(4, 20), "Non-overlapping older write must survive");
        assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), newer.get(4, 40), "Newer-only write must survive");
        assertSame(Blocks.SAND.defaultBlockState(), newer.get(5, 30), "Older-only section must attach");
        assertEquals(4, newer.totalWrites());
        assertTrue(newer.notifyClients());
    }
}
