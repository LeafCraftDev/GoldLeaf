package dev.leafcraft.goldleaf.lodclient;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link GoldLeafLodClientSession} and {@link GoldLeafLodWireCodec} spiral paging,
 * handshake, and invalidation handling ({@code goldleaf-ADR-052}).
 */
class GoldLeafLodClientSessionTest {

    @Test
    void spiralRingDeltaCoversExactSquarePerimeterWithoutDuplicates() {
        for (int ring = 1; ring <= 4; ring++) {
            final int perimeter = ring * 8;
            final Set<Long> seen = new HashSet<>();
            for (int i = 0; i < perimeter; i++) {
                final int[] d = GoldLeafLodClientSession.ringDelta(ring, i);
                assertEquals(ring, Math.max(Math.abs(d[0]), Math.abs(d[1])));
                assertTrue(seen.add(GoldLeafLodClientSession.packChunkKey(d[0], d[1])));
            }
            assertEquals(perimeter, seen.size());
        }
    }

    @Test
    void sessionHandshakeAndSpiralRequestBatchFollowNegotiatedLimits() throws Exception {
        final List<byte[]> outbound = new ArrayList<>();
        final GoldLeafLodClientSession session = new GoldLeafLodClientSession(List.of(), outbound::add);

        session.startHandshake(0, 0);
        assertEquals(1, outbound.size());
        assertEquals(GoldLeafLodWireCodec.OP_HELLO, GoldLeafLodWireCodec.peekOpcode(outbound.get(0)));

        // Simulate server OP_SESSION_CONFIG reply
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(GoldLeafLodWireCodec.OP_SESSION_CONFIG);
        out.writeInt(GoldLeafLodWireCodec.PROTOCOL_VERSION);
        out.writeInt(GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_REALTIME_DELTA);
        out.writeByte(GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW);
        final byte[] wid = "minecraft:overworld".getBytes(StandardCharsets.UTF_8);
        out.writeShort(wid.length);
        out.write(wid);
        out.writeInt(-4);
        out.writeInt(24);
        out.writeBoolean(true);
        out.writeInt(20); // maxRadiusChunks
        out.writeInt(16); // maxInflightPerPlayer
        out.writeInt(16); // maxBatchSize
        out.writeInt(256);
        out.writeBoolean(true);
        out.writeBoolean(true);
        out.writeBoolean(false);
        out.writeLong(12345L);
        out.writeLong(2L); // sessionGen

        session.onServerPayload(null, baos.toByteArray());
        assertNotNull(session.currentConfig());
        assertEquals(2L, session.currentConfig().sessionGen());

        outbound.clear();
        session.onClientTick(0, 0, 12);
        assertFalse(outbound.isEmpty());
        assertEquals(GoldLeafLodWireCodec.OP_CHUNK_REQUEST_BATCH, GoldLeafLodWireCodec.peekOpcode(outbound.get(0)));
    }

    @Test
    void clientLcaV3WireFrameDecoderRoundTripsExactVoxels() {
        final int[] voxels = new int[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int idx = (y << 8) | (z << 4) | x;
                    voxels[idx] = y < 4 ? 1 : (y == 4 ? 9 : 0);
                }
            }
        }
        final io.github.dailystruggle.anvil.LcaBlockSection encoded =
            io.github.dailystruggle.anvil.LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final byte[] wireFrame = encoded.toWireSectionFrameBytes();

        final int[] outOrds = new int[4096];
        final int[] pal = LcaV3ClientSectionDecoder.decodeWireSectionFrameToOrdinals(wireFrame, outOrds);
        assertNotNull(pal);
        for (int i = 0; i < 4096; i++) {
            assertEquals(voxels[i], pal[outOrds[i]], "Voxel mismatch at yzx=" + i);
        }
    }

    @Test
    void rateLimitedChunksRetryContiguouslyWithoutSkippingRingEntries() throws Exception {
        final List<byte[]> outbound = new ArrayList<>();
        final GoldLeafLodClientSession session = new GoldLeafLodClientSession(List.of(), outbound::add);
        session.startHandshake(0, 0);

        final ByteArrayOutputStream cfgOut = new ByteArrayOutputStream();
        final DataOutputStream cfgData = new DataOutputStream(cfgOut);
        cfgData.writeByte(GoldLeafLodWireCodec.OP_SESSION_CONFIG);
        cfgData.writeInt(GoldLeafLodWireCodec.PROTOCOL_VERSION);
        cfgData.writeInt(GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_DISTANT_GEN);
        cfgData.writeByte(GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW);
        final byte[] wid = "minecraft:overworld".getBytes(StandardCharsets.UTF_8);
        cfgData.writeShort(wid.length);
        cfgData.write(wid);
        cfgData.writeInt(-4);
        cfgData.writeInt(24);
        cfgData.writeBoolean(true);
        cfgData.writeInt(3); // maxRadiusChunks = 3 (ring 2 = 16 chunks, ring 3 = 24 chunks)
        cfgData.writeInt(16); // maxInflightPerPlayer
        cfgData.writeInt(16); // maxBatchSize
        cfgData.writeInt(256);
        cfgData.writeBoolean(true);
        cfgData.writeBoolean(true);
        cfgData.writeBoolean(false);
        cfgData.writeLong(12345L);
        cfgData.writeLong(7L); // sessionGen
        session.onServerPayload(null, cfgOut.toByteArray());
        outbound.clear();

        // Simulate aggressive server rate-limiting: accept only 4 chunks per batch and rate-limit the rest.
        final Set<Long> delivered = new HashSet<>();
        for (int tick = 0; tick < 80; tick++) {
            session.onClientTick(0, 0, 3); // minRing = vanillaViewDistance - 1 = 2
            while (!outbound.isEmpty()) {
                final byte[] reqWire = outbound.remove(0);
                assertEquals(GoldLeafLodWireCodec.OP_CHUNK_REQUEST_BATCH, GoldLeafLodWireCodec.peekOpcode(reqWire));
                final java.io.DataInputStream in = new java.io.DataInputStream(
                    new java.io.ByteArrayInputStream(reqWire, 1, reqWire.length - 1)
                );
                final long gen = in.readLong();
                final int count = in.readUnsignedShort();
                final ByteArrayOutputStream statusOut = new ByteArrayOutputStream();
                final DataOutputStream statusData = new DataOutputStream(statusOut);
                statusData.writeByte(GoldLeafLodWireCodec.OP_CHUNK_STATUS_BATCH);
                statusData.writeLong(gen);
                statusData.writeShort(count);
                for (int i = 0; i < count; i++) {
                    final int cx = in.readInt();
                    final int cz = in.readInt();
                    in.readByte();
                    in.readLong();
                    final long key = GoldLeafLodClientSession.packChunkKey(cx, cz);
                    if (i < 4) {
                        delivered.add(key);
                        statusData.writeInt(cx);
                        statusData.writeInt(cz);
                        statusData.writeByte(GoldLeafLodWireCodec.STATUS_UNCHANGED);
                        statusData.writeLong(1L);
                    } else {
                        statusData.writeInt(cx);
                        statusData.writeInt(cz);
                        statusData.writeByte(GoldLeafLodWireCodec.STATUS_RATE_LIMITED);
                        statusData.writeLong(0L);
                    }
                }
                session.onServerPayload(null, statusOut.toByteArray());
            }
        }

        // Every single chunk on ring 2 (16 chunks) and ring 3 (24 chunks) must be delivered with zero holes!
        assertEquals(40, delivered.size());
        for (int ring = 2; ring <= 3; ring++) {
            for (int i = 0; i < ring * 8; i++) {
                final int[] d = GoldLeafLodClientSession.ringDelta(ring, i);
                assertTrue(
                    delivered.contains(GoldLeafLodClientSession.packChunkKey(d[0], d[1])),
                    "Missing chunk on ring " + ring + " at (" + d[0] + "," + d[1] + ")"
                );
            }
        }
    }

    @Test
    void lookPrioritizedTileSpiralRequestsForwardViewBeforeBehind() throws Exception {
        final List<byte[]> outbound = new ArrayList<>();
        final GoldLeafLodClientSession session = new GoldLeafLodClientSession(List.of(), outbound::add);
        session.startHandshake(0, 0);

        final ByteArrayOutputStream cfgOut = new ByteArrayOutputStream();
        final DataOutputStream cfgData = new DataOutputStream(cfgOut);
        cfgData.writeByte(GoldLeafLodWireCodec.OP_SESSION_CONFIG);
        cfgData.writeInt(GoldLeafLodWireCodec.PROTOCOL_VERSION);
        cfgData.writeInt(GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_DISTANT_GEN);
        cfgData.writeByte(GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW);
        final byte[] wid = "minecraft:overworld".getBytes(StandardCharsets.UTF_8);
        cfgData.writeShort(wid.length);
        cfgData.write(wid);
        cfgData.writeInt(-4);
        cfgData.writeInt(24);
        cfgData.writeBoolean(true);
        cfgData.writeInt(32);
        cfgData.writeInt(256);
        cfgData.writeInt(16);
        cfgData.writeInt(512);
        cfgData.writeBoolean(true);
        cfgData.writeBoolean(true);
        cfgData.writeBoolean(false);
        cfgData.writeLong(12345L);
        cfgData.writeLong(9L);
        session.onServerPayload(null, cfgOut.toByteArray());
        outbound.clear();

        // Player looking due South (+Z, yaw = 0.0f), vanillaViewDistance = 12 (minRing = 11).
        session.onClientTick(0, 0, 12, 0.0F);
        assertEquals(1, outbound.size());
        final byte[] reqWire = outbound.get(0);
        final java.io.DataInputStream in = new java.io.DataInputStream(
            new java.io.ByteArrayInputStream(reqWire, 1, reqWire.length - 1)
        );
        assertEquals(9L, in.readLong());
        final int count = in.readUnsignedShort();
        assertEquals(16, count);
        int southCount = 0;
        for (int i = 0; i < count; i++) {
            in.readInt();
            final int cz = in.readInt();
            in.readByte();
            in.readLong();
            if (cz > 0) {
                southCount++;
            }
        }
        assertEquals(16, southCount, "First 4x4 tile batch when facing South (+Z) must be strictly in front (+Z)");
    }

    @Test
    void rollingReanchorFixesJoinZeroZeroAndCoversWorldOriginWithoutHole() throws Exception {
        final List<byte[]> outbound = new ArrayList<>();
        final GoldLeafLodClientSession session = new GoldLeafLodClientSession(List.of(), outbound::add);
        // Simulate stale (0, 0) handshake before ClientboundPlayerPositionPacket moved player to (-18, 18).
        session.startHandshake(0, 0);
        session.onServerPayload(null, buildSessionConfig(32, 512, 128, 11L));
        outbound.clear();

        // Tick at actual player position (-18, 18) with vanillaViewDistance=12 (minRing=10).
        // Distance 18 is >= REANCHOR_MOVE_CHUNKS(4) and < TELEPORT_RESET_CHUNKS(32), so it must
        // smoothly re-anchor to (-18, 18) and request chunks centered around (-18, 18) including (0, 0).
        final Set<Long> requested = new HashSet<>();
        for (int tick = 0; tick < 60; tick++) {
            session.onClientTick(-18, 18, 12, -139.0F);
            while (!outbound.isEmpty()) {
                final byte[] reqWire = outbound.remove(0);
                assertEquals(GoldLeafLodWireCodec.OP_CHUNK_REQUEST_BATCH, GoldLeafLodWireCodec.peekOpcode(reqWire));
                final java.io.DataInputStream in = new java.io.DataInputStream(
                    new java.io.ByteArrayInputStream(reqWire, 1, reqWire.length - 1)
                );
                final long gen = in.readLong();
                final int count = in.readUnsignedShort();
                final ByteArrayOutputStream stOut = new ByteArrayOutputStream();
                final DataOutputStream stData = new DataOutputStream(stOut);
                stData.writeByte(GoldLeafLodWireCodec.OP_CHUNK_STATUS_BATCH);
                stData.writeLong(gen);
                stData.writeShort(count);
                for (int i = 0; i < count; i++) {
                    final int cx = in.readInt();
                    final int cz = in.readInt();
                    in.readByte();
                    in.readLong();
                    requested.add(GoldLeafLodClientSession.packChunkKey(cx, cz));
                    stData.writeInt(cx);
                    stData.writeInt(cz);
                    stData.writeByte(GoldLeafLodWireCodec.STATUS_UNCHANGED);
                    stData.writeLong(1L);
                }
                session.onServerPayload(null, stOut.toByteArray());
            }
        }
        assertTrue(
            requested.contains(GoldLeafLodClientSession.packChunkKey(0, 0)),
            "World origin (0, 0) must be requested once re-anchored to player (-18, 18)"
        );
        assertFalse(
            requested.contains(GoldLeafLodClientSession.packChunkKey(-18, 18)),
            "Player's own vanilla chunk (-18, 18) must remain inside minRing exclusion"
        );
    }

    @Test
    void innerRingLeadGateHoldsFarOuterRingsUntilInnermostRingSettles() throws Exception {
        final List<byte[]> outbound = new ArrayList<>();
        final GoldLeafLodClientSession session = new GoldLeafLodClientSession(List.of(), outbound::add);
        session.startHandshake(0, 0);
        session.onServerPayload(null, buildSessionConfig(64, 512, 128, 12L));
        outbound.clear();

        // Dispatch ticks without settling any chunks (simulating distant gen in progress).
        // With vanillaViewDistance=8 -> minRing=6 -> tileRing=1 has chunks at cheb=6..7 (cx/cz in 6..7),
        // so lead gate (+1) allows tileRing=1 and tileRing=2 (max chunk coord <= 11),
        // and must NOT leap out to tileRing >= 3 (chunk coord >= 12).
        final List<int[]> innerRingCoords = new ArrayList<>();
        int maxChebBeforeSettle = 0;
        for (int tick = 0; tick < 10; tick++) {
            session.onClientTick(0, 0, 8, 0.0F);
            while (!outbound.isEmpty()) {
                final byte[] reqWire = outbound.remove(0);
                final java.io.DataInputStream in = new java.io.DataInputStream(
                    new java.io.ByteArrayInputStream(reqWire, 1, reqWire.length - 1)
                );
                in.readLong();
                final int count = in.readUnsignedShort();
                for (int i = 0; i < count; i++) {
                    final int cx = in.readInt();
                    final int cz = in.readInt();
                    in.readByte();
                    in.readLong();
                    final int cheb = Math.max(Math.abs(cx), Math.abs(cz));
                    maxChebBeforeSettle = Math.max(maxChebBeforeSettle, cheb);
                    final int tr = Math.max(Math.abs(Math.floorDiv(cx, 4)), Math.abs(Math.floorDiv(cz, 4)));
                    if (tr <= 1) {
                        innerRingCoords.add(new int[] {cx, cz});
                    }
                }
            }
        }
        assertFalse(innerRingCoords.isEmpty());
        assertTrue(
            maxChebBeforeSettle <= 11,
            "Outer rings must not leap past innerTileRing + 1 while inner ring is unsettled; got maxCheb=" + maxChebBeforeSettle
        );

        // Settle all innermost tileRing<=1 chunks in wire-compliant batches (<= MAX_REQUEST_BATCH_LIMIT).
        for (int off = 0; off < innerRingCoords.size(); off += GoldLeafLodWireCodec.MAX_REQUEST_BATCH_LIMIT) {
            final int end = Math.min(innerRingCoords.size(), off + GoldLeafLodWireCodec.MAX_REQUEST_BATCH_LIMIT);
            final ByteArrayOutputStream stOut = new ByteArrayOutputStream();
            final DataOutputStream stData = new DataOutputStream(stOut);
            stData.writeByte(GoldLeafLodWireCodec.OP_CHUNK_STATUS_BATCH);
            stData.writeLong(12L);
            stData.writeShort(end - off);
            for (int i = off; i < end; i++) {
                final int[] c = innerRingCoords.get(i);
                stData.writeInt(c[0]);
                stData.writeInt(c[1]);
                stData.writeByte(GoldLeafLodWireCodec.STATUS_UNCHANGED);
                stData.writeLong(2L);
            }
            session.onServerPayload(null, stOut.toByteArray());
        }

        session.onClientTick(0, 0, 8, 0.0F);
        assertFalse(outbound.isEmpty(), "Unlocking innermost ring must immediately resume next ring");
    }

    @Test
    void sinkBacklogBackpressurePausesAndResumesRequestsAndDisconnectClearsSession() throws Exception {
        final int[] backlog = {4096};
        final LodChunkSink throttledSink = new LodChunkSink() {
            @Override
            public String name() {
                return "MockVoxy";
            }

            @Override
            public int capabilityBit() {
                return GoldLeafLodWireCodec.CAP_CLIENT_VOXY;
            }

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public void ingest(
                final net.minecraft.client.multiplayer.ClientLevel level,
                final LcaV3ClientSectionDecoder.DecodedLodChunk chunk
            ) {
            }

            @Override
            public int pendingBacklog(final net.minecraft.client.multiplayer.ClientLevel level) {
                return backlog[0];
            }
        };

        final List<byte[]> outbound = new ArrayList<>();
        final GoldLeafLodClientSession session = new GoldLeafLodClientSession(List.of(throttledSink), outbound::add);
        session.startHandshake(0, 0);
        session.onServerPayload(null, buildSessionConfig(32, 128, 32, 15L));
        outbound.clear();

        // High sink backlog must pause outbound requests cleanly.
        session.onClientTick(0, 0, 12, 0.0F);
        assertTrue(outbound.isEmpty(), "High downstream sink backlog must pause outbound LOD requests");

        // Draining sink backlog resumes streaming immediately.
        backlog[0] = 0;
        session.onClientTick(0, 0, 12, 0.0F);
        assertFalse(outbound.isEmpty(), "Drained sink backlog must resume outbound LOD requests");

        // Disconnect invalidates session so subsequent ticks send nothing.
        outbound.clear();
        session.onDisconnect();
        session.onClientTick(0, 0, 12, 0.0F);
        assertTrue(outbound.isEmpty(), "Disconnected session must not send further LOD requests");
    }

    @Test
    void unreadyDistantHorizonsSinkHoldsRequestsUntilLevelIsReadyWithoutDroppingInnerRing() throws Exception {
        final int[] backlog = {Integer.MAX_VALUE};
        final LodChunkSink dhLikeSink = new LodChunkSink() {
            @Override
            public String name() {
                return "MockDH";
            }

            @Override
            public int capabilityBit() {
                return GoldLeafLodWireCodec.CAP_CLIENT_DH;
            }

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public void ingest(
                final net.minecraft.client.multiplayer.ClientLevel level,
                final LcaV3ClientSectionDecoder.DecodedLodChunk chunk
            ) {
            }

            @Override
            public int pendingBacklog(final net.minecraft.client.multiplayer.ClientLevel level) {
                return backlog[0];
            }
        };

        final List<byte[]> outbound = new ArrayList<>();
        final GoldLeafLodClientSession session = new GoldLeafLodClientSession(List.of(dhLikeSink), outbound::add);
        session.startHandshake(-14, 14);
        session.onServerPayload(null, buildSessionConfig(32, 128, 32, 21L));
        outbound.clear();

        // While DH SQLite/IDhLevel is initializing (pendingBacklog == Integer.MAX_VALUE), zero chunks are requested or settled.
        for (int t = 0; t < 10; t++) {
            session.onClientTick(-14, 14, 12, 0.0F);
        }
        assertTrue(outbound.isEmpty(), "Unready DH sink must hold outbound requests so zero inner chunks are dropped");

        // Once DH IDhLevel finishes initializing, the first request starts right at the innermost ring around (-14, 14).
        backlog[0] = 0;
        session.onClientTick(-14, 14, 12, 0.0F);
        assertFalse(outbound.isEmpty(), "Once DH level becomes ready, inner-ring requests must start immediately");
        int minCheb = Integer.MAX_VALUE;
        for (final byte[] pkt : outbound) {
            final java.io.DataInputStream in = new java.io.DataInputStream(
                new java.io.ByteArrayInputStream(pkt, 1, pkt.length - 1)
            );
            in.readLong();
            final int count = in.readUnsignedShort();
            for (int i = 0; i < count; i++) {
                final int cx = in.readInt();
                final int cz = in.readInt();
                in.readByte();
                in.readLong();
                minCheb = Math.min(minCheb, Math.max(Math.abs(cx - (-14)), Math.abs(cz - 14)));
            }
        }
        assertTrue(minCheb <= 12, "First resumed batch must cover the inner ring right outside vanilla view distance; minCheb=" + minCheb);
    }

    private static byte[] buildSessionConfig(
        final int maxRadius,
        final int maxInflight,
        final int maxBatch,
        final long sessionGen
    ) throws Exception {
        final ByteArrayOutputStream cfgOut = new ByteArrayOutputStream();
        final DataOutputStream cfgData = new DataOutputStream(cfgOut);
        cfgData.writeByte(GoldLeafLodWireCodec.OP_SESSION_CONFIG);
        cfgData.writeInt(GoldLeafLodWireCodec.PROTOCOL_VERSION);
        cfgData.writeInt(GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_DISTANT_GEN);
        cfgData.writeByte(GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW);
        final byte[] wid = "minecraft:overworld".getBytes(StandardCharsets.UTF_8);
        cfgData.writeShort(wid.length);
        cfgData.write(wid);
        cfgData.writeInt(-4);
        cfgData.writeInt(24);
        cfgData.writeBoolean(true);
        cfgData.writeInt(maxRadius);
        cfgData.writeInt(maxInflight);
        cfgData.writeInt(maxBatch);
        cfgData.writeInt(512);
        cfgData.writeBoolean(true);
        cfgData.writeBoolean(true);
        cfgData.writeBoolean(false);
        cfgData.writeLong(12345L);
        cfgData.writeLong(sessionGen);
        return cfgOut.toByteArray();
    }
}
