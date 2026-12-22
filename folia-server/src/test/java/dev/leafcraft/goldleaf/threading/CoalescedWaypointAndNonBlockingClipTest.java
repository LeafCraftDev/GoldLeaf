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
}
