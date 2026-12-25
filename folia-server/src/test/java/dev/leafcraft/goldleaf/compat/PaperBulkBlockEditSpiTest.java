package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.papermc.paper.spi.PaperBulkBlockEditSpi;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditBatch;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BulkEditResult;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.CuboidFillRequest;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1A tests for region-partitioned, {@code .lca}-aware {@link PaperBulkBlockEditSpi}
 * enforcing {@code S-003} claims, {@link RegionShardFence}, {@code sectionEpoch} tracking,
 * and Starlight relight queueing ({@code goldleaf-ADR-044} §8.3, §12 Gate 1A, {@code COMPAT-10}).
 */
final class PaperBulkBlockEditSpiTest {

    @BeforeEach
    void setUp() {
        PaperBulkBlockEditSpi.register(new GoldLeafBulkBlockEditService());
    }

    @AfterEach
    void tearDown() {
        RegionShardFence.resetDefault();
        PaperBulkBlockEditSpi.resetDefault();
    }

    @Test
    void partitionsAcrossRegionsEnforcesClaimsAndRemoteFencesAndTracksSectionEpochs() {
        RegionShardFence.register(new RegionShardFence() {
            @Override
            public boolean isMergeFenced(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz,
                final int nx,
                final int nz
            ) {
                return false;
            }

            @Override
            public boolean isRemoteLeasedSection(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz
            ) {
                return sx == 5 && sz == 5;
            }
        });

        final UUID actor = UUID.randomUUID();
        final List<BlockEditOp> ops = List.of(
            // Region (0,0), section (0, 4, 0) - allowed
            new BlockEditOp(1, 64, 1, "minecraft:stone"),
            new BlockEditOp(2, 65, 2, "minecraft:stone"),
            // Region (0,0) - denied by S-003 claim verifier (x == 10 protected)
            new BlockEditOp(10, 64, 10, "minecraft:tnt"),
            // Region (1,0), section (16, 5, 0) - allowed
            new BlockEditOp(260, 80, 5, "minecraft:oak_planks"),
            // Region (5,5) - fenced on remote shard (5 * 16 * 16 = 1280)
            new BlockEditOp(1285, 64, 1285, "minecraft:bedrock")
        );

        final BulkEditBatch batch = new BulkEditBatch("world", actor, ops, true, true);
        final BulkEditResult result = PaperBulkBlockEditSpi.submitBulkEdit(
            batch,
            (actorId, worldName, x, y, z) -> x != 10
        ).join();

        assertEquals(3, result.appliedBlocks());
        assertEquals(1, result.claimDeniedBlocks());
        assertEquals(1, result.remoteFencedBlocks());
        assertEquals(2, result.regionsTouched());
        assertEquals(2, result.sectionsEpochIncremented());
        assertEquals(2, result.relightSectionsQueued());
    }

    @Test
    void cuboidFillPartitionsAcrossRegionsEnforcesClaimsAndRemoteFencesZeroAlloc() {
        RegionShardFence.register(new RegionShardFence() {
            @Override
            public boolean isMergeFenced(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz,
                final int nx,
                final int nz
            ) {
                return false;
            }

            @Override
            public boolean isRemoteLeasedSection(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz
            ) {
                return sx == 1 && sz == 0;
            }
        });

        // Crosses region (0,0) [x=254..255] and fenced region (1,0) [x=256..257]; 4x2x2 = 16 blocks
        // 8 blocks in region (1,0) fenced; in region (0,0) 8 blocks total with x==254 denied (4 denied, 4 applied)
        final CuboidFillRequest request = new CuboidFillRequest(
            "world",
            UUID.randomUUID(),
            257, 65, 1,
            254, 64, 0,
            "minecraft:stone",
            true,
            true
        );
        final BulkEditResult result = PaperBulkBlockEditSpi.submitCuboidFill(
            request,
            (actorId, worldName, x, y, z) -> x != 254
        ).join();

        assertEquals(4, result.appliedBlocks());
        assertEquals(4, result.claimDeniedBlocks());
        assertEquals(8, result.remoteFencedBlocks());
        assertEquals(1, result.regionsTouched());
        assertEquals(1, result.sectionsEpochIncremented());
        assertEquals(1, result.relightSectionsQueued());

        final BulkEditResult allowAll = PaperBulkBlockEditSpi.submitCuboidFill(
            new CuboidFillRequest("world", null, 0, 10, 0, 31, 25, 31, "minecraft:sandstone", true, false),
            ClaimVerifier.ALLOW_ALL
        ).join();
        assertEquals(32 * 16 * 32, allowAll.appliedBlocks());
        assertEquals(0, allowAll.claimDeniedBlocks());
        assertEquals(1, allowAll.regionsTouched());
    }
}
