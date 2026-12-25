package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.spigotmc.SpigotWorldConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Gate 1 tests for {@link LazyEntityHydrationPolicy}: tracking-range preservation under healthy
 * heap when {@code view-distance > simulation-distance}, heap-pressure deferral/refreeze fallback,
 * and outer-ring deferral beyond tracking range ({@code REQ-GL-PARITY-001}, {@code goldleaf-ADR-005}).
 */
final class LazyEntityHydrationPolicyTest {

    @Test
    @DisplayName("Pure policy keeps tracking-ring entities hydrated under healthy heap and defers under heap pressure or outside tracking range")
    void purePolicyContract() {
        // Feature disabled -> never defer
        assertFalse(LazyEntityHydrationPolicy.shouldDeferOuterRingEntityHydration(false, false, 0.90D, 0.70D));
        assertFalse(LazyEntityHydrationPolicy.shouldDeferOuterRingEntityHydration(false, true, 0.90D, 0.70D));

        // Inside tracking ring under healthy heap (< 0.70) -> stay hydrated (0% vanilla deviation)
        assertFalse(
            LazyEntityHydrationPolicy.shouldDeferOuterRingEntityHydration(true, true, 0.45D, 0.70D),
            "Outer-ring chunk inside tracking range must remain hydrated under healthy heap"
        );
        assertFalse(
            LazyEntityHydrationPolicy.shouldDeferOuterRingEntityHydration(true, true, 0.699D, 0.70D),
            "Just below heap pressure threshold must remain hydrated inside tracking ring"
        );

        // Inside tracking ring under heap pressure (>= 0.70) -> defer/refreeze engages to protect heap
        assertTrue(
            LazyEntityHydrationPolicy.shouldDeferOuterRingEntityHydration(true, true, 0.70D, 0.70D),
            "Heap occupancy at pressure threshold must allow tracking-ring deferral/refreeze"
        );
        assertTrue(
            LazyEntityHydrationPolicy.shouldDeferOuterRingEntityHydration(true, true, 0.88D, 0.70D),
            "High heap occupancy must allow tracking-ring deferral/refreeze"
        );

        // Outside tracking ring -> defer/refreeze allowed even under healthy heap
        assertTrue(
            LazyEntityHydrationPolicy.shouldDeferOuterRingEntityHydration(true, false, 0.20D, 0.70D),
            "Chunks strictly outside tracking range can defer/refreeze safely even on healthy heap"
        );
    }

    @Test
    @DisplayName("Tracking range chunk radius rounds up max Spigot tracking range and caps to server view distance")
    void trackingRangeChunkRadiusComputation() {
        // Default Spigot ranges (player=48, monster=48, animal=48, misc=32, display=128, other=64) -> 128b = 8 chunks
        assertEquals(
            8,
            LazyEntityHydrationPolicy.computeMaxTrackingRangeChunks(48, 48, 48, 32, 128, 64, 16)
        );
        // Non-multiple of 16 rounds up (50 blocks -> 4 chunks)
        assertEquals(
            4,
            LazyEntityHydrationPolicy.computeMaxTrackingRangeChunks(48, 48, 48, 32, 50, 48, 12)
        );
        // Capped to serverViewDistance when view-distance < max tracking chunks
        assertEquals(
            6,
            LazyEntityHydrationPolicy.computeMaxTrackingRangeChunks(48, 48, 48, 32, 128, 64, 6)
        );
        // Zero/negative ranges yield 0
        assertEquals(
            0,
            LazyEntityHydrationPolicy.computeMaxTrackingRangeChunks(0, 0, 0, 0, 0, 0, 10)
        );
    }

    @Test
    @DisplayName("Live ServerLevel lookup distinguishes chunks inside vs outside player tracking range when vd > sim")
    void liveNearbyPlayersTrackingRangeCheck() {
        final ServerPlayer player = mock(ServerPlayer.class);
        when(player.chunkPosition()).thenReturn(new ChunkPos(0, 0));

        final ReferenceList<ServerPlayer> viewers = new ReferenceList<>(new ServerPlayer[0]);
        viewers.add(player);

        final NearbyPlayers nearbyPlayers = mock(NearbyPlayers.class);
        when(nearbyPlayers.getPlayersByChunk(7, 0, NearbyPlayers.NearbyMapType.VIEW_DISTANCE)).thenReturn(viewers);
        when(nearbyPlayers.getPlayersByChunk(11, 0, NearbyPlayers.NearbyMapType.VIEW_DISTANCE)).thenReturn(viewers);

        final RegionizedWorldData worldData = mock(RegionizedWorldData.class);
        when(worldData.getNearbyPlayers()).thenReturn(nearbyPlayers);

        final ChunkMap chunkMap = mock(ChunkMap.class);
        chunkMap.serverViewDistance = 16;
        final ServerChunkCache chunkSource = mock(ServerChunkCache.class);
        setField(ServerChunkCache.class, chunkSource, "chunkMap", chunkMap);

        final SpigotWorldConfig spigotConfig = mock(SpigotWorldConfig.class);
        spigotConfig.playerTrackingRange = 48;
        spigotConfig.monsterTrackingRange = 48;
        spigotConfig.animalTrackingRange = 48;
        spigotConfig.miscTrackingRange = 32;
        spigotConfig.displayTrackingRange = 128; // 8 chunks
        spigotConfig.otherTrackingRange = 64;

        final ServerLevel world = mock(ServerLevel.class);
        setField(net.minecraft.world.level.Level.class, world, "spigotConfig", spigotConfig);
        when(world.getCurrentWorldData()).thenReturn(worldData);
        when(world.getChunkSource()).thenReturn(chunkSource);

        assertEquals(8, LazyEntityHydrationPolicy.maxTrackingRangeChunks(world));
        assertTrue(
            LazyEntityHydrationPolicy.isWithinAnyPlayerTrackingRange(world, 7, 0, 8),
            "Chunk at distance 7 (sim=6, tracking=8, vd=16) must be inside tracking range"
        );
        assertFalse(
            LazyEntityHydrationPolicy.isWithinAnyPlayerTrackingRange(world, 11, 0, 8),
            "Chunk at distance 11 (> tracking=8, vd=16) must be outside tracking range"
        );

        // Under healthy heap (threshold 0.95), chunk (7, 0) stays hydrated and is not refrozen,
        // while chunk (11, 0) outside tracking range defers/refreezes normally.
        final GoldLeafConfig.Storage healthyStorage = new GoldLeafConfig.Storage();
        healthyStorage.lazyEntityHydration = true;
        healthyStorage.lazyEntityRefreeze = true;
        healthyStorage.lcaCompactHeapPressureRatio = 0.95D;
        if (LazyEntityHydrationPolicy.currentHeapOccupancy() < 0.95D) {
            assertFalse(LazyEntityHydrationPolicy.shouldDeferHydration(world, 7, 0, healthyStorage));
            assertFalse(LazyEntityHydrationPolicy.shouldRefreezeEntities(world, 7, 0, healthyStorage));
        }
        assertTrue(LazyEntityHydrationPolicy.shouldDeferHydration(world, 11, 0, healthyStorage));
        assertTrue(LazyEntityHydrationPolicy.shouldRefreezeEntities(world, 11, 0, healthyStorage));
    }

    private static void setField(final Class<?> owner, final Object target, final String name, final Object value) {
        try {
            final java.lang.reflect.Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError("Failed to set test fixture field " + owner.getSimpleName() + "#" + name, e);
        }
    }
}
