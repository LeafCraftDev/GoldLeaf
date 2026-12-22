package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.util.stream.TicketSet;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.waypoints.Waypoint;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Gate 1 parity and resource-lifecycle tests for round-2 profiler-driven single-thread
 * optimizations ({@code goldleaf-ADR-061}, {@code REQ-GL-SCHED-008}, {@code S-002}):
 * {@link NearbyPlayers.TrackedChunk} owner detachment, zero-allocation azimuth math and
 * {@link WaypointTransmitter.Connection#isBrokenFast}, {@link TicketSet} expire-count tracking,
 * and {@link net.minecraft.world.level.chunk.LevelChunk#paper$isBlockTicking}.
 *
 * @governedBy goldleaf-ADR-061, goldleaf-ADR-013
 * @trace REQ-GL-SCHED-008, REQ-GL-PARITY-001, S-002
 */
class SingleThreadHotPathRound2Test {

    @Test
    void trackedChunkDetachesOwnerSoStaleReferencesCannotPinDeadNearbyPlayers() throws Exception {
        final ServerLevel level = mock(ServerLevel.class);
        final NearbyPlayers owner = new NearbyPlayers(level);
        final long key = 42L;
        final NearbyPlayers.TrackedChunk chunk = new NearbyPlayers.TrackedChunk(key, owner);

        final ServerPlayer player = mock(ServerPlayer.class);
        chunk.addPlayer(player, NearbyPlayers.NearbyMapType.SPAWN_RANGE);
        assertTrue(chunk.goldleaf$isCurrentFor(owner, key));

        final Field ownerField = NearbyPlayers.TrackedChunk.class.getDeclaredField("nearbyPlayers");
        ownerField.setAccessible(true);
        assertNotNull(ownerField.get(chunk));

        chunk.removePlayer(player, NearbyPlayers.NearbyMapType.SPAWN_RANGE);
        assertTrue(chunk.isEmpty());
        final Method detach = NearbyPlayers.TrackedChunk.class.getDeclaredMethod("goldleaf$detachOwner");
        detach.setAccessible(true);
        detach.invoke(chunk);

        assertNull(ownerField.get(chunk), "Detached TrackedChunk must release strong back-reference to NearbyPlayers (S-002)");
        assertFalse(chunk.goldleaf$isCurrentFor(owner, key));
        assertFalse(chunk.goldleaf$isCurrentFor(null, key));
    }

    @Test
    void nearbyPlayersDetachAllForRetirementClearsMapsAndLazyDeltaArraysStayNullForNonViewChunks() throws Exception {
        final ServerLevel level = mock(ServerLevel.class);
        final NearbyPlayers np = new NearbyPlayers(level);
        final ServerPlayer player = mock(ServerPlayer.class);
        final long key = 99L;
        final NearbyPlayers.TrackedChunk chunk = new NearbyPlayers.TrackedChunk(key, np);

        final Field deltaPlayersField = NearbyPlayers.TrackedChunk.class.getDeclaredField("goldleaf$deltaPlayers");
        deltaPlayersField.setAccessible(true);
        final Field deltaOpsField = NearbyPlayers.TrackedChunk.class.getDeclaredField("goldleaf$deltaOps");
        deltaOpsField.setAccessible(true);
        final Field ownerField = NearbyPlayers.TrackedChunk.class.getDeclaredField("nearbyPlayers");
        ownerField.setAccessible(true);

        // Non-VIEW_DISTANCE chunks must not allocate delta arrays eagerly
        chunk.addPlayer(player, NearbyPlayers.NearbyMapType.GENERAL);
        assertNull(deltaPlayersField.get(chunk));
        assertNull(deltaOpsField.get(chunk));
        assertEquals(0, chunk.goldleaf$getDeltaPlayersRaw().length);
        assertEquals(0, chunk.goldleaf$getDeltaOpsRaw().length);

        // VIEW_DISTANCE delta allocates lazily
        chunk.addPlayer(player, NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        assertNotNull(deltaPlayersField.get(chunk));
        assertNotNull(deltaOpsField.get(chunk));

        // Put into np.byChunk via reflection and verify goldleaf$detachAllForRetirement detaches everything cleanly (S-002)
        final Field byChunkField = NearbyPlayers.class.getDeclaredField("byChunk");
        byChunkField.setAccessible(true);
        @SuppressWarnings("unchecked")
        final it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap<NearbyPlayers.TrackedChunk> byChunk =
            (it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap<NearbyPlayers.TrackedChunk>) byChunkField.get(np);
        byChunk.put(key, chunk);

        np.goldleaf$detachAllForRetirement(true);
        assertTrue(byChunk.isEmpty());
        assertNull(ownerField.get(chunk), "Retirement detach must clear TrackedChunk.nearbyPlayers");
        assertNull(deltaPlayersField.get(chunk), "Retirement detach must clear lazy deltaPlayers");
        assertNull(deltaOpsField.get(chunk), "Retirement detach must clear lazy deltaOps");
        assertFalse(chunk.goldleaf$isCurrentFor(np, key));
    }

    @Test
    void zeroAllocAzimuthAngleAndIsReallyFarMatchVanillaExactly() {
        final double[][] pairs = {
            {0.0, 0.0, 400.0, 0.0},
            {0.0, 0.0, -400.0, 0.0},
            {0.0, 0.0, 0.0, 400.0},
            {0.0, 0.0, 0.0, -400.0},
            {123.45, -67.89, 512.3, 444.1},
            {-999.5, 250.25, -100.0, -800.75},
            {10000.0, -5000.0, -10000.0, 5000.0},
            {12.0, 34.0, 12.0, 34.0}
        };

        for (final double[] p : pairs) {
            final Vec3 src = new Vec3(p[0], 64.0, p[1]);
            final Vec3 dst = new Vec3(p[2], 70.0, p[3]);
            final Vec3 rotated = dst.subtract(src).rotateClockwise90();
            final float vanillaAngle = (float) Mth.atan2(rotated.z(), rotated.x());
            final float fastAngle = (float) Mth.atan2(p[2] - p[0], p[1] - p[3]);
            assertEquals(vanillaAngle, fastAngle, 0.0F, "Azimuth angle must match vanilla bit-for-bit");
        }

        final ServerPlayer src = mock(ServerPlayer.class);
        final ServerPlayer dst = mock(ServerPlayer.class);
        when(src.distanceToSqr(dst)).thenReturn(331.9D * 331.9D);
        assertFalse(WaypointTransmitter.isReallyFar(src, dst));
        when(src.distanceToSqr(dst)).thenReturn(332.0D * 332.0D);
        assertFalse(WaypointTransmitter.isReallyFar(src, dst));
        when(src.distanceToSqr(dst)).thenReturn(332.01D * 332.01D);
        assertTrue(WaypointTransmitter.isReallyFar(src, dst));
    }

    @Test
    void blockConnectionIsBrokenFastSkipsBukkitVisibilityWhenPrevalidatedAndEnforcesFallback() {
        final ServerPlayer src = mock(ServerPlayer.class);
        final ServerPlayer dst = mock(ServerPlayer.class);
        final CraftPlayer srcBukkit = mock(CraftPlayer.class);
        final CraftPlayer dstBukkit = mock(CraftPlayer.class);
        when(src.blockPosition()).thenReturn(new BlockPos(10, 64, 10));
        when(src.getUUID()).thenReturn(UUID.randomUUID());
        when(src.getBukkitEntity()).thenReturn(srcBukkit);
        when(dst.getBukkitEntity()).thenReturn(dstBukkit);
        when(dstBukkit.canSee(srcBukkit)).thenReturn(false);

        final WaypointTransmitter.EntityBlockConnection conn =
            new WaypointTransmitter.EntityBlockConnection(src, new Waypoint.Icon(), dst);

        // Prevalidated fast path skips Bukkit canSee and only checks Manhattan move > 1
        assertFalse(conn.isBrokenFast(60_000_000.0D, 60_000_000.0D, true));
        verify(dst, never()).getBukkitEntity();

        // Moving 2 blocks still breaks connection even on fast path
        when(src.blockPosition()).thenReturn(new BlockPos(12, 64, 10));
        assertTrue(conn.isBrokenFast(60_000_000.0D, 60_000_000.0D, true));

        // Unvalidated fallback respects Bukkit canSee == false
        when(src.blockPosition()).thenReturn(new BlockPos(10, 64, 10));
        assertTrue(conn.isBrokenFast(60_000_000.0D, 60_000_000.0D, false));
    }

    @Test
    void ticketSetTracksDirectExpireCountsAccurately() {
        final TicketSet set = new TicketSet(4);
        assertEquals(0, set.goldleaf$getExpireCount());
        assertEquals(1, set.goldleaf$incExpireCount());
        assertEquals(2, set.goldleaf$incExpireCount());
        assertEquals(1, set.goldleaf$decExpireCount(1));
        assertEquals(0, set.goldleaf$decExpireCount(1));
        assertEquals(0, set.goldleaf$decExpireCount(5), "Expire count must floor cleanly at 0");
    }

    @Test
    void levelChunkBlockTickingFlagFollowsHolderStatusAndFallsBackWithoutHolder() {
        final net.minecraft.world.level.chunk.LevelChunk chunk =
            mock(net.minecraft.world.level.chunk.LevelChunk.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        final NewChunkHolder holder = mock(NewChunkHolder.class);

        when(holder.getChunkStatus()).thenReturn(FullChunkStatus.FULL);
        chunk.moonrise$setChunkHolder(holder);
        assertFalse(chunk.paper$isBlockTicking());

        chunk.paper$setBlockTicking(true);
        assertTrue(chunk.paper$isBlockTicking());

        chunk.paper$setBlockTicking(false);
        assertFalse(chunk.paper$isBlockTicking());

        // Without holder, falls back to getFullStatus()
        chunk.moonrise$setChunkHolder(null);
        when(chunk.getFullStatus()).thenReturn(FullChunkStatus.ENTITY_TICKING);
        assertTrue(chunk.paper$isBlockTicking());
        when(chunk.getFullStatus()).thenReturn(FullChunkStatus.FULL);
        assertFalse(chunk.paper$isBlockTicking());
    }
}
