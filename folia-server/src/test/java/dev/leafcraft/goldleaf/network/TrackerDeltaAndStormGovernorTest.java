package dev.leafcraft.goldleaf.network;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying {@link TrackerEntityStormGovernor} priority tiers, pressure-gated
 * bypass below threshold, per-viewer {@code addPairing} spawn budgets, and smooth Tier-3
 * range clamping ({@code goldleaf-ADR-009}, {@code goldleaf-ADR-012}, {@code goldleaf-ADR-051}).
 *
 * @governedBy goldleaf-ADR-009, goldleaf-ADR-012, goldleaf-ADR-051, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
@org.bukkit.support.environment.VanillaFeature
class TrackerDeltaAndStormGovernorTest {

    private static Entity mockEntityInChunk(final Class<? extends Entity> type, final int cx, final int cz) {
        final Entity e = mock(type);
        when(e.chunkPosition()).thenReturn(new ChunkPos(cx, cz));
        return e;
    }

    @Test
    void transparentBelowStormThreshold() {
        final TrackerEntityStormGovernor gov = new TrackerEntityStormGovernor();
        final Entity[] entities = new Entity[128];
        for (int i = 0; i < entities.length; i++) {
            entities[i] = mockEntityInChunk(ItemEntity.class, 0, 0);
        }

        gov.beginTickWithConfig(1L, entities, entities.length, 256, 64, 16);

        assertFalse(gov.hasAnyStormChunk());
        assertFalse(gov.isStormActive(128));
        assertEquals(64, gov.effectiveTrackingRangeForTier(TrackerEntityStormGovernor.TIER_COSMETIC, 64, 128));
        for (int i = 0; i < 200; i++) {
            assertTrue(gov.tryConsumeSpawnBudget(1, TrackerEntityStormGovernor.TIER_COSMETIC, 1L));
        }
    }

    @Test
    void enforcesPriorityTiersSpawnBudgetAndRangeClampUnderEntityStorm() {
        final TrackerEntityStormGovernor gov = new TrackerEntityStormGovernor();
        final Entity[] entities = new Entity[300];
        for (int i = 0; i < entities.length; i++) {
            entities[i] = mockEntityInChunk(ItemEntity.class, 2, -3);
        }

        gov.beginTickWithConfig(10L, entities, entities.length, 256, 3, 16);

        assertTrue(gov.hasAnyStormChunk());
        assertEquals(300, gov.chunkNonPlayerCount(ChunkPos.pack(2, -3)));
        assertEquals(0, gov.chunkNonPlayerCount(ChunkPos.pack(9, 9)));

        // Priority tier classification
        assertEquals(TrackerEntityStormGovernor.TIER_PLAYER, gov.priorityTier(mock(ServerPlayer.class)));
        assertEquals(TrackerEntityStormGovernor.TIER_COMBAT, gov.priorityTier(mock(Projectile.class)));
        assertEquals(TrackerEntityStormGovernor.TIER_COMBAT, gov.priorityTier(mock(PrimedTnt.class)));
        assertEquals(TrackerEntityStormGovernor.TIER_MOB, gov.priorityTier(mock(Mob.class)));
        assertEquals(TrackerEntityStormGovernor.TIER_COSMETIC, gov.priorityTier(mock(ItemEntity.class)));
        assertEquals(TrackerEntityStormGovernor.TIER_COSMETIC, gov.priorityTier(mock(ExperienceOrb.class)));

        // Non-cosmetic tiers are never range-clamped or spawn-budget throttled
        assertEquals(64, gov.effectiveTrackingRangeForTier(TrackerEntityStormGovernor.TIER_PLAYER, 64, 5000));
        assertEquals(64, gov.effectiveTrackingRangeForTier(TrackerEntityStormGovernor.TIER_COMBAT, 64, 5000));
        assertEquals(64, gov.effectiveTrackingRangeForTier(TrackerEntityStormGovernor.TIER_MOB, 64, 5000));
        for (int i = 0; i < 10; i++) {
            assertTrue(gov.tryConsumeSpawnBudget(42, TrackerEntityStormGovernor.TIER_PLAYER, 10L));
            assertTrue(gov.tryConsumeSpawnBudget(42, TrackerEntityStormGovernor.TIER_COMBAT, 10L));
            assertTrue(gov.tryConsumeSpawnBudget(42, TrackerEntityStormGovernor.TIER_MOB, 10L));
        }

        // Tier-3 cosmetic entities consume per-viewer budget (3) and defer on 4th
        assertTrue(gov.tryConsumeSpawnBudget(42, TrackerEntityStormGovernor.TIER_COSMETIC, 10L));
        assertTrue(gov.tryConsumeSpawnBudget(42, TrackerEntityStormGovernor.TIER_COSMETIC, 10L));
        assertTrue(gov.tryConsumeSpawnBudget(42, TrackerEntityStormGovernor.TIER_COSMETIC, 10L));
        assertFalse(gov.tryConsumeSpawnBudget(42, TrackerEntityStormGovernor.TIER_COSMETIC, 10L));
        assertEquals(1L, gov.totalDeferredSpawns());

        // Different viewer has independent budget
        assertTrue(gov.tryConsumeSpawnBudget(99, TrackerEntityStormGovernor.TIER_COSMETIC, 10L));

        // Next tick resets viewer budgets
        assertTrue(gov.tryConsumeSpawnBudget(42, TrackerEntityStormGovernor.TIER_COSMETIC, 11L));

        // Smooth Tier-3 range clamp between 256 and 2048+
        final int midClamp = gov.effectiveTrackingRangeForTier(TrackerEntityStormGovernor.TIER_COSMETIC, 64, 1152);
        assertTrue(midClamp < 64 && midClamp > 16, "expected intermediate clamp, got " + midClamp);
        assertEquals(16, gov.effectiveTrackingRangeForTier(TrackerEntityStormGovernor.TIER_COSMETIC, 64, 2500));

        gov.reset();
        assertFalse(gov.hasAnyStormChunk());
    }

    @Test
    void dormantTrackerParkUnparksOnChunkUpdateAndContributesToStormCounts() {
        final ca.spottedleaf.moonrise.common.list.ReferenceList<Entity> trackerList =
            new ca.spottedleaf.moonrise.common.list.ReferenceList<>(new Entity[0]);
        final io.papermc.paper.threadedregions.RegionizedWorldData wd =
            mock(io.papermc.paper.threadedregions.RegionizedWorldData.class);
        wd.trackerEntities = trackerList;

        final ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk chunk =
            mock(ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk.class);
        when(chunk.goldleaf$getViewDistanceUpdateCount()).thenReturn(7L);

        final DormantTrackerPark park = new DormantTrackerPark();
        final long ck = ChunkPos.pack(1, 1);
        for (int i = 0; i < 300; i++) {
            final Entity item = mockEntityInChunk(ItemEntity.class, 1, 1);
            when(item.getId()).thenReturn(1000 + i);
            when(item.isRemoved()).thenReturn(false);
            trackerList.add(item);
            assertTrue(park.park(wd, item, ck, chunk, 7L));
        }

        assertEquals(0, trackerList.size());
        assertEquals(300, park.totalParkedCount());
        assertEquals(300, park.parkedCountInChunk(ck));

        // Storm governor sees parked density even when active trackerEntities is empty
        final TrackerEntityStormGovernor gov = new TrackerEntityStormGovernor();
        gov.beginTick(5L, trackerList.getRawDataUnchecked(), trackerList.size(), park);
        assertTrue(gov.hasAnyStormChunk());
        assertEquals(300, gov.chunkNonPlayerCount(ck));

        // Unchanged chunk stays parked in O(chunks)
        assertEquals(0, park.unparkDirtyChunks(wd));
        assertEquals(300, park.totalParkedCount());

        // Chunk update count advances -> all 300 unpark deterministically back to trackerEntities
        when(chunk.goldleaf$getViewDistanceUpdateCount()).thenReturn(8L);
        assertEquals(300, park.unparkDirtyChunks(wd));
        assertEquals(0, park.totalParkedCount());
        assertEquals(300, trackerList.size());
    }

    @Test
    void trackedChunkDeltaLogRecordsEnterLeaveOverflowsAndClearsWithoutLeaks() {
        final ca.spottedleaf.moonrise.common.misc.NearbyPlayers np =
            new ca.spottedleaf.moonrise.common.misc.NearbyPlayers(null);
        final ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk chunk =
            new ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk(ChunkPos.pack(0, 0), np);

        final ServerPlayer p1 = mock(ServerPlayer.class);
        final ServerPlayer p2 = mock(ServerPlayer.class);
        chunk.addPlayer(p1, ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        final long verifiedView = chunk.goldleaf$getViewDistanceUpdateCount();
        np.goldleaf$clearDirtyViewerDeltas();

        // Non-VIEW_DISTANCE mutation must NOT invalidate VIEW_DISTANCE update count or delta log
        chunk.addPlayer(p1, ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType.GENERAL_SMALL);
        assertEquals(verifiedView, chunk.goldleaf$getViewDistanceUpdateCount());
        assertFalse(chunk.goldleaf$canApplyDeltaFrom(verifiedView));

        // Single VIEW_DISTANCE enter + leave records exact delta anchored at verifiedView
        chunk.addPlayer(p2, ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        chunk.removePlayer(p1, ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        assertTrue(chunk.goldleaf$canApplyDeltaFrom(verifiedView));
        assertFalse(chunk.goldleaf$isDeltaOverflowed());
        assertEquals(2, chunk.goldleaf$getDeltaCount());
        assertEquals(p2, chunk.goldleaf$getDeltaPlayersRaw()[0]);
        assertEquals(ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk.GOLDLEAF_DELTA_ENTER, chunk.goldleaf$getDeltaOpsRaw()[0]);
        assertEquals(p1, chunk.goldleaf$getDeltaPlayersRaw()[1]);
        assertEquals(ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk.GOLDLEAF_DELTA_LEAVE, chunk.goldleaf$getDeltaOpsRaw()[1]);

        // Clearing releases all ServerPlayer references (S-002)
        np.goldleaf$clearDirtyViewerDeltas();
        assertEquals(0, chunk.goldleaf$getDeltaCount());
        assertEquals(null, chunk.goldleaf$getDeltaPlayersRaw()[0]);
        assertEquals(null, chunk.goldleaf$getDeltaPlayersRaw()[1]);

        // > 32 simultaneous enters overflow cleanly and force full-scan fallback
        final long baseBeforeBurst = chunk.goldleaf$getViewDistanceUpdateCount();
        for (int i = 0; i < ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk.GOLDLEAF_MAX_VIEWER_DELTAS + 2; i++) {
            chunk.addPlayer(mock(ServerPlayer.class), ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        }
        assertTrue(chunk.goldleaf$isDeltaOverflowed());
        assertFalse(chunk.goldleaf$canApplyDeltaFrom(baseBeforeBurst));
        assertEquals(0, chunk.goldleaf$getDeltaCount());
        np.goldleaf$clearDirtyViewerDeltas();
        assertFalse(chunk.goldleaf$isDeltaOverflowed());
    }
}
