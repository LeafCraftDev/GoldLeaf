package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.ticket.ChunkSystemTicket;
import ca.spottedleaf.moonrise.patches.chunk_system.util.stream.TicketSet;
import dev.leafcraft.goldleaf.scheduler.SpawnPacingController;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.configuration.GlobalConfiguration;
import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Unit tests for {@link Connection#goldleaf$pipelineMutationEpoch}, zero-alloc dynamic Netty
 * interceptor detection in {@link SharedBroadcastPacketEncoder}, {@link SpawnPacingController}
 * region-wide fast-travel short-circuiting, and {@link TicketSet} deferred expiry parity
 * ({@code goldleaf-ADR-009}, {@code goldleaf-ADR-051}, {@code S-001}, {@code S-004}).
 */
class BroadcastPipelineEpochTest {

    @BeforeAll
    static void bootstrap() {
        if (GlobalConfiguration.get() == null) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
        }
    }

    @Test
    void pipelineMutationEpochAndDynamicInterceptorInjectionFailClosedImmediately() throws Exception {
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel channel = new EmbeddedChannel(
            new Varint21LengthFieldPrepender(),
            new ChannelOutboundHandlerAdapter()
        );
        // Rename handlers to match Minecraft standard pipeline names
        channel.pipeline().removeFirst();
        channel.pipeline().removeFirst();
        channel.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
        channel.pipeline().addLast(HandlerNames.ENCODER, new ChannelOutboundHandlerAdapter());
        channel.pipeline().addLast(HandlerNames.PACKET_HANDLER, connection);

        final Field channelField = Connection.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        channelField.set(connection, channel);

        try {
            assertTrue(connection.goldleaf$pipelineMutationEpoch >= 1, "handlerAdded must bump pipelineMutationEpoch");

            // Initial resolve: clean pipeline -> eligible for pre-framing, zero interceptors
            final SharedBroadcastPacketEncoder.ChannelBroadcastState st1 =
                SharedBroadcastPacketEncoder.resolveConnectionState(connection, channel, 100L);
            assertTrue(st1.activeInEpoch);
            assertFalse(st1.isIntercepted());
            assertTrue(st1.isPreFrameEligible());
            assertNotNull(st1.getEncoderCtx());
            assertNotNull(st1.getPrependerCtx());

            // Steady-state next epoch: remains eligible without re-scanning names
            final SharedBroadcastPacketEncoder.ChannelBroadcastState st2 =
                SharedBroadcastPacketEncoder.resolveConnectionState(connection, channel, 101L);
            assertFalse(st2.isIntercepted());
            assertTrue(st2.isPreFrameEligible());

            // Simulate dynamic mid-session PacketEvents / GrimAC injection WITHOUT touching Connection methods
            channel.pipeline().addBefore(HandlerNames.ENCODER, "packetevents_encoder", new ChannelDuplexHandler());
            final SharedBroadcastPacketEncoder.ChannelBroadcastState st3 =
                SharedBroadcastPacketEncoder.resolveConnectionState(connection, channel, 102L);
            assertTrue(st3.isIntercepted(), "Dynamic interceptor injection must immediately fail closed");
            assertFalse(st3.isPreFrameEligible(), "Intercepted channel must disable shared pre-framing");

            // Removing the dynamic interceptor restores eligibility on next epoch
            channel.pipeline().remove("packetevents_encoder");
            final SharedBroadcastPacketEncoder.ChannelBroadcastState st4 =
                SharedBroadcastPacketEncoder.resolveConnectionState(connection, channel, 103L);
            assertFalse(st4.isIntercepted(), "Removing interceptor must restore eligibility");
            assertTrue(st4.isPreFrameEligible());

            // Explicit Connection epoch bump forces full re-inspection
            final int beforeBump = connection.goldleaf$pipelineMutationEpoch;
            connection.goldleaf$bumpPipelineMutationEpoch();
            assertEquals(beforeBump + 1, connection.goldleaf$pipelineMutationEpoch);
            final SharedBroadcastPacketEncoder.ChannelBroadcastState st5 =
                SharedBroadcastPacketEncoder.resolveConnectionState(connection, channel, 104L);
            assertFalse(st5.isIntercepted());
            assertTrue(st5.isPreFrameEligible());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void spawnPacingFastTravelRegionShortCircuitAndChunkCacheParity() throws Exception {
        final ServerPlayer walker = Mockito.mock(ServerPlayer.class);
        Mockito.when(walker.isSpectator()).thenReturn(false);
        Mockito.when(walker.goldleaf$isFastTraveling(8.0D, 20)).thenReturn(false);
        Mockito.when(walker.getX()).thenReturn(8.0D);
        Mockito.when(walker.getZ()).thenReturn(8.0D);

        final ServerPlayer flyer = Mockito.mock(ServerPlayer.class);
        Mockito.when(flyer.isSpectator()).thenReturn(false);
        Mockito.when(flyer.goldleaf$isFastTraveling(8.0D, 20)).thenReturn(true);
        Mockito.when(flyer.getX()).thenReturn(200.0D);
        Mockito.when(flyer.getZ()).thenReturn(200.0D);

        assertFalse(SpawnPacingController.hasAnyFastTravelingPlayer(List.of(walker), 8.0D, 20));
        assertTrue(SpawnPacingController.hasAnyFastTravelingPlayer(List.of(walker, flyer), 8.0D, 20));

        // Chunk near flyer only -> true; chunk near walker -> false (farm-safe)
        final io.papermc.paper.threadedregions.RegionizedWorldData worldData =
            Mockito.mock(io.papermc.paper.threadedregions.RegionizedWorldData.class);
        final Field extField = io.papermc.paper.threadedregions.RegionizedWorldData.class.getDeclaredField("paper$extensions");
        extField.setAccessible(true);
        extField.set(worldData, io.papermc.paper.threadedregions.spi.RegionLocalRegistry.allocateExtensions(worldData));
        assertTrue(SpawnPacingController.areAllNearbyPlayersFastTravelingCached(
            worldData, 50L, 12, 12, null, List.of(walker, flyer), 8.0D, 20
        ));
        // Second call on same tick hits cache
        assertTrue(SpawnPacingController.areAllNearbyPlayersFastTravelingCached(
            worldData, 50L, 12, 12, null, List.of(walker, flyer), 8.0D, 20
        ));
        assertFalse(SpawnPacingController.areAllNearbyPlayersFastTravelingCached(
            worldData, 50L, 0, 0, null, List.of(walker, flyer), 8.0D, 20
        ));
    }

    @Test
    void ticketSetDeferredSkipMatchesExactTickByTickExpirySemantics() {
        final TicketSet set = new TicketSet(4);
        final Ticket permanent = new Ticket(TicketType.FORCED, 31, ChunkHolderManager.NO_TIMEOUT_MARKER);
        final Ticket shortT = new Ticket(TicketType.UNKNOWN, 32, 5L);
        final Ticket longT = new Ticket(TicketType.PORTAL, 33, 12L);

        assertTrue(set.add(permanent));
        assertTrue(set.add(shortT));
        assertTrue(set.add(longT));

        final Ticket[] removed = new Ticket[4];
        // Ticks 1..4: fast-skip returns true (0 expired)
        for (int t = 1; t <= 4; t++) {
            assertTrue(set.goldleaf$tryFastSkipTick(), "Tick " + t + " should fast-skip before shortT expires");
        }
        // Tick 5: shortT expires
        assertFalse(set.goldleaf$tryFastSkipTick());
        assertEquals(1, set.expireAndRemoveInto(removed));
        assertEquals(shortT, removed[0]);
        assertEquals(2, set.size());
        assertEquals(7L, ((ChunkSystemTicket<?>) (Object) longT).moonrise$getRemoveDelay());

        // Ticks 6..11 (6 ticks): fast-skip before longT expires on tick 12
        for (int t = 6; t <= 11; t++) {
            assertTrue(set.goldleaf$tryFastSkipTick(), "Tick " + t + " should fast-skip before longT expires");
        }
        // Tick 12: longT expires, leaving only permanent ticket
        assertFalse(set.goldleaf$tryFastSkipTick());
        assertEquals(1, set.expireAndRemoveInto(removed));
        assertEquals(longT, removed[0]);
        assertEquals(1, set.size());

        // Only permanent ticket remains -> fast-skip stays true indefinitely
        assertTrue(set.goldleaf$tryFastSkipTick());
        assertEquals(ChunkHolderManager.NO_TIMEOUT_MARKER, ((ChunkSystemTicket<?>) (Object) permanent).moonrise$getRemoveDelay());
    }
}
