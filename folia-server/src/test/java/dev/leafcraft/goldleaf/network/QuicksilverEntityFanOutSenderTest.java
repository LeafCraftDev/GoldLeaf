package dev.leafcraft.goldleaf.network;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerPlayerConnection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying {@link QuicksilverEntityFanOutSender} capability negotiation,
 * {@code OP_GROUP_UPSERT} + {@code OP_FANOUT_WAVE} binary framing and chunking, fail-closed
 * malformed payload handling ({@code S-004}), and disconnect cleanup ({@code S-002}).
 *
 * @governedBy quicksilver-ADR-001, goldleaf-ADR-036, goldleaf-ADR-051, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
class QuicksilverEntityFanOutSenderTest {

    @Test
    void capabilityHandshakeValidatesHelloAndCleansUpOnQuit() {
        final QuicksilverEntityFanOutSender sender = new QuicksilverEntityFanOutSender();
        final UUID playerId = UUID.randomUUID();
        final ServerPlayer player = mock(ServerPlayer.class);
        when(player.getUUID()).thenReturn(playerId);
        when(player.getScoreboardName()).thenReturn("TestBot");
        final ServerGamePacketListenerImpl conn = mock(ServerGamePacketListenerImpl.class);
        conn.player = player;

        // Valid OP_CAPABILITY_HELLO (ver=1, op=1, maxWaveBytes=131072, flags=1)
        final ByteBuffer hello = ByteBuffer.allocate(7);
        hello.put(QuicksilverEntityFanOutSender.PROTOCOL_VERSION);
        hello.put(QuicksilverEntityFanOutSender.OP_CAPABILITY_HELLO);
        hello.putInt(131_072);
        hello.put((byte) 0x01);

        assertFalse(sender.isCapable(playerId));
        assertTrue(sender.handleCustomPayload(conn, hello.array()));
        assertTrue(sender.isCapable(playerId));
        assertEquals(131_072, sender.maxWaveBytes(playerId));

        // Disconnect removes capability immediately (S-002)
        sender.onPlayerQuit(playerId);
        assertFalse(sender.isCapable(playerId));

        // Malformed payload is rejected fail-closed without marking capable (S-004)
        assertTrue(sender.handleCustomPayload(conn, new byte[] {0x7F, 0x01, 0, 0, 0, 0, 0}));
        assertFalse(sender.isCapable(playerId));
    }

    @Test
    void tickBatchCoalescesWavesChunksOverMaxBytesAndSyncsGroupOnce() {
        final QuicksilverEntityFanOutSender sender = new QuicksilverEntityFanOutSender();
        final QuicksilverEntityFanOutSender.TickBatch batch = new QuicksilverEntityFanOutSender.TickBatch(sender);

        final UUID[] members = new UUID[] {
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()
        };
        final ServerPlayerConnection carrier = mock(ServerPlayerConnection.class);
        final List<byte[]> emitted = new ArrayList<>();

        // Enqueue 3 packets into the same group in tick 1 -> emits 1 OP_GROUP_UPSERT + 1 OP_FANOUT_WAVE
        batch.enqueue(members, members.length, members[0], carrier, new byte[] {0x2E, 1, 2, 3}, 65_536);
        batch.enqueue(members, members.length, members[0], carrier, new byte[] {0x2E, 4, 5, 6}, 65_536);
        batch.enqueue(members, members.length, members[0], carrier, new byte[] {0x4C, 7, 8}, 65_536);
        batch.flushAndReset((c, bytes) -> emitted.add(bytes));

        assertEquals(0, batch.pendingWaveCount());
        assertEquals(2, emitted.size());
        assertEquals(QuicksilverEntityFanOutSender.OP_GROUP_UPSERT, emitted.get(0)[1]);
        assertEquals(QuicksilverEntityFanOutSender.OP_FANOUT_WAVE, emitted.get(1)[1]);
        assertEquals(1L, sender.totalWavesSent());
        assertEquals(12L, sender.totalPacketsFannedOut()); // 3 packets * (5 - 1 excluded) viewers
        assertTrue(sender.totalClientBytesEquivalent() > 0L);

        // Tick 2 with identical group does NOT resend OP_GROUP_UPSERT, only OP_FANOUT_WAVE
        emitted.clear();
        batch.enqueue(members, members.length, null, carrier, new byte[] {0x2E, 9, 10}, 65_536);
        batch.flushAndReset((c, bytes) -> emitted.add(bytes));
        assertEquals(1, emitted.size());
        assertEquals(QuicksilverEntityFanOutSender.OP_FANOUT_WAVE, emitted.get(0)[1]);

        // Oversized wave chunks cleanly under maxWaveBytes (4096)
        emitted.clear();
        final byte[] big = new byte[2500];
        big[0] = 0x2E;
        batch.enqueue(members, members.length, null, carrier, big, 4096);
        batch.enqueue(members, members.length, null, carrier, big, 4096);
        batch.flushAndReset((c, bytes) -> emitted.add(bytes));
        assertEquals(2, emitted.size());
        assertEquals(QuicksilverEntityFanOutSender.OP_FANOUT_WAVE, emitted.get(0)[1]);
        assertEquals(QuicksilverEntityFanOutSender.OP_FANOUT_WAVE, emitted.get(1)[1]);

        // Mixed per-packet exclusions coalesce into a single OP_FANOUT_BATCH frame per group
        emitted.clear();
        batch.enqueue(members, members.length, members[0], carrier, new byte[] {0x2E, 1, 2}, 65_536);
        batch.enqueue(members, members.length, members[1], carrier, new byte[] {0x2E, 3, 4}, 65_536);
        batch.flushAndReset((c, bytes) -> emitted.add(bytes));
        assertEquals(1, emitted.size());
        assertEquals(QuicksilverEntityFanOutSender.OP_FANOUT_BATCH, emitted.get(0)[1]);
    }
}
