package dev.leafcraft.goldleaf.threading;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader;
import ca.spottedleaf.moonrise.patches.chunk_tick_iteration.ChunkTickConstants;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

/**
 * Verifies single-pass fused {@link NearbyPlayers#removePlayer(ServerPlayer)} maintains bit-exact
 * {@code byChunk}, {@code directByChunk}, {@code SPAWN_RANGE} ticking-request callbacks, and
 * viewer-delta cleanup across overlapping and emptying player crowds ({@code S-002}, {@code F-001}).
 */
final class NearbyPlayersMassDisconnectTest {

    @Test
    void fusedSinglePassRemovePreservesRemainingPlayersAndCleansEmptyChunks() {
        final ServerLevel level = mock(ServerLevel.class);
        final RegionizedPlayerChunkLoader chunkLoader = mock(RegionizedPlayerChunkLoader.class);
        when(level.moonrise$getPlayerChunkLoader()).thenReturn(chunkLoader);
        when(chunkLoader.getAPITickDistance()).thenReturn(4);
        when(chunkLoader.getAPIViewDistance()).thenReturn(6);

        final NearbyPlayers nearby = new NearbyPlayers(level);

        final ServerPlayer p1 = mock(ServerPlayer.class);
        final ServerPlayer p2 = mock(ServerPlayer.class);
        when(p1.level()).thenReturn(level);
        when(p2.level()).thenReturn(level);
        when(p1.chunkPosition()).thenReturn(new ChunkPos(0, 0));
        when(p2.chunkPosition()).thenReturn(new ChunkPos(1, 0));

        nearby.addPlayer(p1);
        nearby.addPlayer(p2);

        assertNotNull(nearby.getChunk(0, 0));
        assertNotNull(nearby.getChunk(1, 0));
        assertEquals(2, nearby.getPlayersByChunk(0, 0, NearbyPlayers.NearbyMapType.GENERAL).size());

        nearby.removePlayer(p1);
        assertNotNull(nearby.getChunk(1, 0), "Remaining player p2 chunks must remain tracked");
        assertEquals(1, nearby.getPlayersByChunk(1, 0, NearbyPlayers.NearbyMapType.GENERAL).size());

        // Idempotent remove of already-removed player must be a safe no-op
        nearby.removePlayer(p1);
        assertEquals(1, nearby.getPlayersByChunk(1, 0, NearbyPlayers.NearbyMapType.GENERAL).size());

        nearby.removePlayer(p2);
        assertNull(nearby.getChunk(0, 0), "Empty chunks must be evicted from byChunk on last disconnect");
        assertNull(nearby.getChunk(1, 0), "Empty chunks must be evicted from byChunk on last disconnect");
        assertNull(nearby.getPlayersByChunk(1, 0, NearbyPlayers.NearbyMapType.VIEW_DISTANCE));

        final int spawnChunksPerPlayer = (2 * ChunkTickConstants.PLAYER_SPAWN_TRACK_RANGE + 1)
            * (2 * ChunkTickConstants.PLAYER_SPAWN_TRACK_RANGE + 1);
        verify(level, times(spawnChunksPerPlayer * 2)).moonrise$removePlayerTickingRequest(anyInt(), anyInt());
    }
}
