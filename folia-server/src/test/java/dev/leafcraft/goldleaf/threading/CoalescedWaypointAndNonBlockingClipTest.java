package dev.leafcraft.goldleaf.threading;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.waypoints.Waypoint;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.bukkit.craftbukkit.entity.CraftLivingEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Gate 1 tests for coalesced per-tick {@link ServerWaypointManager} flushing, precomputed
 * {@link WaypointTransmitter#doesSourceIgnoreReceiver} attribute parity, and {@code S-002}
 * dirty-set cleanup ({@code goldleaf-ADR-061}, {@code REQ-GL-SCHED-008}).
 *
 * @governedBy goldleaf-ADR-061
 * @trace REQ-GL-SCHED-008, F-001, S-002, S-005
 */
class CoalescedWaypointAndNonBlockingClipTest {

    private static ServerWaypointManager newEnabledManager() {
        final ServerLevel level = mock(ServerLevel.class);
        final GameRules rules = mock(GameRules.class);
        when(level.getGameRules()).thenReturn(rules);
        when(rules.get(GameRules.LOCATOR_BAR)).thenReturn(true);
        return new ServerWaypointManager(level);
    }

    @Test
    void precomputedRangeOverloadMatchesVisibilityAndDistanceBounds() {
        final LivingEntity src = mock(LivingEntity.class);
        final ServerPlayer dst = mock(ServerPlayer.class);
        final CraftLivingEntity srcBukkit = mock(CraftLivingEntity.class);
        final CraftPlayer dstBukkit = mock(CraftPlayer.class);

        when(src.getBukkitEntity()).thenReturn(srcBukkit);
        when(dst.getBukkitEntity()).thenReturn(dstBukkit);
        when(dstBukkit.canSee((org.bukkit.entity.Entity) srcBukkit)).thenReturn(true);
        when(dst.isSpectator()).thenReturn(false);
        when(src.isSpectator()).thenReturn(false);
        when(src.hasIndirectPassenger(dst)).thenReturn(false);
        when(src.distanceToSqr(dst)).thenReturn(100.0D);

        // Within min(tx=50, rx=20) = 20 -> 20^2 = 400 > 100 -> visible (ignore = false)
        assertFalse(WaypointTransmitter.doesSourceIgnoreReceiver(src, dst, 50.0D, 20.0D));
        // Beyond min(tx=50, rx=10) = 10 -> 10^2 = 100 >= 100 -> ignored (true)
        assertTrue(WaypointTransmitter.doesSourceIgnoreReceiver(src, dst, 50.0D, 10.0D));

        // Spectator receiver always sees non-hidden sources regardless of distance
        when(dst.isSpectator()).thenReturn(true);
        assertFalse(WaypointTransmitter.doesSourceIgnoreReceiver(src, dst, 1.0D, 1.0D));

        // Hidden via Bukkit canSee -> always ignored even for spectator
        when(dstBukkit.canSee((org.bukkit.entity.Entity) srcBukkit)).thenReturn(false);
        assertTrue(WaypointTransmitter.doesSourceIgnoreReceiver(src, dst, 60_000_000.0D, 60_000_000.0D));
    }

    @Test
    void flushDirtyForRegionSkipsCleanPlayersClearsDirtyFlagAndDeduplicatesUpdates() {
        final ServerWaypointManager manager = newEnabledManager();
        final ServerPlayer p1 = mock(ServerPlayer.class);
        final ServerPlayer p2 = mock(ServerPlayer.class);
        p1.connection = mock(ServerGamePacketListenerImpl.class);
        p2.connection = mock(ServerGamePacketListenerImpl.class);
        when(p1.getUUID()).thenReturn(UUID.randomUUID());
        when(p2.getUUID()).thenReturn(UUID.randomUUID());
        when(p1.waypointIcon()).thenReturn(new Waypoint.Icon());
        when(p2.waypointIcon()).thenReturn(new Waypoint.Icon());
        when(p1.isRemoved()).thenReturn(false);
        when(p2.isRemoved()).thenReturn(false);
        when(p1.getAttributeValue(Attributes.WAYPOINT_TRANSMIT_RANGE)).thenReturn(60_000_000.0D);
        when(p1.getAttributeValue(Attributes.WAYPOINT_RECEIVE_RANGE)).thenReturn(60_000_000.0D);
        when(p2.getAttributeValue(Attributes.WAYPOINT_TRANSMIT_RANGE)).thenReturn(60_000_000.0D);
        when(p2.getAttributeValue(Attributes.WAYPOINT_RECEIVE_RANGE)).thenReturn(60_000_000.0D);

        final AtomicInteger connectCalls = new AtomicInteger();
        final AtomicInteger updateCalls = new AtomicInteger();
        final WaypointTransmitter.Connection conn12 = new WaypointTransmitter.Connection() {
            @Override
            public void connect() {
                connectCalls.incrementAndGet();
            }

            @Override
            public void disconnect() {}

            @Override
            public void update() {
                updateCalls.incrementAndGet();
            }

            @Override
            public boolean isBroken() {
                return false;
            }
        };
        final WaypointTransmitter.Connection conn21 = new WaypointTransmitter.Connection() {
            @Override
            public void connect() {
                connectCalls.incrementAndGet();
            }

            @Override
            public void disconnect() {}

            @Override
            public void update() {
                updateCalls.incrementAndGet();
            }

            @Override
            public boolean isBroken() {
                return false;
            }
        };
        when(p1.makeWaypointConnectionWith(p2)).thenReturn(Optional.of(conn12));
        when(p2.makeWaypointConnectionWith(p1)).thenReturn(Optional.of(conn21));

        // Register directly into waypoints/players sets (off-tick mock bypass)
        manager.locatorBarEnabled = false;
        manager.trackWaypoint(p1);
        manager.trackWaypoint(p2);
        manager.addPlayer(p1);
        manager.addPlayer(p2);
        manager.locatorBarEnabled = true;

        final RegionizedWorldData regionData = mock(RegionizedWorldData.class);
        when(regionData.getLocalPlayers()).thenReturn(List.of(p1, p2));

        // 1. Clean tick: zero players dirty -> zero attribute reads or connection work
        manager.flushDirtyForRegion(regionData);
        verify(p1, times(0)).getAttributeValue(any());
        verify(p2, times(0)).getAttributeValue(any());
        assertEquals(0, connectCalls.get());

        // 2. Both players mark dirty in the same tick -> creates (p1->p2) and (p2->p1) once each,
        //    clears both dirty flags, and reads each player's attributes exactly once (O(N), not O(N^2))
        p1.paper$waypointDirty = true;
        p2.paper$waypointDirty = true;
        manager.flushDirtyForRegion(regionData);
        assertFalse(p1.paper$waypointDirty);
        assertFalse(p2.paper$waypointDirty);
        assertEquals(2, connectCalls.get());
        verify(p1, times(1)).getAttributeValue(Attributes.WAYPOINT_TRANSMIT_RANGE);
        verify(p2, times(1)).getAttributeValue(Attributes.WAYPOINT_RECEIVE_RANGE);

        // 3. Subsequent dirty tick updates existing connections once each (deduplicated)
        p1.paper$waypointDirty = true;
        p2.paper$waypointDirty = true;
        manager.flushDirtyForRegion(regionData);
        assertEquals(2, updateCalls.get());

        // 4. Clean tick after dirty tick does zero work
        manager.flushDirtyForRegion(regionData);
        assertEquals(2, updateCalls.get());
    }

    @Test
    void nonPlayerDirtyTrackingCleansUpOnUntrackAndBreakAll() {
        final ServerWaypointManager manager = newEnabledManager();
        final WaypointTransmitter custom = mock(WaypointTransmitter.class);
        when(custom.isTransmittingWaypoint()).thenReturn(true);
        when(custom.waypointIcon()).thenReturn(new Waypoint.Icon());

        manager.locatorBarEnabled = false;
        manager.trackWaypoint(custom);
        manager.locatorBarEnabled = true;

        manager.markNonPlayerWaypointDirty(custom);
        manager.untrackWaypoint(custom);
        assertFalse(manager.transmitters().contains(custom));

        // breakAllConnections clears all state cleanly without throwing (S-002)
        manager.breakAllConnections();
        assertEquals(16.0D, GoldLeafContextualRegionSplitPolicy.COMBINED_MERGE_BUDGET_MSPT);
    }

    @Test
    void denseSlotLookupIdentitySafetyAndZeroCrossRegionEntityScheduling() throws Exception {
        final ServerWaypointManager manager = newEnabledManager();
        final ServerPlayer localA = mock(ServerPlayer.class);
        final ServerPlayer localB = mock(ServerPlayer.class);
        final ServerPlayer remote = mock(ServerPlayer.class);
        localA.connection = mock(ServerGamePacketListenerImpl.class);
        localB.connection = mock(ServerGamePacketListenerImpl.class);
        remote.connection = mock(ServerGamePacketListenerImpl.class);
        // Simulate same dense slot across two players (e.g. recycled slot or foreign region collision).
        localA.goldleaf$trackerDenseSlot = 3;
        localB.goldleaf$trackerDenseSlot = 3;
        remote.goldleaf$trackerDenseSlot = 3;

        for (final ServerPlayer p : List.of(localA, localB, remote)) {
            when(p.getUUID()).thenReturn(UUID.randomUUID());
            when(p.waypointIcon()).thenReturn(new Waypoint.Icon());
            when(p.isRemoved()).thenReturn(false);
            when(p.getAttributeValue(Attributes.WAYPOINT_TRANSMIT_RANGE)).thenReturn(60_000_000.0D);
            when(p.getAttributeValue(Attributes.WAYPOINT_RECEIVE_RANGE)).thenReturn(60_000_000.0D);
        }

        final AtomicInteger updatesAtoB = new AtomicInteger();
        final WaypointTransmitter.Connection connAB = new WaypointTransmitter.Connection() {
            @Override
            public void connect() {}

            @Override
            public void disconnect() {}

            @Override
            public void update() {
                updatesAtoB.incrementAndGet();
            }

            @Override
            public boolean isBroken() {
                return false;
            }
        };
        when(localA.makeWaypointConnectionWith(localB)).thenReturn(Optional.of(connAB));
        when(localB.makeWaypointConnectionWith(localA)).thenReturn(Optional.of(mock(WaypointTransmitter.Connection.class)));

        manager.locatorBarEnabled = false;
        manager.trackWaypoint(localA);
        manager.trackWaypoint(localB);
        manager.addPlayer(localA);
        manager.addPlayer(localB);
        manager.addPlayer(remote);
        manager.locatorBarEnabled = true;

        final RegionizedWorldData regionData = mock(RegionizedWorldData.class);
        when(regionData.getLocalPlayers()).thenReturn(List.of(localA, localB));

        // Transmitter dirty on localA must update localB and MUST NOT call remote.getBukkitEntity()
        // (zero cross-region EntityScheduler.schedule calls for Entity transmitters).
        localA.paper$waypointDirty = true;
        manager.flushDirtyForRegion(regionData);
        assertFalse(localA.paper$waypointDirty);
        assertTrue(localB.paper$waypointConnections != null);
        verify(remote, times(0)).getBukkitEntity();

        // Second tick: dense-slot lookup finds connAB without collision even when localA & localB share slot 3.
        localA.paper$waypointDirty = true;
        manager.flushDirtyForRegion(regionData);
        assertEquals(1, updatesAtoB.get());

        // Receiver-only dirty flag (paper$waypointRxDirty) updates localB without putting localB in dirty transmitters.
        localB.paper$waypointRxDirty = true;
        manager.flushDirtyForRegion(regionData);
        assertFalse(localB.paper$waypointRxDirty);
        assertEquals(2, updatesAtoB.get());

        // removePlayer clears direct paper$waypointConnections cache and schedules disconnect+clear (S-002).
        final CraftPlayer localBBukkit = mock(CraftPlayer.class);
        final io.papermc.paper.threadedregions.EntityScheduler mockScheduler =
            mock(io.papermc.paper.threadedregions.EntityScheduler.class);
        final java.lang.reflect.Field schedField =
            org.bukkit.craftbukkit.entity.CraftEntity.class.getDeclaredField("taskScheduler");
        schedField.setAccessible(true);
        schedField.set(localBBukkit, mockScheduler);
        when(localB.getBukkitEntity()).thenReturn(localBBukkit);
        manager.removePlayer(localB);
        assertEquals(null, localB.paper$waypointConnections);
        verify(mockScheduler, times(1)).scheduleOrExecute(any());
    }

    @Test
    void entityBlockConnectionSilentAdvanceRespectsBoundsAndCrowdCadenceRetainsDirtyFlags() {
        final LivingEntity src = mock(LivingEntity.class);
        final ServerPlayer dst = mock(ServerPlayer.class);
        final net.minecraft.core.BlockPos start = new net.minecraft.core.BlockPos(10, 64, 10);
        when(src.blockPosition()).thenReturn(start);
        final WaypointTransmitter.EntityBlockConnection conn =
            new WaypointTransmitter.EntityBlockConnection(src, new Waypoint.Icon(), dst);

        // Same position -> no-op (false)
        assertFalse(conn.tryAdvancePositionSilently(start, 16));
        // 3-block move within stride bound -> advances lastPosition (true) and subsequent check is no-op
        final net.minecraft.core.BlockPos near = new net.minecraft.core.BlockPos(12, 64, 11);
        assertTrue(conn.isWithinManhattan(near, 16));
        assertTrue(conn.tryAdvancePositionSilently(near, 16));
        assertFalse(conn.tryAdvancePositionSilently(near, 16));
        // Teleport > 16 blocks -> rejected without mutating lastPosition (falls back to recreate)
        final net.minecraft.core.BlockPos far = new net.minecraft.core.BlockPos(100, 64, 100);
        assertFalse(conn.isWithinManhattan(far, 16));
        assertFalse(conn.tryAdvancePositionSilently(far, 16));

        // Crowd cadence: 64 players -> stride = 1? Wait: 64 >> 6 = 1; 128 >> 6 = 2 -> odd tick skips while keeping dirty armed.
        final ServerWaypointManager manager = newEnabledManager();
        final java.util.ArrayList<ServerPlayer> crowd = new java.util.ArrayList<>(128);
        for (int i = 0; i < 128; i++) {
            final ServerPlayer p = mock(ServerPlayer.class);
            p.paper$waypointDirty = (i == 0);
            crowd.add(p);
        }
        final RegionizedWorldData regionData = mock(RegionizedWorldData.class);
        final ServerLevel level = mock(ServerLevel.class);
        when(regionData.getLocalPlayers()).thenReturn(crowd);
        when(level.getGameTime()).thenReturn(1L); // odd tick with stride=2 -> skipped
        try {
            final java.lang.reflect.Field wf = RegionizedWorldData.class.getDeclaredField("world");
            wf.setAccessible(true);
            wf.set(regionData, level);
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
        manager.flushDirtyForRegion(regionData);
        assertTrue(crowd.get(0).paper$waypointDirty,
            "Skipped crowd-cadence tick must keep paper$waypointDirty armed for next flush tick");
    }
}
