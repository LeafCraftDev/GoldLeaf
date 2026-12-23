package dev.leafcraft.goldleaf.netclient;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bit-exact wire contract, self-healing desync, disconnect cleanup ({@code S-002}), and fail-closed
 * malformed-frame ({@code S-004}) tests for {@link GlEntV4ClientReceiver} ({@code goldleaf-ADR-063}).
 *
 * @governedBy goldleaf-ADR-063, ADR-115
 * @trace S-001, S-002, S-004
 */
@DisplayName("goldleaf-ADR-063: goldleaf-net GL_ENT_V4 Bit-Exact Decode & Self-Healing Tests")
class GlEntV4ClientReceiverTest {

    private static final class RecordingSink implements GlEntV4ClientReceiver.EntitySink {
        final List<String> events = new ArrayList<>();
        int lastBodyEntityId = -1;
        int lastBodyKind = -1;
        byte[] lastBodyBytes;

        @Override
        public void onCellAbsPos(int entityId, double x, double y, double z, boolean onGround, boolean swingMain, boolean hurt) {
            events.add(String.format("ABS:%d:%.3f,%.3f,%.3f:%b,%b,%b", entityId, x, y, z, onGround, swingMain, hurt));
        }

        @Override
        public void onPosDelta(int entityId, short dx, short dy, short dz, boolean hasRot, byte packedYaw, byte packedPitch,
                               boolean hasHeadYaw, byte packedHeadYaw, boolean onGround, boolean swingMain, boolean swingOff, boolean hurt) {
            events.add(String.format("POS:%d:%d,%d,%d:rot=%b(%d,%d):head=%b(%d):g=%b,sm=%b,so=%b,h=%b",
                    entityId, dx, dy, dz, hasRot, packedYaw, packedPitch, hasHeadYaw, packedHeadYaw, onGround, swingMain, swingOff, hurt));
        }

        @Override
        public void onRotAct(int entityId, boolean hasHeadYaw, byte packedHeadYaw, boolean swingMain, boolean swingOff, boolean hurt) {
            events.add(String.format("ROT:%d:head=%b(%d):sm=%b,so=%b,h=%b", entityId, hasHeadYaw, packedHeadYaw, swingMain, swingOff, hurt));
        }

        @Override
        public void onVelocity(int entityId, double vx, double vy, double vz) {
            events.add(String.format("VEL:%d:%.4f,%.4f,%.4f", entityId, vx, vy, vz));
        }

        @Override
        public void onBodyPacket(int entityId, int bodyKind, byte[] bodyBytes) {
            this.lastBodyEntityId = entityId;
            this.lastBodyKind = bodyKind;
            this.lastBodyBytes = bodyBytes;
            events.add("BODY:" + entityId + ":" + bodyKind + ":" + bodyBytes.length);
        }

        @Override
        public void onWaypoint(long uuidMsb, long uuidLsb, int blockX, int blockZ) {
            events.add(String.format("WP:%d,%d:%d,%d", uuidMsb, uuidLsb, blockX, blockZ));
        }
    }

    @Test
    @DisplayName("OP_HELLO v4 + OP_HELLO_ACK + all 9 OP_WAVE_CUBIC lanes + OP_WAYPOINT_WAVE decode bit-identically")
    void decodesAllGlEntV4LanesAndWaypointsBitExactly() throws Exception {
        assertEquals("goldleaf:ent_v4", GlEntV4ClientReceiver.CHANNEL);
        byte[] hello = GlEntV4ClientReceiver.buildHelloBytes();
        assertEquals(6, hello.length);
        assertEquals(GlEntV4ClientReceiver.OP_HELLO, hello[0]);
        assertEquals(GlEntV4ClientReceiver.PROTOCOL_VERSION, hello[1]);
        assertEquals(GlEntV4ClientReceiver.DEFAULT_CLIENT_CAPS, ((hello[2] & 0xFF) << 8) | (hello[3] & 0xFF));
        assertEquals(4096, ((hello[4] & 0xFF) << 8) | (hello[5] & 0xFF));

        GlEntV4ClientReceiver rx = new GlEntV4ClientReceiver();
        RecordingSink sink = new RecordingSink();
        List<byte[]> syncReqs = new ArrayList<>();

        byte[] ack = new byte[]{
                GlEntV4ClientReceiver.OP_HELLO_ACK, 4,
                0x00, 0x1D,
                0x00, 0x00, 0x00, 0x07
        };
        assertEquals(0, rx.onPayloadReceived(ack, sink, syncReqs::add));
        assertTrue(rx.isNegotiated());
        assertEquals(7, rx.snapshotTelemetry().dictEpoch());

        byte[] bodyPayload = "minecraft:base_attack_speed".getBytes(StandardCharsets.UTF_8);
        int bodyRef16 = (5 << 2) | GlEntV4ClientReceiver.BODY_KIND_ATTRIBUTES;
        int bodyDictBytesLen = 4 + bodyPayload.length;

        ByteArrayOutputStream wave = new ByteArrayOutputStream();
        wave.write(GlEntV4ClientReceiver.OP_WAVE_CUBIC);
        wave.write(GlEntV4ClientReceiver.PROTOCOL_VERSION);
        writeU16(wave, 0);
        writeInt(wave, 999);
        writeU16(wave, 1);

        writeInt(wave, 1);
        writeInt(wave, 3);
        writeInt(wave, -1);
        writeU16(wave, 1);
        writeU16(wave, 1);
        writeU16(wave, bodyDictBytesLen);
        writeU16(wave, 1);
        writeU16(wave, 1);
        writeU16(wave, 1);
        writeU16(wave, 1);
        writeU16(wave, 1);
        writeU16(wave, 1);
        writeU16(wave, 1);
        writeU16(wave, 1);
        writeU16(wave, 1);

        writeEntDictEntry(wave, 12, 420, 1, 11L, 22L);
        writeU16(wave, bodyRef16);
        writeU16(wave, bodyPayload.length);
        wave.write(bodyPayload);

        writeU16(wave, 12);
        long p40 = (2688L << 27) | (272L << 16) | (512L << 3) | 5L;
        writeLong40(wave, p40);

        writeU16(wave, 12);
        int p24 = ((1000 & 0xFFF) << 12) | (-500 & 0xFFF);
        wave.write((p24 >>> 16) & 0xFF);
        wave.write((p24 >>> 8) & 0xFF);
        wave.write(p24 & 0xFF);

        writeU16(wave, 12);
        wave.write(77);
        wave.write(GlEntV4ClientReceiver.FLAG_HAS_HEAD_YAW | GlEntV4ClientReceiver.FLAG_SWING_MAIN);

        writeU16(wave, 12);
        int p32 = ((40 & 0x7FF) << 21) | ((-12 & 0x1FF) << 12) | ((-44 & 0x7FF) << 1) | 1;
        writeInt(wave, p32);

        writeU16(wave, 12);
        long p48 = ((1200L & 0xFFFL) << 36) | ((-200L & 0x3FFL) << 26) | ((-1400L & 0xFFFL) << 14)
                | (16L << 8) | (3L << 3) | 1L;
        writeLong48(wave, p48);

        writeU16(wave, 12);
        wave.write(GlEntV4ClientReceiver.FLAG_HAS_POS | GlEntV4ClientReceiver.FLAG_HAS_ROT
                | GlEntV4ClientReceiver.FLAG_HAS_HEAD_YAW | GlEntV4ClientReceiver.FLAG_ON_GROUND
                | GlEntV4ClientReceiver.FLAG_HURT);
        wave.write(55);
        writeU16(wave, 16 & 0xFFFF);
        writeU16(wave, -8 & 0xFFFF);
        writeU16(wave, 32 & 0xFFFF);
        wave.write(40);
        wave.write(-10);

        writeU16(wave, 12);

        writeU16(wave, 12);
        wave.write(32);
        wave.write(-16);
        wave.write(64);

        writeU16(wave, 12);
        writeU16(wave, bodyRef16);

        int applied = rx.onPayloadReceived(wave.toByteArray(), sink, syncReqs::add);
        assertEquals(9, applied);
        assertTrue(syncReqs.isEmpty());
        assertEquals("ABS:420:42.500,100.250,-30.000:true,false,true", sink.events.get(0));
        assertEquals("POS:420:1000,0,-500:rot=false(0,0):head=false(0):g=true,sm=false,so=false,h=false", sink.events.get(1));
        assertEquals("ROT:420:head=true(77):sm=true,so=false,h=false", sink.events.get(2));
        assertEquals("POS:420:40,-12,-44:rot=false(0,0):head=false(0):g=true,sm=false,so=false,h=false", sink.events.get(3));
        assertEquals("POS:420:1200,-200,-1400:rot=true(64,24):head=false(0):g=true,sm=false,so=false,h=false", sink.events.get(4));
        assertEquals("POS:420:16,-8,32:rot=true(40,-10):head=true(55):g=true,sm=false,so=false,h=true", sink.events.get(5));
        assertEquals("VEL:420:0.0000,0.0000,0.0000", sink.events.get(6));
        assertEquals("VEL:420:0.5000,-0.2500,1.0000", sink.events.get(7));
        assertEquals(420, sink.lastBodyEntityId);
        assertEquals(GlEntV4ClientReceiver.BODY_KIND_ATTRIBUTES, sink.lastBodyKind);
        assertArrayEquals(bodyPayload, sink.lastBodyBytes);

        ByteArrayOutputStream wp = new ByteArrayOutputStream();
        wp.write(GlEntV4ClientReceiver.OP_WAYPOINT_WAVE);
        wp.write(GlEntV4ClientReceiver.PROTOCOL_VERSION);
        writeInt(wp, 1000);
        writeInt(wp, 500);
        writeInt(wp, -200);
        writeU16(wp, 0);
        writeU16(wp, 1);
        writeU16(wp, 12);
        writeU16(wp, 25 & 0xFFFF);
        writeU16(wp, -40 & 0xFFFF);

        assertEquals(1, rx.onPayloadReceived(wp.toByteArray(), sink, syncReqs::add));
        assertEquals("WP:11,22:525,-240", sink.events.get(9));
    }

    @Test
    @DisplayName("Self-heals missing entity/body slots, rejects malformed frames (S-004), and clears on disconnect (S-002)")
    void selfHealsMissingSlotsRejectsMalformedAndClearsOnDisconnect() throws Exception {
        GlEntV4ClientReceiver rx = new GlEntV4ClientReceiver();
        RecordingSink sink = new RecordingSink();
        List<byte[]> syncReqs = new ArrayList<>();

        ByteArrayOutputStream respEnt = new ByteArrayOutputStream();
        respEnt.write(GlEntV4ClientReceiver.OP_DICT_SYNC_RESP);
        respEnt.write(GlEntV4ClientReceiver.PROTOCOL_VERSION);
        writeInt(respEnt, 1);
        writeU16(respEnt, 1);
        writeEntDictEntry(respEnt, 5, 500, 1, 1L, 2L);
        assertEquals(1, rx.onPayloadReceived(respEnt.toByteArray(), sink, syncReqs::add));
        assertTrue(rx.hasEntitySlot(5));
        assertEquals(500, rx.entityIdForSlot(5));

        ByteArrayOutputStream wave = new ByteArrayOutputStream();
        wave.write(GlEntV4ClientReceiver.OP_WAVE_CUBIC);
        wave.write(GlEntV4ClientReceiver.PROTOCOL_VERSION);
        writeU16(wave, 0);
        writeInt(wave, 1);
        writeU16(wave, 1);
        writeInt(wave, 0);
        writeInt(wave, 0);
        writeInt(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 0);
        writeU16(wave, 1);
        writeU16(wave, 0);
        writeU16(wave, 1);
        writeU16(wave, 99);
        writeU16(wave, 5);
        writeU16(wave, (77 << 2) | GlEntV4ClientReceiver.BODY_KIND_EQUIPMENT);

        assertEquals(0, rx.onPayloadReceived(wave.toByteArray(), sink, syncReqs::add));
        assertEquals(2, syncReqs.size());
        assertEquals(GlEntV4ClientReceiver.OP_DICT_SYNC_REQ, syncReqs.get(0)[0]);
        assertEquals(99, ((syncReqs.get(0)[4] & 0xFF) << 8) | (syncReqs.get(0)[5] & 0xFF));
        assertEquals(GlEntV4ClientReceiver.OP_BODY_DICT_SYNC_REQ, syncReqs.get(1)[0]);
        assertEquals(77, ((syncReqs.get(1)[4] & 0xFF) << 8) | (syncReqs.get(1)[5] & 0xFF));

        byte[] equipBody = new byte[]{0x01, 0x02, 0x03};
        ByteArrayOutputStream bodyResp = new ByteArrayOutputStream();
        bodyResp.write(GlEntV4ClientReceiver.OP_BODY_DICT_SYNC_RESP);
        bodyResp.write(GlEntV4ClientReceiver.PROTOCOL_VERSION);
        writeU16(bodyResp, 1);
        writeU16(bodyResp, (77 << 2) | GlEntV4ClientReceiver.BODY_KIND_EQUIPMENT);
        writeU16(bodyResp, equipBody.length);
        bodyResp.write(equipBody);
        assertEquals(1, rx.onPayloadReceived(bodyResp.toByteArray(), sink, syncReqs::add));

        assertEquals(-1, rx.onPayloadReceived(new byte[]{GlEntV4ClientReceiver.OP_WAVE_CUBIC, 4, 0}, sink, null));
        assertEquals(-1, rx.onPayloadReceived(new byte[]{0x7F, 4, 0, 0}, sink, null));
        assertTrue(rx.snapshotTelemetry().malformedFrames() >= 2L);

        rx.onDisconnect();
        assertFalse(rx.isNegotiated());
        assertFalse(rx.hasEntitySlot(5));
    }

    @Test
    @DisplayName("ClientWireConfig defaults to enabled and honors config/goldleaf-net.properties")
    void clientWireConfigDefaultsAndPropertyFileOverrides() throws Exception {
        assertTrue(GlEntV4ClientReceiver.ClientWireConfig.load(null).enabled());
        Path tmp = Files.createTempFile("goldleaf-net-test", ".properties");
        try {
            Files.writeString(tmp, "enabled=false\n", StandardCharsets.UTF_8);
            assertFalse(GlEntV4ClientReceiver.ClientWireConfig.load(tmp).enabled());
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeLong40(ByteArrayOutputStream out, long v) {
        out.write((int) ((v >>> 32) & 0xFF));
        out.write((int) ((v >>> 24) & 0xFF));
        out.write((int) ((v >>> 16) & 0xFF));
        out.write((int) ((v >>> 8) & 0xFF));
        out.write((int) (v & 0xFF));
    }

    private static void writeLong48(ByteArrayOutputStream out, long v) {
        out.write((int) ((v >>> 40) & 0xFF));
        out.write((int) ((v >>> 32) & 0xFF));
        out.write((int) ((v >>> 24) & 0xFF));
        out.write((int) ((v >>> 16) & 0xFF));
        out.write((int) ((v >>> 8) & 0xFF));
        out.write((int) (v & 0xFF));
    }

    private static void writeEntDictEntry(ByteArrayOutputStream out, int slot, int eid, int typeId, long msb, long lsb) {
        writeU16(out, slot);
        writeInt(out, eid);
        writeU16(out, typeId);
        for (int b = 7; b >= 0; b--) {
            out.write((int) ((msb >>> (b * 8)) & 0xFF));
        }
        for (int b = 7; b >= 0; b--) {
            out.write((int) ((lsb >>> (b * 8)) & 0xFF));
        }
    }
}
