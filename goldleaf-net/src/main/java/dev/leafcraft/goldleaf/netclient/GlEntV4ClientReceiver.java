package dev.leafcraft.goldleaf.netclient;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Loader-agnostic, zero-decompression, zero-per-record-allocation client receiver for GoldLeaf's
 * {@code GL_ENT_V4} entity, payload-body, and waypoint wire protocol (channel
 * {@code goldleaf:ent_v4}, {@code goldleaf-ADR-063}).
 *
 * <p>Decodes fixed-stride {@code 32x32x32} cubic-cell SoA waves directly from inbound byte arrays
 * into flat primitive 64K entity and 16K body-dictionary tables and dispatches primitive arguments
 * to a loader-agnostic {@link EntitySink} on the client main thread ({@code S-005}). Missing
 * entity or body dictionary slots self-heal automatically via debounced {@code OP_DICT_SYNC_REQ}
 * and {@code OP_BODY_DICT_SYNC_REQ} requests ({@code S-004}). All tables clear cleanly on
 * disconnect or server epoch transitions ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-063, ADR-115
 * @trace S-001, S-002, S-004, S-005
 */
public final class GlEntV4ClientReceiver {

    private static final Logger LOGGER = Logger.getLogger(GlEntV4ClientReceiver.class.getName());

    public static final String CHANNEL = "goldleaf:ent_v4";
    public static final byte PROTOCOL_VERSION = 4;

    // Capability bits matching GoldLeaf DictEntityWaveCodec
    public static final int CAP_DENSE_LANES = 1 << 0;
    public static final int CAP_PROXY_SAFE_STORED_ZLIB = 1 << 1;
    public static final int CAP_VARINT_ZERO_BYPASS = 1 << 2;
    public static final int CAP_CUBIC_CELL_WAVES = 1 << 3;
    public static final int CAP_BODY_DICT_AND_WAYPOINTS = 1 << 4;
    public static final int DEFAULT_CLIENT_CAPS =
            CAP_DENSE_LANES | CAP_VARINT_ZERO_BYPASS | CAP_CUBIC_CELL_WAVES | CAP_BODY_DICT_AND_WAYPOINTS;
    public static final int DEFAULT_MAX_RECORDS_PER_WAVE = 4096;

    // Opcodes matching GoldLeaf DictEntityWaveCodec
    public static final byte OP_HELLO = 0x00;
    public static final byte OP_HELLO_ACK = 0x01;
    public static final byte OP_DICT_SYNC_REQ = 0x02;
    public static final byte OP_DICT_SYNC_RESP = 0x03;
    public static final byte OP_DICT_REMOVE = 0x04;
    public static final byte OP_WAVE_DENSE = 0x05;
    public static final byte OP_WAVE_CUBIC = 0x06;
    public static final byte OP_WAYPOINT_WAVE = 0x07;
    public static final byte OP_BODY_DICT_SYNC_REQ = 0x08;
    public static final byte OP_BODY_DICT_SYNC_RESP = 0x09;

    // Dictionary geometry
    public static final int DICT_SLOT_COUNT = 65_536;
    public static final int DICT_SLOT_MASK = DICT_SLOT_COUNT - 1;
    public static final int DICT_ENTRY_BYTES = 24;
    public static final int BODY_DICT_SLOT_COUNT = 16_384;
    public static final int BODY_DICT_SLOT_MASK = BODY_DICT_SLOT_COUNT - 1;
    public static final int MAX_BODY_DICT_PAYLOAD_BYTES = 1024;

    // Body dictionary packet kinds
    public static final int BODY_KIND_ATTRIBUTES = 0;
    public static final int BODY_KIND_EQUIPMENT = 1;
    public static final int BODY_KIND_ENTITY_DATA = 2;

    // Cubic cell & fixed lane strides
    public static final int CELL_SHIFT = 5;
    public static final int WAVE_CUBIC_HEADER_BYTES = 10;
    public static final int CELL_BLOCK_HEADER_BYTES = 36;
    public static final int LANE_CELL_ABS_BYTES = 7;
    public static final int LANE_POS_FLAT_BYTES = 5;
    public static final int LANE_ROT_ACT_BYTES = 4;
    public static final int LANE_POS_TINY_BYTES = 6;
    public static final int LANE_POS_ROT_BYTES = 8;
    public static final int LANE_POS_FULL_BYTES = 12;
    public static final int LANE_VEL_ZERO_BYTES = 2;
    public static final int LANE_VEL_Q6_BYTES = 5;
    public static final int LANE_BODY_REF_BYTES = 4;
    public static final int WAYPOINT_WAVE_HEADER_BYTES = 18;
    public static final int LANE_WAYPOINT_BYTES = 6;

    // Record flags
    public static final int FLAG_HAS_POS = 1 << 0;
    public static final int FLAG_HAS_ROT = 1 << 1;
    public static final int FLAG_HAS_HEAD_YAW = 1 << 2;
    public static final int FLAG_ON_GROUND = 1 << 3;
    public static final int FLAG_SWING_MAIN = 1 << 4;
    public static final int FLAG_SWING_OFF = 1 << 5;
    public static final int FLAG_HURT = 1 << 6;

    private static final int MAX_MISSING_PER_REQ = 256;
    private static final long SYNC_REQ_DEBOUNCE_NANOS = 250_000_000L; // 250 ms

    /**
     * Client feature toggle loaded from {@code config/goldleaf-net.properties} with JVM
     * system-property override ({@code -Dgoldleaf.net.enabled=true|false}).
     */
    public record ClientWireConfig(boolean enabled) {
        public static final String PROP_ENABLED = "goldleaf.net.enabled";
        public static final Path DEFAULT_CONFIG_PATH = Path.of("config", "goldleaf-net.properties");

        public static ClientWireConfig loadDefault() {
            return load(DEFAULT_CONFIG_PATH);
        }

        public static ClientWireConfig load(Path configPath) {
            boolean enabled = true;
            if (configPath != null && Files.isRegularFile(configPath)) {
                Properties props = new Properties();
                try (InputStream in = Files.newInputStream(configPath)) {
                    props.load(in);
                    String val = props.getProperty("enabled");
                    if (val != null && !val.isBlank()) {
                        enabled = Boolean.parseBoolean(val.trim());
                    }
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "[GoldLeaf-Net] Failed reading " + configPath + "; using defaults", e);
                }
            }
            String sysVal = System.getProperty(PROP_ENABLED);
            if (sysVal != null && !sysVal.isBlank()) {
                enabled = Boolean.parseBoolean(sysVal.trim());
            }
            return new ClientWireConfig(enabled);
        }
    }

    /**
     * Primitive-only sink implemented by {@link MinecraftGlEntV4Applier} so wave decoding
     * allocates zero per-record objects on the client main thread ({@code S-005}).
     */
    public interface EntitySink {
        void onCellAbsPos(int entityId, double x, double y, double z, boolean onGround, boolean swingMain, boolean hurt);

        void onPosDelta(
                int entityId,
                short dx,
                short dy,
                short dz,
                boolean hasRot,
                byte packedYaw,
                byte packedPitch,
                boolean hasHeadYaw,
                byte packedHeadYaw,
                boolean onGround,
                boolean swingMain,
                boolean swingOff,
                boolean hurt
        );

        void onRotAct(int entityId, boolean hasHeadYaw, byte packedHeadYaw, boolean swingMain, boolean swingOff, boolean hurt);

        void onVelocity(int entityId, double vx, double vy, double vz);

        void onBodyPacket(int entityId, int bodyKind, byte[] bodyBytes);

        void onWaypoint(long uuidMsb, long uuidLsb, int blockX, int blockZ);
    }

    /** Immutable telemetry snapshot for diagnostics and test verification. */
    public record TelemetrySnapshot(
            boolean negotiated,
            int negotiatedCaps,
            int dictEpoch,
            long wavesReceived,
            long recordsApplied,
            long waypointsApplied,
            long bodyRefsApplied,
            long dictSyncRequestsSent,
            long malformedFrames
    ) {
    }

    // Flat primitive 64K entity table (zero per-entity object allocations)
    private final boolean[] slotPresent = new boolean[DICT_SLOT_COUNT];
    private final int[] slotEntityId = new int[DICT_SLOT_COUNT];
    private final int[] slotEntityTypeId = new int[DICT_SLOT_COUNT];
    private final long[] slotUuidMsb = new long[DICT_SLOT_COUNT];
    private final long[] slotUuidLsb = new long[DICT_SLOT_COUNT];

    // Flat 16K body-dictionary table
    private final byte[][] bodyDictBytes = new byte[BODY_DICT_SLOT_COUNT][];
    private final byte[] bodyDictKind = new byte[BODY_DICT_SLOT_COUNT];

    // Reused bounded scratch arrays for missing-slot self-healing (S-002)
    private final int[] missingEntScratch = new int[MAX_MISSING_PER_REQ];
    private final int[] missingBodyScratch = new int[MAX_MISSING_PER_REQ];

    private volatile boolean negotiated;
    private volatile int negotiatedCaps;
    private volatile int dictEpoch = -1;
    private long lastEntSyncReqNanos;
    private long lastBodySyncReqNanos;

    private final AtomicLong wavesReceived = new AtomicLong();
    private final AtomicLong recordsApplied = new AtomicLong();
    private final AtomicLong waypointsApplied = new AtomicLong();
    private final AtomicLong bodyRefsApplied = new AtomicLong();
    private final AtomicLong dictSyncRequestsSent = new AtomicLong();
    private final AtomicLong malformedFrames = new AtomicLong();

    /** Builds the 6-byte {@code OP_HELLO} v4 client capability handshake payload. */
    public static byte[] buildHelloBytes() {
        return buildHelloBytes(DEFAULT_CLIENT_CAPS, DEFAULT_MAX_RECORDS_PER_WAVE);
    }

    public static byte[] buildHelloBytes(int capFlags, int maxRecordsPerWave) {
        int clamped = Math.max(64, Math.min(DICT_SLOT_COUNT, maxRecordsPerWave));
        int caps = capFlags & 0xFFFF;
        return new byte[]{
                OP_HELLO,
                PROTOCOL_VERSION,
                (byte) ((caps >>> 8) & 0xFF),
                (byte) (caps & 0xFF),
                (byte) ((clamped >>> 8) & 0xFF),
                (byte) (clamped & 0xFF)
        };
    }

    public static byte[] encodeSyncReq(byte opcode, int[] slots, int count) {
        int n = Math.min(count, 4096);
        byte[] out = new byte[4 + n * 2];
        out[0] = opcode;
        out[1] = PROTOCOL_VERSION;
        out[2] = (byte) ((n >>> 8) & 0xFF);
        out[3] = (byte) (n & 0xFF);
        int off = 4;
        for (int i = 0; i < n; i++) {
            int s = slots[i] & 0xFFFF;
            out[off] = (byte) ((s >>> 8) & 0xFF);
            out[off + 1] = (byte) (s & 0xFF);
            off += 2;
        }
        return out;
    }

    /**
     * Decodes and dispatches one inbound {@code goldleaf:ent_v4} frame. Must be called on the
     * client main thread (or single-threaded in unit tests) so dictionary tables and {@code sink}
     * updates are strictly ordered ({@code S-004}, {@code S-005}).
     *
     * @return number of entity/waypoint records applied, or {@code -1} if malformed
     */
    public int onPayloadReceived(
            byte[] frame,
            EntitySink sink,
            Consumer<byte[]> syncReqSenderOrNull
    ) {
        if (frame == null || frame.length < 2) {
            malformedFrames.incrementAndGet();
            return -1;
        }
        byte op = frame[0];
        return switch (op) {
            case OP_HELLO_ACK -> handleHelloAck(frame);
            case OP_DICT_SYNC_RESP -> handleDictSyncResp(frame);
            case OP_BODY_DICT_SYNC_RESP -> handleBodyDictSyncResp(frame);
            case OP_WAVE_CUBIC -> handleCubicWave(frame, sink, syncReqSenderOrNull);
            case OP_WAYPOINT_WAVE -> handleWaypointWave(frame, sink, syncReqSenderOrNull);
            default -> {
                malformedFrames.incrementAndGet();
                LOGGER.log(Level.WARNING, "[GoldLeaf-Net S-004] Unknown opcode 0x" + Integer.toHexString(op & 0xFF));
                yield -1;
            }
        };
    }

    private int handleHelloAck(byte[] frame) {
        if (frame.length < 8) {
            malformedFrames.incrementAndGet();
            return -1;
        }
        int caps = readU16BE(frame, 2);
        int serverEpoch = readIntBE(frame, 4);
        if (this.dictEpoch != -1 && this.dictEpoch != serverEpoch) {
            clearDictionaries();
        }
        this.negotiatedCaps = caps;
        this.dictEpoch = serverEpoch;
        this.negotiated = true;
        return 0;
    }

    private int handleDictSyncResp(byte[] frame) {
        if (frame.length < 8) {
            malformedFrames.incrementAndGet();
            return -1;
        }
        int serverEpoch = readIntBE(frame, 2);
        int count = readU16BE(frame, 6);
        int expectedLen = 8 + count * DICT_ENTRY_BYTES;
        if (frame.length < expectedLen) {
            malformedFrames.incrementAndGet();
            return -1;
        }
        if (this.dictEpoch != -1 && this.dictEpoch != serverEpoch) {
            clearDictionaries();
        }
        this.dictEpoch = serverEpoch;
        int off = 8;
        for (int i = 0; i < count; i++) {
            readAndInstallEntDictEntry(frame, off);
            off += DICT_ENTRY_BYTES;
        }
        return count;
    }

    private int handleBodyDictSyncResp(byte[] frame) {
        if (frame.length < 4) {
            malformedFrames.incrementAndGet();
            return -1;
        }
        int count = readU16BE(frame, 2);
        int off = 4;
        for (int i = 0; i < count; i++) {
            int nextOff = readAndInstallBodyDictEntry(frame, off, frame.length);
            if (nextOff < 0) {
                malformedFrames.incrementAndGet();
                return -1;
            }
            off = nextOff;
        }
        return count;
    }

    private int handleCubicWave(byte[] frame, EntitySink sink, Consumer<byte[]> syncReqSenderOrNull) {
        if (frame.length < WAVE_CUBIC_HEADER_BYTES || frame[1] != PROTOCOL_VERSION) {
            malformedFrames.incrementAndGet();
            return -1;
        }
        int cellCount = readU16BE(frame, 8);
        int off = WAVE_CUBIC_HEADER_BYTES;
        int applied = 0;
        int missingEntCount = 0;
        int missingBodyCount = 0;

        for (int c = 0; c < cellCount; c++) {
            if (off + CELL_BLOCK_HEADER_BYTES > frame.length) {
                malformedFrames.incrementAndGet();
                return -1;
            }
            int cx = readIntBE(frame, off);
            int cy = readIntBE(frame, off + 4);
            int cz = readIntBE(frame, off + 8);
            int nEntDict = readU16BE(frame, off + 12);
            int nBodyDict = readU16BE(frame, off + 14);
            int bodyDictBytesLen = readU16BE(frame, off + 16);
            int nAbs = readU16BE(frame, off + 18);
            int nFlat = readU16BE(frame, off + 20);
            int nRotAct = readU16BE(frame, off + 22);
            int nTiny = readU16BE(frame, off + 24);
            int nPosRot = readU16BE(frame, off + 26);
            int nFull = readU16BE(frame, off + 28);
            int nVelZero = readU16BE(frame, off + 30);
            int nVelQ6 = readU16BE(frame, off + 32);
            int nBodyRef = readU16BE(frame, off + 34);

            long blockBytes = (long) CELL_BLOCK_HEADER_BYTES
                    + (long) nEntDict * DICT_ENTRY_BYTES
                    + (long) bodyDictBytesLen
                    + (long) nAbs * LANE_CELL_ABS_BYTES
                    + (long) nFlat * LANE_POS_FLAT_BYTES
                    + (long) nRotAct * LANE_ROT_ACT_BYTES
                    + (long) nTiny * LANE_POS_TINY_BYTES
                    + (long) nPosRot * LANE_POS_ROT_BYTES
                    + (long) nFull * LANE_POS_FULL_BYTES
                    + (long) nVelZero * LANE_VEL_ZERO_BYTES
                    + (long) nVelQ6 * LANE_VEL_Q6_BYTES
                    + (long) nBodyRef * LANE_BODY_REF_BYTES;
            if (blockBytes < CELL_BLOCK_HEADER_BYTES || off + blockBytes > frame.length) {
                malformedFrames.incrementAndGet();
                return -1;
            }

            int p = off + CELL_BLOCK_HEADER_BYTES;

            // 1. Inline entity dictionary additions
            for (int i = 0; i < nEntDict; i++) {
                readAndInstallEntDictEntry(frame, p);
                p += DICT_ENTRY_BYTES;
            }

            // 2. Inline body dictionary additions
            int bodyDictEnd = p + bodyDictBytesLen;
            for (int i = 0; i < nBodyDict; i++) {
                int nextP = readAndInstallBodyDictEntry(frame, p, bodyDictEnd);
                if (nextP < 0) {
                    malformedFrames.incrementAndGet();
                    return -1;
                }
                p = nextP;
            }
            p = bodyDictEnd;

            double baseCellX = cx << CELL_SHIFT;
            double baseCellY = cy << CELL_SHIFT;
            double baseCellZ = cz << CELL_SHIFT;

            // 3. CELL_ABS_POS (7 B)
            for (int i = 0; i < nAbs; i++) {
                int slot = readU16BE(frame, p);
                if (slotPresent[slot]) {
                    long packed = readLong40BE(frame, p + 2);
                    int x13 = (int) ((packed >>> 27) & 0x1FFFL);
                    int y11 = (int) ((packed >>> 16) & 0x7FFL);
                    int z13 = (int) ((packed >>> 3) & 0x1FFFL);
                    int f3 = (int) (packed & 0x7L);
                    if (sink != null) {
                        sink.onCellAbsPos(
                                slotEntityId[slot],
                                baseCellX + (x13 / 256.0D),
                                baseCellY + (y11 / 64.0D),
                                baseCellZ + (z13 / 256.0D),
                                (f3 & 1) != 0,
                                (f3 & 2) != 0,
                                (f3 & 4) != 0
                        );
                    }
                    applied++;
                } else {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
                }
                p += LANE_CELL_ABS_BYTES;
            }

            // 4. POS_FLAT_XZ (5 B, dy == 0, onGround == true)
            for (int i = 0; i < nFlat; i++) {
                int slot = readU16BE(frame, p);
                if (slotPresent[slot]) {
                    int p24 = ((frame[p + 2] & 0xFF) << 16) | ((frame[p + 3] & 0xFF) << 8) | (frame[p + 4] & 0xFF);
                    short dx = (short) signExtend(p24 >>> 12, 12);
                    short dz = (short) signExtend(p24 & 0xFFF, 12);
                    if (sink != null) {
                        sink.onPosDelta(slotEntityId[slot], dx, (short) 0, dz, false, (byte) 0, (byte) 0, false, (byte) 0, true, false, false, false);
                    }
                    applied++;
                } else {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
                }
                p += LANE_POS_FLAT_BYTES;
            }

            // 5. ROT_ACT_ONLY (4 B)
            for (int i = 0; i < nRotAct; i++) {
                int slot = readU16BE(frame, p);
                if (slotPresent[slot]) {
                    byte headYaw = frame[p + 2];
                    int flags = frame[p + 3] & 0xFF;
                    if (sink != null) {
                        sink.onRotAct(
                                slotEntityId[slot],
                                (flags & FLAG_HAS_HEAD_YAW) != 0,
                                headYaw,
                                (flags & FLAG_SWING_MAIN) != 0,
                                (flags & FLAG_SWING_OFF) != 0,
                                (flags & FLAG_HURT) != 0
                        );
                    }
                    applied++;
                } else {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
                }
                p += LANE_ROT_ACT_BYTES;
            }

            // 6. POS_TINY (6 B)
            for (int i = 0; i < nTiny; i++) {
                int slot = readU16BE(frame, p);
                if (slotPresent[slot]) {
                    int packed = readIntBE(frame, p + 2);
                    short dx = (short) signExtend(packed >>> 21, 11);
                    short dy = (short) signExtend((packed >>> 12) & 0x1FF, 9);
                    short dz = (short) signExtend((packed >>> 1) & 0x7FF, 11);
                    boolean onGround = (packed & 1) != 0;
                    if (sink != null) {
                        sink.onPosDelta(slotEntityId[slot], dx, dy, dz, false, (byte) 0, (byte) 0, false, (byte) 0, onGround, false, false, false);
                    }
                    applied++;
                } else {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
                }
                p += LANE_POS_TINY_BYTES;
            }

            // 7. POS_ROT (8 B)
            for (int i = 0; i < nPosRot; i++) {
                int slot = readU16BE(frame, p);
                if (slotPresent[slot]) {
                    long packed = readLong48BE(frame, p + 2);
                    short dx = (short) signExtend((int) ((packed >>> 36) & 0xFFFL), 12);
                    short dy = (short) signExtend((int) ((packed >>> 26) & 0x3FFL), 10);
                    short dz = (short) signExtend((int) ((packed >>> 14) & 0xFFFL), 12);
                    byte yaw = (byte) (((packed >>> 8) & 0x3FL) << 2);
                    byte pitch = (byte) (((packed >>> 3) & 0x1FL) << 3);
                    int f3 = (int) (packed & 0x7L);
                    if (sink != null) {
                        sink.onPosDelta(
                                slotEntityId[slot],
                                dx, dy, dz,
                                true, yaw, pitch,
                                false, (byte) 0,
                                (f3 & 1) != 0,
                                (f3 & 2) != 0,
                                false,
                                (f3 & 4) != 0
                        );
                    }
                    applied++;
                } else {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
                }
                p += LANE_POS_ROT_BYTES;
            }

            // 8. POS_FULL (12 B)
            for (int i = 0; i < nFull; i++) {
                int slot = readU16BE(frame, p);
                if (slotPresent[slot]) {
                    int flags = frame[p + 2] & 0xFF;
                    byte headYaw = frame[p + 3];
                    short dx = (short) readU16BE(frame, p + 4);
                    short dy = (short) readU16BE(frame, p + 6);
                    short dz = (short) readU16BE(frame, p + 8);
                    byte yaw = frame[p + 10];
                    byte pitch = frame[p + 11];
                    if (sink != null) {
                        sink.onPosDelta(
                                slotEntityId[slot],
                                dx, dy, dz,
                                (flags & FLAG_HAS_ROT) != 0, yaw, pitch,
                                (flags & FLAG_HAS_HEAD_YAW) != 0, headYaw,
                                (flags & FLAG_ON_GROUND) != 0,
                                (flags & FLAG_SWING_MAIN) != 0,
                                (flags & FLAG_SWING_OFF) != 0,
                                (flags & FLAG_HURT) != 0
                        );
                    }
                    applied++;
                } else {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
                }
                p += LANE_POS_FULL_BYTES;
            }

            // 9. VEL_ZERO (2 B)
            for (int i = 0; i < nVelZero; i++) {
                int slot = readU16BE(frame, p);
                if (slotPresent[slot]) {
                    if (sink != null) {
                        sink.onVelocity(slotEntityId[slot], 0.0D, 0.0D, 0.0D);
                    }
                    applied++;
                } else {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
                }
                p += LANE_VEL_ZERO_BYTES;
            }

            // 10. VEL_Q6 (5 B)
            for (int i = 0; i < nVelQ6; i++) {
                int slot = readU16BE(frame, p);
                if (slotPresent[slot]) {
                    double vx = frame[p + 2] / 64.0D;
                    double vy = frame[p + 3] / 64.0D;
                    double vz = frame[p + 4] / 64.0D;
                    if (sink != null) {
                        sink.onVelocity(slotEntityId[slot], vx, vy, vz);
                    }
                    applied++;
                } else {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
                }
                p += LANE_VEL_Q6_BYTES;
            }

            // 11. BODY_REF (4 B)
            for (int i = 0; i < nBodyRef; i++) {
                int entSlot = readU16BE(frame, p);
                int bodyRef = readU16BE(frame, p + 2);
                int bodySlot = (bodyRef >>> 2) & BODY_DICT_SLOT_MASK;
                int kind2 = bodyRef & 3;
                if (!slotPresent[entSlot]) {
                    missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, entSlot);
                } else {
                    byte[] body = bodyDictBytes[bodySlot];
                    if (body == null || (bodyDictKind[bodySlot] & 3) != kind2) {
                        missingBodyCount = addUniqueMissing(missingBodyScratch, missingBodyCount, bodySlot);
                    } else {
                        if (sink != null) {
                            sink.onBodyPacket(slotEntityId[entSlot], kind2, body);
                        }
                        bodyRefsApplied.incrementAndGet();
                        applied++;
                    }
                }
                p += LANE_BODY_REF_BYTES;
            }

            off = p;
        }

        wavesReceived.incrementAndGet();
        recordsApplied.addAndGet(applied);
        maybeSendSyncRequests(missingEntCount, missingBodyCount, syncReqSenderOrNull);
        return applied;
    }

    private int handleWaypointWave(byte[] frame, EntitySink sink, Consumer<byte[]> syncReqSenderOrNull) {
        if (frame.length < WAYPOINT_WAVE_HEADER_BYTES || frame[1] != PROTOCOL_VERSION) {
            malformedFrames.incrementAndGet();
            return -1;
        }
        int anchorX = readIntBE(frame, 6);
        int anchorZ = readIntBE(frame, 10);
        int nDict = readU16BE(frame, 14);
        int nWp = readU16BE(frame, 16);
        long expectedLen = (long) WAYPOINT_WAVE_HEADER_BYTES
                + (long) nDict * DICT_ENTRY_BYTES
                + (long) nWp * LANE_WAYPOINT_BYTES;
        if (frame.length < expectedLen) {
            malformedFrames.incrementAndGet();
            return -1;
        }
        int p = WAYPOINT_WAVE_HEADER_BYTES;
        for (int i = 0; i < nDict; i++) {
            readAndInstallEntDictEntry(frame, p);
            p += DICT_ENTRY_BYTES;
        }
        int applied = 0;
        int missingEntCount = 0;
        for (int i = 0; i < nWp; i++) {
            int slot = readU16BE(frame, p);
            if (slotPresent[slot]) {
                int bx = anchorX + (short) readU16BE(frame, p + 2);
                int bz = anchorZ + (short) readU16BE(frame, p + 4);
                if (sink != null) {
                    sink.onWaypoint(slotUuidMsb[slot], slotUuidLsb[slot], bx, bz);
                }
                applied++;
            } else {
                missingEntCount = addUniqueMissing(missingEntScratch, missingEntCount, slot);
            }
            p += LANE_WAYPOINT_BYTES;
        }
        wavesReceived.incrementAndGet();
        waypointsApplied.addAndGet(applied);
        maybeSendSyncRequests(missingEntCount, 0, syncReqSenderOrNull);
        return applied;
    }

    private void maybeSendSyncRequests(int missingEntCount, int missingBodyCount, Consumer<byte[]> sender) {
        if (sender == null || (missingEntCount <= 0 && missingBodyCount <= 0)) {
            return;
        }
        long now = System.nanoTime();
        if (missingEntCount > 0 && (now - lastEntSyncReqNanos >= SYNC_REQ_DEBOUNCE_NANOS || lastEntSyncReqNanos == 0L)) {
            lastEntSyncReqNanos = now;
            sender.accept(encodeSyncReq(OP_DICT_SYNC_REQ, missingEntScratch, missingEntCount));
            dictSyncRequestsSent.incrementAndGet();
        }
        if (missingBodyCount > 0 && (now - lastBodySyncReqNanos >= SYNC_REQ_DEBOUNCE_NANOS || lastBodySyncReqNanos == 0L)) {
            lastBodySyncReqNanos = now;
            sender.accept(encodeSyncReq(OP_BODY_DICT_SYNC_REQ, missingBodyScratch, missingBodyCount));
            dictSyncRequestsSent.incrementAndGet();
        }
    }

    private void readAndInstallEntDictEntry(byte[] buf, int off) {
        int slot = readU16BE(buf, off) & DICT_SLOT_MASK;
        int eid = readIntBE(buf, off + 2);
        int typeId = readU16BE(buf, off + 6);
        long msb = readLong64BE(buf, off + 8);
        long lsb = readLong64BE(buf, off + 16);
        slotEntityId[slot] = eid;
        slotEntityTypeId[slot] = typeId;
        slotUuidMsb[slot] = msb;
        slotUuidLsb[slot] = lsb;
        slotPresent[slot] = true;
    }

    private int readAndInstallBodyDictEntry(byte[] buf, int off, int limit) {
        if (off + 4 > limit) {
            return -1;
        }
        int bodyRef = readU16BE(buf, off);
        int len = readU16BE(buf, off + 2);
        if (len <= 0 || len > MAX_BODY_DICT_PAYLOAD_BYTES || off + 4 + len > limit) {
            return -1;
        }
        int bodySlot = (bodyRef >>> 2) & BODY_DICT_SLOT_MASK;
        int kind2 = bodyRef & 3;
        bodyDictBytes[bodySlot] = Arrays.copyOfRange(buf, off + 4, off + 4 + len);
        bodyDictKind[bodySlot] = (byte) kind2;
        return off + 4 + len;
    }

    private static int addUniqueMissing(int[] arr, int count, int value) {
        if (count >= arr.length) {
            return count;
        }
        for (int i = 0; i < count; i++) {
            if (arr[i] == value) {
                return count;
            }
        }
        arr[count] = value;
        return count + 1;
    }

    /** Clears all client dictionary state on disconnect or server switch ({@code S-002}). */
    public void onDisconnect() {
        negotiated = false;
        negotiatedCaps = 0;
        dictEpoch = -1;
        lastEntSyncReqNanos = 0L;
        lastBodySyncReqNanos = 0L;
        clearDictionaries();
    }

    private void clearDictionaries() {
        Arrays.fill(slotPresent, false);
        Arrays.fill(slotEntityId, 0);
        Arrays.fill(slotEntityTypeId, 0);
        Arrays.fill(slotUuidMsb, 0L);
        Arrays.fill(slotUuidLsb, 0L);
        Arrays.fill(bodyDictBytes, null);
        Arrays.fill(bodyDictKind, (byte) 0);
    }

    public boolean isNegotiated() {
        return negotiated;
    }

    public boolean hasEntitySlot(int slot16) {
        return slotPresent[slot16 & DICT_SLOT_MASK];
    }

    public int entityIdForSlot(int slot16) {
        return slotEntityId[slot16 & DICT_SLOT_MASK];
    }

    public TelemetrySnapshot snapshotTelemetry() {
        return new TelemetrySnapshot(
                negotiated,
                negotiatedCaps,
                dictEpoch,
                wavesReceived.get(),
                recordsApplied.get(),
                waypointsApplied.get(),
                bodyRefsApplied.get(),
                dictSyncRequestsSent.get(),
                malformedFrames.get()
        );
    }

    private static int readU16BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static long readLong40BE(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 32)
                | ((long) (b[off + 1] & 0xFF) << 24)
                | ((long) (b[off + 2] & 0xFF) << 16)
                | ((long) (b[off + 3] & 0xFF) << 8)
                | (long) (b[off + 4] & 0xFF);
    }

    private static long readLong48BE(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 40)
                | ((long) (b[off + 1] & 0xFF) << 32)
                | ((long) (b[off + 2] & 0xFF) << 24)
                | ((long) (b[off + 3] & 0xFF) << 16)
                | ((long) (b[off + 4] & 0xFF) << 8)
                | (long) (b[off + 5] & 0xFF);
    }

    private static long readLong64BE(byte[] b, int off) {
        return ((long) readIntBE(b, off) << 32) | (readIntBE(b, off + 4) & 0xFFFFFFFFL);
    }

    private static int signExtend(int value, int bits) {
        int shift = 32 - bits;
        return (value << shift) >> shift;
    }
}
