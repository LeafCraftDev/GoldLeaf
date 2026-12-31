package dev.leafcraft.goldleaf.compat;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.VineBlock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit regression test verifying {@link VineBlock#isAcceptableNeighbour} uses non-blocking
 * {@link Level#getBlockStateIfLoaded} on live {@link Level} instances instead of triggering a
 * tick-thread synchronous chunk load ({@code S-005}).
 */
final class VineNeighbourChunkLoadTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void unloadedNeighbourOnLevelReturnsFalseWithoutSyncGetBlockState() {
        final Level level = mock(Level.class);
        final BlockPos pos = new BlockPos(16, 64, -1);
        when(level.getBlockStateIfLoaded(pos)).thenReturn(null);

        assertFalse(VineBlock.isAcceptableNeighbour(level, pos, Direction.NORTH));
        verify(level).getBlockStateIfLoaded(pos);
        verify(level, never()).getBlockState(pos);
    }

    @Test
    void loadedSolidNeighbourOnLevelReturnsTrueWithoutSyncGetBlockState() {
        final Level level = mock(Level.class);
        final BlockPos pos = new BlockPos(16, 64, -1);
        when(level.getBlockStateIfLoaded(pos)).thenReturn(Blocks.STONE.defaultBlockState());

        assertTrue(VineBlock.isAcceptableNeighbour(level, pos, Direction.NORTH));
        verify(level).getBlockStateIfLoaded(pos);
        verify(level, never()).getBlockState(pos);
    }

    @Test
    void nonLevelBlockGetterFallsBackToGetBlockState() {
        final BlockGetter getter = mock(BlockGetter.class);
        final BlockPos solidPos = new BlockPos(4, 64, 4);
        final BlockPos airPos = new BlockPos(5, 64, 4);
        when(getter.getBlockState(solidPos)).thenReturn(Blocks.STONE.defaultBlockState());
        when(getter.getBlockState(airPos)).thenReturn(Blocks.AIR.defaultBlockState());

        assertTrue(VineBlock.isAcceptableNeighbour(getter, solidPos, Direction.NORTH));
        assertFalse(VineBlock.isAcceptableNeighbour(getter, airPos, Direction.NORTH));
        verify(getter).getBlockState(solidPos);
        verify(getter).getBlockState(airPos);
    }
}
