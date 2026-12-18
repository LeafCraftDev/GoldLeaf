package dev.leafcraft.goldleaf.spawning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.leafcraft.goldleaf.GoldLeafBootstrap;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.spawner.GoldLeafParallelSpawner;
import io.papermc.paper.spi.NaturalSpawnerSpi;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Gate 1A differential & fallback parity test for {@link NaturalSpawnerSpi} and
 * {@link GoldLeafParallelSpawner} ({@code goldleaf-ADR-048} {@code FOLIO-04}).
 */
final class NaturalSpawnerDifferentialParityTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void restoreSpi() {
        NaturalSpawnerSpi.register(GoldLeafParallelSpawner.global());
    }

    @Test
    void bootstrapRegistersParallelSpawnerAndUnregisteredSpiDefersCleanlyToVanilla() {
        GoldLeafBootstrap.registerAllLayer2Providers(GoldLeafConfig.get());
        assertNotNull(NaturalSpawnerSpi.get(), "GoldLeafBootstrap must register NaturalSpawnerSpi");

        // When SPI is unregistered, collectSpawnProposalsReadOnly cleanly marks every slot deferred for vanilla serial fallback
        NaturalSpawnerSpi.resetDefault();
        assertNull(NaturalSpawnerSpi.get());

        final ServerLevel level = mock(ServerLevel.class);
        final LevelChunk[] chunks = new LevelChunk[] { mock(LevelChunk.class), mock(LevelChunk.class) };
        final MobCategory[] cats = new MobCategory[] { MobCategory.MONSTER, MobCategory.CREATURE };
        @SuppressWarnings("unchecked")
        final ArrayList<NaturalSpawner.SpawnProposal>[] proposals = new ArrayList[2];
        final byte[] deferred = new byte[2];

        NaturalSpawner.paper$collectSpawnProposalsReadOnly(
            level, null, new WorldBorder(), false, 0.0D, 0, 0.0D, false, List.of(),
            mock(StructureManager.class), mock(ChunkGenerator.class), 1234L,
            chunks, cats, new ca.spottedleaf.moonrise.common.list.ReferenceList[2],
            0, 2, proposals, deferred
        );

        assertEquals(1, deferred[0], "Slot 0 must defer cleanly to vanilla when SPI unregistered");
        assertEquals(1, deferred[1], "Slot 1 must defer cleanly to vanilla when SPI unregistered");
        assertNull(proposals[0]);
        assertNull(proposals[1]);
    }

    @Test
    void placementPreFilterAndFortressGuardMatchVanillaContracts() {
        NaturalSpawnerSpi.register(GoldLeafParallelSpawner.global());

        final LevelChunk chunk = mock(LevelChunk.class);
        when(chunk.getBlockState(4, 63, 4)).thenReturn(Blocks.STONE.defaultBlockState());
        when(chunk.getBlockState(4, 64, 4)).thenReturn(Blocks.AIR.defaultBlockState());
        when(chunk.getBlockState(4, 65, 4)).thenReturn(Blocks.AIR.defaultBlockState());
        when(chunk.getFluidState(4, 64, 4)).thenReturn(Blocks.AIR.defaultBlockState().getFluidState());
        when(chunk.getFluidState(4, 65, 4)).thenReturn(Blocks.AIR.defaultBlockState().getFluidState());

        final BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
        assertTrue(
            NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
                chunk, EntityTypes.ZOMBIE, new BlockPos(4, 64, 4), scratch, -64, 320
            ),
            "Solid stone below + two air blocks must pass ON_GROUND pre-filter"
        );

        // Bedrock below is not valid spawnable floor
        when(chunk.getBlockState(5, 63, 5)).thenReturn(Blocks.BEDROCK.defaultBlockState());
        assertFalse(
            NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
                chunk, EntityTypes.ZOMBIE, new BlockPos(5, 64, 5), scratch, -64, 320
            ),
            "Bedrock floor must fail ON_GROUND pre-filter"
        );

        // Fortress reference guard short-circuits when chunk has no structure references
        final Structure fortress = mock(Structure.class);
        when(chunk.getAllReferences()).thenReturn(Map.of());
        assertFalse(NaturalSpawner.goldleaf$chunkMayHaveFortress(chunk, fortress));
    }

    @Test
    void nearestPlayerEarlyRejectMatchesExactThresholdDecision() {
        final net.minecraft.server.level.ServerPlayer close = mock(net.minecraft.server.level.ServerPlayer.class);
        when(close.isSpectator()).thenReturn(false);
        when(close.distanceToSqr(10.5D, 64.0D, 10.5D)).thenReturn(400.0D);

        final net.minecraft.server.level.ServerPlayer closer = mock(net.minecraft.server.level.ServerPlayer.class);
        when(closer.isSpectator()).thenReturn(false);
        when(closer.distanceToSqr(10.5D, 64.0D, 10.5D)).thenReturn(100.0D);

        final net.minecraft.server.level.ServerPlayer far = mock(net.minecraft.server.level.ServerPlayer.class);
        when(far.isSpectator()).thenReturn(false);
        when(far.distanceToSqr(10.5D, 64.0D, 10.5D)).thenReturn(2500.0D);

        // With early-exit at 576.0, finding close (400.0 <= 576.0) immediately rejects without scanning remaining players
        final double rejected = NaturalSpawner.paper$findNearestNonSpectatorPlayerDistSqr(
            List.of(close, closer, far), null, 0, 0, 10, 64, 10, 10.5D, 10.5D, 576.0D
        );
        assertTrue(rejected <= 576.0D);

        // When all players are > 576.0, early-exit returns exact minimum matching legacy overload
        final double exact = NaturalSpawner.paper$findNearestNonSpectatorPlayerDistSqr(
            List.of(far), null, 0, 0, 10, 64, 10, 10.5D, 10.5D
        );
        final double withEarly = NaturalSpawner.paper$findNearestNonSpectatorPlayerDistSqr(
            List.of(far), null, 0, 0, 10, 64, 10, 10.5D, 10.5D, 576.0D
        );
        assertEquals(exact, withEarly);

        // O(1) player AABB bounds fast-path resolves interior (24..128b) and exterior (>128b) candidates
        when(far.getX()).thenReturn(0.0D);
        when(far.getY()).thenReturn(64.0D);
        when(far.getZ()).thenReturn(0.0D);
        final double[] bounds = new double[6];
        assertTrue(NaturalSpawner.paper$computeNonSpectatorPlayerBounds(List.of(far), bounds));
        final double interior = NaturalSpawner.paper$findNearestNonSpectatorPlayerDistSqr(
            List.of(far), null, 3, 0, 50, 64, 0, 50.5D, 0.5D, 576.0D, bounds, 128.0D * 128.0D
        );
        assertTrue(interior > 576.0D && interior <= 128.0D * 128.0D);
        final double exterior = NaturalSpawner.paper$findNearestNonSpectatorPlayerDistSqr(
            List.of(far), null, 12, 0, 200, 64, 0, 200.5D, 0.5D, 576.0D, bounds, 128.0D * 128.0D
        );
        assertTrue(exterior > 128.0D * 128.0D);
    }
}
