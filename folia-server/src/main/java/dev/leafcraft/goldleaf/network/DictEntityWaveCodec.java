package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.zip.Adler32;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Empirically optimized zero-decompression 64K entity-dictionary + 16K body-dictionary + 2-pass
 * cubic-cell SoA wire codec ({@code GL_ENT_V4}, canonical channel {@code goldleaf:ent_v4} with
 * legacy alias {@code leafanvil:gl_ent_v1}, {@code goldleaf-ADR-063}).
 *
 * <p>Covers both dominant Minecraft 26.3 entity wire families with zero decompression and {@code O(1)}
 * fixed-stride random access:</p>
 * <ul>
 *   <li><b>Spatial Cell-Relative SoA Lanes ({@code 32x32x32} cubic cells, {@link #OP_WAVE_CUBIC}):</b>
 *       Handles {@code VecDelta.Stepped} ({@code 97.4%} of live moves) and {@code VecDelta.Linear},
 *       packing flat {@code dy == 0} moves ({@code 87.8%} of moves) into {@value #LANE_POS_FLAT_BYTES} B
 *       {@code POS_FLAT_XZ}, {@code 40.4 B} {@code ENTITY_POSITION_SYNC} into {@value #LANE_CELL_ABS_BYTES} B
 *       {@code CELL_ABS_POS} ({@code 3.9 mm} precision), zero velocities into {@value #LANE_VEL_ZERO_BYTES} B
 *       {@code VEL_ZERO}, and non-zero velocities into {@value #LANE_VEL_Q6_BYTES} B {@code VEL_Q6}.</li>
 *   <li><b>Orderless Payload-Body Dictionary ({@link OrderlessBodyDict}, 16,384 slots):</b>
 *       Frequency-guarded content-addressed dictionary collapsing repeating {@code UPDATE_ATTRIBUTES},
 *       {@code SET_EQUIPMENT}, and {@code SET_ENTITY_DATA} payloads into {@value #LANE_BODY_REF_BYTES} B
 *       {@code BODY_REF} records ({@code 0 B} inline definitions once warmed).</li>
 *   <li><b>Compact Waypoint Waves ({@link #OP_WAYPOINT_WAVE}):</b>
 *       Replaces {@code 48.7 B} {@code ClientboundTrackedWaypointPacket} with {@value #LANE_WAYPOINT_BYTES} B
 *       region-anchored records ({@code -88%}).</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-063, leafanvil-ADR-003, goldleaf-ADR-005, goldleaf-ADR-051
 * @trace S-001, S-002, S-004, S-005, F-001
 */
public final class DictEntityWaveCodec {

    private static final Logger LOGGER = LoggerFactory.getLogger(DictEntityWaveCodec.class);

    public static final String CHANNEL = "goldleaf:ent_v4";
    public static final Identifier CHANNEL_ID = Identifier.parse(CHANNEL);
    public static final String LEGACY_CHANNEL = "leafanvil:gl_ent_v1";
    public static final Identifier LEGACY_CHANNEL_ID = Identifier.parse(LEGACY_CHANNEL);

    public static boolean isAcceptedChannel(final @Nullable String channel) {
        return CHANNEL.equals(channel) || LEGACY_CHANNEL.equals(channel);
    }

    public static Identifier resolveChannelId(final @Nullable String channel) {
        return LEGACY_CHANNEL.equals(channel) ? LEGACY_CHANNEL_ID : CHANNEL_ID;
    }
    public static final byte PROTOCOL_VERSION_V1 = 1;
    public static final byte PROTOCOL_VERSION_V2 = 2;
    public static final byte PROTOCOL_VERSION_V3 = 3;
    public static final byte PROTOCOL_VERSION = 4;

    // Negotiated wire capabilities (u16 bitmask)
    public static final int CAP_DENSE_LANES = 1 << 0;
    public static final int CAP_PROXY_SAFE_STORED_ZLIB = 1 << 1;
    public static final int CAP_VARINT_ZERO_BYPASS = 1 << 2;
    public static final int CAP_CUBIC_CELL_WAVES = 1 << 3;
    public static final int CAP_BODY_DICT_AND_WAYPOINTS = 1 << 4;
    public static final int ALL_CAPS =
        CAP_DENSE_LANES | CAP_PROXY_SAFE_STORED_ZLIB | CAP_VARINT_ZERO_BYPASS
            | CAP_CUBIC_CELL_WAVES | CAP_BODY_DICT_AND_WAYPOINTS;

    // Protocol opcodes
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

    // 64K entity dictionary + 16K body dictionary geometry
    public static final int DICT_SLOT_COUNT = 65_536;
    public static final int DICT_SLOT_MASK = DICT_SLOT_COUNT - 1;
    public static final int DICT_ENTRY_BYTES = 24;
    public static final int BODY_DICT_SLOT_COUNT = 16_384;
    public static final int BODY_DICT_SLOT_MASK = BODY_DICT_SLOT_COUNT - 1;
    public static final int MAX_BODY_DICT_PAYLOAD_BYTES = 1024;
    public static final int DEFAULT_MAX_RECORDS_PER_WAVE = 4096;

    // Body dictionary packet kinds (packed into low 2 bits of bodyRef16 = (slot14 << 2) | kind2)
    public static final int BODY_KIND_ATTRIBUTES = 0;
    public static final int BODY_KIND_EQUIPMENT = 1;
    public static final int BODY_KIND_ENTITY_DATA = 2;

    // Cubic cell geometry: 32x32x32 blocks (shift = 5)
    public static final int CELL_SHIFT = 5;
    public static final int CUBIC_RANGE_CELLS = 2;

    // Fixed headers & O(1) lane strides
    public static final int HELLO_V1_WIRE_BYTES = 4;
    public static final int HELLO_V2_WIRE_BYTES = 6;
    public static final int HELLO_ACK_WIRE_BYTES = 8;
    public static final int WAVE_CUBIC_HEADER_BYTES = 10; // [op:1][ver:1][flags:2][tickId:4][cellCount:2]
    // [cx:4][cy:4][cz:4][nEntDict:2][nBodyDict:2][bodyDictBytes:2][nAbs:2][nFlatXZ:2][nRotAct:2][nTiny:2][nPosRot:2][nFull:2][nVelZero:2][nVelQ6:2][nBodyRef:2] = 36 B
    public static final int CELL_BLOCK_HEADER_BYTES = 36;
    public static final int LANE_CELL_ABS_BYTES = 7;  // [slot16:2][x13|y11|z13|flags3:5] (3.9 mm precision!)
    public static final int LANE_POS_FLAT_BYTES = 5;  // [slot16:2][dx12|dz12:3] (87.8% dy==0 moves!)
    public static final int LANE_ROT_ACT_BYTES = 4;   // [slot16:2][headYaw:1][flags:1]
    public static final int LANE_POS_TINY_BYTES = 6;  // [slot16:2][dx11|dy9|dz11|onGround1:4]
    public static final int LANE_POS_ROT_BYTES = 8;   // [slot16:2][dx12|dy10|dz12|yaw6|pitch5|flags3:6]
    public static final int LANE_POS_FULL_BYTES = 12; // [slot16:2][flags:1][headYaw:1][dx:2][dy:2][dz:2][yaw:1][pitch:1]
    public static final int LANE_VEL_ZERO_BYTES = 2;  // [slot16:2] (12.1% zero velocity!)
    public static final int LANE_VEL_Q6_BYTES = 5;    // [slot16:2][vx8|vy8|vz8:3] (1/64 b/tick)
    public static final int LANE_BODY_REF_BYTES = 4;  // [slot16:2][bodySlot14|kind2:2]

    // Waypoint wave layout: [op:1][ver:1][tickId:4][anchorX:4][anchorZ:4][nDictAdd:2][nWaypoints:2] = 18 B
    public static final int WAYPOINT_WAVE_HEADER_BYTES = 18;
    public static final int LANE_WAYPOINT_BYTES = 6;  // [slot16:2][relBlockX16:2][relBlockZ16:2]

    // Record flags
    public static final int FLAG_HAS_POS = 1 << 0;
    public static final int FLAG_HAS_ROT = 1 << 1;
    public static final int FLAG_HAS_HEAD_YAW = 1 << 2;
    public static final int FLAG_ON_GROUND = 1 << 3;
    public static final int FLAG_SWING_MAIN = 1 << 4;
    public static final int FLAG_SWING_OFF = 1 << 5;
    public static final int FLAG_HURT = 1 << 6;
    public static final int FLAG_HAS_VEL = 1 << 7;
    public static final int FLAG_HAS_ABS_POS = 1 << 8;

    private static final int TINY_XZ_MIN = -1024;
    private static final int TINY_XZ_MAX = 1023;
    private static final int TINY_Y_MIN = -256;
    private static final int TINY_Y_MAX = 255;

    private static final int FLAT_XZ_MIN = -2048;
    private static final int FLAT_XZ_MAX = 2047;

    private static final int ROT_XZ_MIN = -2048;
    private static final int ROT_XZ_MAX = 2047;
    private static final int ROT_Y_MIN = -512;
    private static final int ROT_Y_MAX = 511;

    private static final int INITIAL_RESIDENT_HITS = 4;
    private static final int MAX_RESIDENT_HITS = 1024;
    private static final short[] FULL_RESYNC_SENTINEL = new short[0];

    /** Immutable entry in the server-wide 64K lock-free orderless entity dictionary. */
    public record DictSlotEntry(
        int slot16,
        int tag4,
        int entityId,
        int entityTypeId,
        long uuidMsb,
        long uuidLsb
    ) {
    }

    /** Immutable entry in the server-wide 16K lock-free orderless payload-body dictionary. */
    public record BodyDictEntry(
        int slot14,
        int kind2,
        int bodyRef16,
        int hash32,
        byte[] bodyBytes
    ) {
        public boolean matches(final int kind, final int hash, final byte[] buf, final int off, final int len) {
            return this.kind2 == kind
                && this.hash32 == hash
                && this.bodyBytes.length == len
                && Arrays.equals(this.bodyBytes, 0, len, buf, off, off + len);
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof BodyDictEntry other)) {
                return false;
            }
            return this.slot14 == other.slot14
                && this.kind2 == other.kind2
                && this.bodyRef16 == other.bodyRef16
                && this.hash32 == other.hash32
                && Arrays.equals(this.bodyBytes, other.bodyBytes);
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(this.slot14);
            result = 31 * result + Integer.hashCode(this.kind2);
            result = 31 * result + Integer.hashCode(this.bodyRef16);
            result = 31 * result + Integer.hashCode(this.hash32);
            result = 31 * result + Arrays.hashCode(this.bodyBytes);
            return result;
        }

        @Override
        public String toString() {
            return "BodyDictEntry[slot14=" + this.slot14
                + ", kind2=" + this.kind2
                + ", bodyRef16=" + this.bodyRef16
                + ", hash32=" + this.hash32
                + ", bodyBytesLen=" + (this.bodyBytes != null ? this.bodyBytes.length : 0) + "]";
        }
    }

    /**
     * Lock-free 64K 4-way associative orderless atomic entity dictionary with explicit despawn
     * removal, coarse stale-timestamp eviction, and frequency-gated replacement ({@code S-002}, {@code F-001}).
     */
    public static final class OrderlessAtomicEntityDict {
        private static final int ASSOCIATIVITY = 4;
        private static final int STALE_RESIDENT_COARSE_SECS = 30; // ~32s (System.nanoTime() >>> 30)

        private final AtomicReferenceArray<DictSlotEntry> slots = new AtomicReferenceArray<>(DICT_SLOT_COUNT);
        private final AtomicIntegerArray hitCounts = new AtomicIntegerArray(DICT_SLOT_COUNT);
        private final AtomicIntegerArray lastTouchSec = new AtomicIntegerArray(DICT_SLOT_COUNT);
        private final AtomicIntegerArray challengerIds = new AtomicIntegerArray(DICT_SLOT_COUNT);
        private final AtomicIntegerArray challengerHits = new AtomicIntegerArray(DICT_SLOT_COUNT);
        private final AtomicInteger epoch = new AtomicInteger(1);
        private final AtomicLong evictionCount = new AtomicLong();
        private final AtomicLong missFallbackCount = new AtomicLong();

        public int epoch() {
            return this.epoch.get();
        }

        public long evictionCount() {
            return this.evictionCount.get();
        }

        public long missFallbackCount() {
            return this.missFallbackCount.get();
        }

        public static int currentCoarseSec() {
            return (int) (System.nanoTime() >>> 30);
        }

        public static int mixEntityId(final int entityId) {
            int h = entityId * 0x9E3779B9;
            h ^= h >>> 16;
            h *= 0x85EBCA6B;
            h ^= h >>> 13;
            h *= 0xC2B2AE35;
            h ^= h >>> 16;
            return h;
        }

        public static int primarySlot16(final int hash32) {
            return hash32 & DICT_SLOT_MASK;
        }

        public static int secondarySlot16(final int hash32) {
            final int primary = hash32 & DICT_SLOT_MASK;
            final int step = ((hash32 >>> 16) & DICT_SLOT_MASK) | 1;
            return (primary ^ step) & DICT_SLOT_MASK;
        }

        public static int probeSlot16(final int hash32, final int way) {
            final int primary = hash32 & DICT_SLOT_MASK;
            return switch (way) {
                case 0 -> primary;
                case 1 -> (primary ^ (((hash32 >>> 16) & DICT_SLOT_MASK) | 1)) & DICT_SLOT_MASK;
                case 2 -> (primary + (((hash32 >>> 11) & DICT_SLOT_MASK) | 1)) & DICT_SLOT_MASK;
                default -> (primary + ((((hash32 >>> 5) ^ 0x5A5A) & DICT_SLOT_MASK) | 1)) & DICT_SLOT_MASK;
            };
        }

        public @Nullable DictSlotEntry getSlot(final int slot16) {
            return this.slots.get(slot16 & DICT_SLOT_MASK);
        }

        /**
         * Immediately frees the slot held by a despawned or dormant entity ({@code S-002}, {@code F-001}).
         * Lock-free CAS guarantees safe concurrent execution across Folia region threads.
         */
        public boolean removeEntity(final int entityId) {
            final int h = mixEntityId(entityId);
            boolean removed = false;
            for (int w = 0; w < ASSOCIATIVITY; w++) {
                final int s = probeSlot16(h, w);
                final DictSlotEntry e = this.slots.get(s);
                if (e != null && e.entityId() == entityId) {
                    if (this.slots.compareAndSet(s, e, null)) {
                        this.hitCounts.lazySet(s, 0);
                        this.lastTouchSec.lazySet(s, 0);
                        this.challengerIds.lazySet(s, 0);
                        this.challengerHits.lazySet(s, 0);
                        removed = true;
                    }
                }
            }
            return removed;
        }

        public @Nullable DictSlotEntry getOrInsert(final Entity entity, final boolean[] newlyInsertedOut) {
            return this.getOrInsert(entity, newlyInsertedOut, currentCoarseSec());
        }

        @Nullable DictSlotEntry getOrInsert(
            final Entity entity,
            final boolean[] newlyInsertedOut,
            final int nowSec
        ) {
            final int entityId = entity.getId();
            final int h = mixEntityId(entityId);
            int emptySlot = -1;
            int victimSlot = -1;
            DictSlotEntry victim = null;
            int victimEffectiveHits = Integer.MAX_VALUE;

            for (int w = 0; w < ASSOCIATIVITY; w++) {
                final int s = probeSlot16(h, w);
                final DictSlotEntry e = this.slots.get(s);
                if (e != null && e.entityId() == entityId) {
                    final int hits = this.hitCounts.get(s);
                    if (hits < MAX_RESIDENT_HITS) {
                        this.hitCounts.lazySet(s, hits + 1);
                    }
                    this.lastTouchSec.lazySet(s, nowSec);
                    newlyInsertedOut[0] = false;
                    return e;
                }
                if (e == null) {
                    if (emptySlot < 0) {
                        emptySlot = s;
                    }
                } else {
                    final int age = nowSec - this.lastTouchSec.get(s);
                    final int effHits = (age >= STALE_RESIDENT_COARSE_SECS || age < -STALE_RESIDENT_COARSE_SECS)
                        ? 0
                        : this.hitCounts.get(s);
                    if (effHits < victimEffectiveHits) {
                        victimEffectiveHits = effHits;
                        victimSlot = s;
                        victim = e;
                    }
                }
            }

            if (emptySlot >= 0) {
                final DictSlotEntry fresh = buildEntry(emptySlot, 1, entity);
                if (this.slots.compareAndSet(emptySlot, null, fresh)) {
                    this.hitCounts.lazySet(emptySlot, INITIAL_RESIDENT_HITS);
                    this.lastTouchSec.lazySet(emptySlot, nowSec);
                    this.challengerIds.lazySet(emptySlot, 0);
                    this.challengerHits.lazySet(emptySlot, 0);
                    newlyInsertedOut[0] = true;
                    return fresh;
                }
                final DictSlotEntry raced = this.slots.get(emptySlot);
                if (raced != null && raced.entityId() == entityId) {
                    this.lastTouchSec.lazySet(emptySlot, nowSec);
                    newlyInsertedOut[0] = false;
                    return raced;
                }
            }

            if (victimSlot < 0) {
                this.missFallbackCount.incrementAndGet();
                newlyInsertedOut[0] = false;
                return null;
            }
            if (victimEffectiveHits > 1) {
                this.hitCounts.lazySet(victimSlot, victimEffectiveHits - 1);
            }
            final int prevChalId = this.challengerIds.get(victimSlot);
            final int chalHits;
            if (victimEffectiveHits == 0) {
                chalHits = 1;
            } else if (prevChalId == entityId) {
                chalHits = this.challengerHits.incrementAndGet(victimSlot);
            } else {
                this.challengerIds.lazySet(victimSlot, entityId);
                this.challengerHits.lazySet(victimSlot, 1);
                chalHits = 1;
            }
            if (chalHits < victimEffectiveHits) {
                this.missFallbackCount.incrementAndGet();
                newlyInsertedOut[0] = false;
                return null;
            }
            final int nextTag = victim == null ? 1 : ((victim.tag4() % 15) + 1);
            final DictSlotEntry promoted = buildEntry(victimSlot, nextTag, entity);
            if (this.slots.compareAndSet(victimSlot, victim, promoted)) {
                this.hitCounts.lazySet(victimSlot, Math.max(INITIAL_RESIDENT_HITS, chalHits));
                this.lastTouchSec.lazySet(victimSlot, nowSec);
                this.challengerIds.lazySet(victimSlot, 0);
                this.challengerHits.lazySet(victimSlot, 0);
                this.evictionCount.incrementAndGet();
                newlyInsertedOut[0] = true;
                return promoted;
            }
            this.missFallbackCount.incrementAndGet();
            newlyInsertedOut[0] = false;
            return null;
        }

        @SuppressWarnings("java:S2583") // Entity#getUUID() is @NullMarked but may return null on test mocks
        private static DictSlotEntry buildEntry(final int slot16, final int tag4, final Entity entity) {
            int typeId = 0;
            try {
                if (entity.getType() != null) {
                    typeId = BuiltInRegistries.ENTITY_TYPE.getId(entity.getType());
                }
            } catch (final Throwable ignored) {
                typeId = 0;
            }
            final UUID uuid = entity.getUUID();
            final long msb = uuid != null ? uuid.getMostSignificantBits() : 0L;
            final long lsb = uuid != null ? uuid.getLeastSignificantBits() : 0L;
            return new DictSlotEntry(slot16 & DICT_SLOT_MASK, tag4, entity.getId(), typeId & 0xFFFF, msb, lsb);
        }

        public byte @Nullable [] encodeSyncResponse(final short @Nullable [] requestedSlots) {
            final int cap = (requestedSlots == null || requestedSlots.length == 0)
                ? 4096
                : Math.min(4096, requestedSlots.length);
            final DictSlotEntry[] found = new DictSlotEntry[cap];
            int count = 0;
            if (requestedSlots == null || requestedSlots.length == 0) {
                for (int i = 0; i < DICT_SLOT_COUNT && count < cap; i++) {
                    final DictSlotEntry e = this.slots.get(i);
                    if (e != null) {
                        found[count++] = e;
                    }
                }
            } else {
                for (final short s : requestedSlots) {
                    final DictSlotEntry e = this.slots.get(s & DICT_SLOT_MASK);
                    if (e != null && count < cap) {
                        found[count++] = e;
                    }
                }
            }
            if (count == 0) {
                return null;
            }
            final int curEpoch = this.epoch.get();
            final byte[] resp = new byte[8 + count * DICT_ENTRY_BYTES];
            resp[0] = OP_DICT_SYNC_RESP;
            resp[1] = PROTOCOL_VERSION;
            writeIntBE(resp, 2, curEpoch);
            resp[6] = (byte) ((count >>> 8) & 0xFF);
            resp[7] = (byte) (count & 0xFF);
            int off = 8;
            for (int i = 0; i < count; i++) {
                writeDictEntry(resp, off, found[i]);
                off += DICT_ENTRY_BYTES;
            }
            return resp;
        }

        public void clear() {
            for (int i = 0; i < DICT_SLOT_COUNT; i++) {
                this.slots.set(i, null);
                this.hitCounts.set(i, 0);
                this.lastTouchSec.set(i, 0);
                this.challengerIds.set(i, 0);
                this.challengerHits.set(i, 0);
            }
            this.evictionCount.set(0L);
            this.missFallbackCount.set(0L);
            this.epoch.incrementAndGet();
        }
    }

    /**
     * Lock-free 16K ({@value #BODY_DICT_SLOT_COUNT}-slot) content-addressed orderless dictionary
     * for repeating entity-state packet bodies ({@code UPDATE_ATTRIBUTES}, {@code SET_EQUIPMENT},
     * {@code SET_ENTITY_DATA}) with frequency-gated non-thrashing replacement ({@code LCA_NET_V1}
     * {@code ODCT} pattern).
     */
    public static final class OrderlessBodyDict {
        private final AtomicReferenceArray<BodyDictEntry> slots = new AtomicReferenceArray<>(BODY_DICT_SLOT_COUNT);
        private final AtomicIntegerArray hitCounts = new AtomicIntegerArray(BODY_DICT_SLOT_COUNT);
        private final AtomicIntegerArray challengerHashes = new AtomicIntegerArray(BODY_DICT_SLOT_COUNT);
        private final AtomicIntegerArray challengerHits = new AtomicIntegerArray(BODY_DICT_SLOT_COUNT);
        private final AtomicLong evictionCount = new AtomicLong();

        public long evictionCount() {
            return this.evictionCount.get();
        }

        public static int hashBody(final int kind2, final byte[] buf, final int off, final int len) {
            int h = 0x811C9DC5 ^ (kind2 & 3);
            for (int i = 0; i < len; i++) {
                h ^= (buf[off + i] & 0xFF);
                h *= 0x01000193;
            }
            h ^= h >>> 16;
            h *= 0x85EBCA6B;
            h ^= h >>> 13;
            return h;
        }

        public static int packBodyRef16(final int slot14, final int kind2) {
            return ((slot14 & BODY_DICT_SLOT_MASK) << 2) | (kind2 & 3);
        }

        public static int unpackBodySlot14(final int bodyRef16) {
            return (bodyRef16 >>> 2) & BODY_DICT_SLOT_MASK;
        }

        public static int unpackBodyKind2(final int bodyRef16) {
            return bodyRef16 & 3;
        }

        public @Nullable BodyDictEntry getSlot(final int slot14) {
            return this.slots.get(slot14 & BODY_DICT_SLOT_MASK);
        }

        public @Nullable BodyDictEntry getOrInsert(
            final int kind2,
            final byte[] buf,
            final int off,
            final int len,
            final boolean[] newlyInsertedOut
        ) {
            if (len <= 0 || len > MAX_BODY_DICT_PAYLOAD_BYTES) {
                newlyInsertedOut[0] = false;
                return null;
            }
            final int h = hashBody(kind2, buf, off, len);
            final int s0 = h & BODY_DICT_SLOT_MASK;
            final BodyDictEntry e0 = this.slots.get(s0);
            if (e0 != null && e0.matches(kind2, h, buf, off, len)) {
                final int hits = this.hitCounts.get(s0);
                if (hits < MAX_RESIDENT_HITS) {
                    this.hitCounts.lazySet(s0, hits + 1);
                }
                newlyInsertedOut[0] = false;
                return e0;
            }
            final int s1 = (s0 ^ (((h >>> 14) & BODY_DICT_SLOT_MASK) | 1)) & BODY_DICT_SLOT_MASK;
            final BodyDictEntry e1 = this.slots.get(s1);
            if (e1 != null && e1.matches(kind2, h, buf, off, len)) {
                final int hits = this.hitCounts.get(s1);
                if (hits < MAX_RESIDENT_HITS) {
                    this.hitCounts.lazySet(s1, hits + 1);
                }
                newlyInsertedOut[0] = false;
                return e1;
            }
            if (e0 == null || e1 == null) {
                final int targetSlot = e0 == null ? s0 : s1;
                final byte[] copy = Arrays.copyOfRange(buf, off, off + len);
                final BodyDictEntry fresh = new BodyDictEntry(targetSlot, kind2 & 3, packBodyRef16(targetSlot, kind2), h, copy);
                if (this.slots.compareAndSet(targetSlot, null, fresh)) {
                    this.hitCounts.lazySet(targetSlot, INITIAL_RESIDENT_HITS);
                    this.challengerHashes.lazySet(targetSlot, 0);
                    this.challengerHits.lazySet(targetSlot, 0);
                    newlyInsertedOut[0] = true;
                    return fresh;
                }
                final BodyDictEntry raced = this.slots.get(targetSlot);
                if (raced != null && raced.matches(kind2, h, buf, off, len)) {
                    newlyInsertedOut[0] = false;
                    return raced;
                }
            }
            final int h0 = this.hitCounts.get(s0);
            final int h1 = this.hitCounts.get(s1);
            final int victimSlot = h0 <= h1 ? s0 : s1;
            final BodyDictEntry victim = victimSlot == s0 ? e0 : e1;
            final int victimHits = Math.min(h0, h1);
            if (victimHits > 1) {
                this.hitCounts.lazySet(victimSlot, victimHits - 1);
            }
            final int prevChalHash = this.challengerHashes.get(victimSlot);
            final int chalHits;
            if (prevChalHash == h) {
                chalHits = this.challengerHits.incrementAndGet(victimSlot);
            } else {
                this.challengerHashes.lazySet(victimSlot, h);
                this.challengerHits.lazySet(victimSlot, 1);
                chalHits = 1;
            }
            if (chalHits < victimHits) {
                newlyInsertedOut[0] = false;
                return null;
            }
            final byte[] copy = Arrays.copyOfRange(buf, off, off + len);
            final BodyDictEntry promoted = new BodyDictEntry(victimSlot, kind2 & 3, packBodyRef16(victimSlot, kind2), h, copy);
            if (this.slots.compareAndSet(victimSlot, victim, promoted)) {
                this.hitCounts.lazySet(victimSlot, Math.max(INITIAL_RESIDENT_HITS, chalHits));
                this.challengerHashes.lazySet(victimSlot, 0);
                this.challengerHits.lazySet(victimSlot, 0);
                this.evictionCount.incrementAndGet();
                newlyInsertedOut[0] = true;
                return promoted;
            }
            newlyInsertedOut[0] = false;
            return null;
        }

        public byte @Nullable [] encodeSyncResponse(final short @Nullable [] requestedSlots) {
            final int cap = (requestedSlots == null || requestedSlots.length == 0)
                ? 2048
                : Math.min(2048, requestedSlots.length);
            final BodyDictEntry[] found = new BodyDictEntry[cap];
            int count = 0;
            int totalBodyBytes = 0;
            if (requestedSlots == null || requestedSlots.length == 0) {
                for (int i = 0; i < BODY_DICT_SLOT_COUNT && count < cap; i++) {
                    final BodyDictEntry e = this.slots.get(i);
                    if (e != null) {
                        found[count++] = e;
                        totalBodyBytes += 4 + e.bodyBytes().length;
                    }
                }
            } else {
                for (final short s : requestedSlots) {
                    final BodyDictEntry e = this.slots.get(s & BODY_DICT_SLOT_MASK);
                    if (e != null && count < cap) {
                        found[count++] = e;
                        totalBodyBytes += 4 + e.bodyBytes().length;
                    }
                }
            }
            if (count == 0) {
                return null;
            }
            final byte[] resp = new byte[4 + totalBodyBytes];
            resp[0] = OP_BODY_DICT_SYNC_RESP;
            resp[1] = PROTOCOL_VERSION;
            resp[2] = (byte) ((count >>> 8) & 0xFF);
            resp[3] = (byte) (count & 0xFF);
            int off = 4;
            for (int i = 0; i < count; i++) {
                off = writeBodyDictEntry(resp, off, found[i]);
            }
            return resp;
        }

        public void clear() {
            for (int i = 0; i < BODY_DICT_SLOT_COUNT; i++) {
                this.slots.set(i, null);
                this.hitCounts.set(i, 0);
                this.challengerHashes.set(i, 0);
                this.challengerHits.set(i, 0);
            }
            this.evictionCount.set(0L);
        }
    }

    static int writeBodyDictEntry(final byte[] out, final int off, final BodyDictEntry e) {
        final int ref = e.bodyRef16();
        final int len = e.bodyBytes().length;
        out[off] = (byte) ((ref >>> 8) & 0xFF);
        out[off + 1] = (byte) (ref & 0xFF);
        out[off + 2] = (byte) ((len >>> 8) & 0xFF);
        out[off + 3] = (byte) (len & 0xFF);
        System.arraycopy(e.bodyBytes(), 0, out, off + 4, len);
        return off + 4 + len;
    }

    static void writeDictEntry(final byte[] out, final int off, final DictSlotEntry e) {
        final int slot = e.slot16();
        final int eid = e.entityId();
        final int typeId = e.entityTypeId();
        final long msb = e.uuidMsb();
        final long lsb = e.uuidLsb();
        out[off] = (byte) ((slot >>> 8) & 0xFF);
        out[off + 1] = (byte) (slot & 0xFF);
        writeIntBE(out, off + 2, eid);
        out[off + 6] = (byte) ((typeId >>> 8) & 0xFF);
        out[off + 7] = (byte) (typeId & 0xFF);
        for (int b = 7; b >= 0; b--) {
            out[off + 8 + (7 - b)] = (byte) ((msb >>> (b * 8)) & 0xFF);
            out[off + 16 + (7 - b)] = (byte) ((lsb >>> (b * 8)) & 0xFF);
        }
    }

    public static DictSlotEntry readDictEntry(final byte[] buf, final int off) {
        final int slot = ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
        final int eid = readIntBE(buf, off + 2);
        final int typeId = ((buf[off + 6] & 0xFF) << 8) | (buf[off + 7] & 0xFF);
        long msb = 0L;
        long lsb = 0L;
        for (int b = 0; b < 8; b++) {
            msb = (msb << 8) | (buf[off + 8 + b] & 0xFFL);
            lsb = (lsb << 8) | (buf[off + 16 + b] & 0xFFL);
        }
        return new DictSlotEntry(slot, 1, eid, typeId, msb, lsb);
    }

    public static long packCellKey(final int cx, final int cy, final int cz) {
        return (((long) (cx & 0x3FFFFF)) << 42)
            | (((long) (cz & 0x3FFFFF)) << 20)
            | ((long) (cy & 0xFFFFF));
    }

    public static int cellCoord(final double worldPos) {
        return Mth.floor(worldPos) >> CELL_SHIFT;
    }

    /** Immutable per-client negotiated capabilities stored while connected. */
    public record ClientSession(
        int protocolVersion,
        int capabilityFlags,
        int maxRecordsPerWave,
        Identifier channelId
    ) {
        public ClientSession(final int protocolVersion, final int capabilityFlags, final int maxRecordsPerWave) {
            this(protocolVersion, capabilityFlags, maxRecordsPerWave, CHANNEL_ID);
        }

        public boolean isLegacyChannel() {
            return LEGACY_CHANNEL_ID.equals(this.channelId);
        }

        public boolean prefersStoredZlib() {
            return (this.capabilityFlags & CAP_PROXY_SAFE_STORED_ZLIB) != 0;
        }

        public boolean allowsVarIntZeroBypass() {
            return (this.capabilityFlags & CAP_VARINT_ZERO_BYPASS) != 0;
        }
    }

    private static final OrderlessAtomicEntityDict GLOBAL_DICT = new OrderlessAtomicEntityDict();
    private static final OrderlessBodyDict GLOBAL_BODY_DICT = new OrderlessBodyDict();
    private static final ConcurrentHashMap<UUID, ClientSession> NEGOTIATED_CLIENTS = new ConcurrentHashMap<>();
    private static final AtomicLong TOTAL_WAVES_SENT = new AtomicLong();
    private static final AtomicLong TOTAL_RECORDS_MERGED = new AtomicLong();
    private static final AtomicLong TOTAL_DICT_RESYNC_SENT = new AtomicLong();
    private static final AtomicLong TOTAL_WIRE_BYTES = new AtomicLong();
    private static final AtomicLong TOTAL_STATIONARY_SKIPS = new AtomicLong();
    private static final AtomicLong TOTAL_COHORT_DEFERRALS = new AtomicLong();

    private static final int MAX_LAST_POS_CACHE_ENTRIES = 4096;
    private static final int STATIONARY_KEYFRAME_TICKS = 100;

    private DictEntityWaveCodec() {
    }

    public static OrderlessAtomicEntityDict globalDict() {
        return GLOBAL_DICT;
    }

    public static OrderlessBodyDict globalBodyDict() {
        return GLOBAL_BODY_DICT;
    }

    public static boolean isEnabled() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.network != null && cfg.network.dictEntityWireEnabled;
    }

    public static boolean hasAnyNegotiatedClient() {
        return !NEGOTIATED_CLIENTS.isEmpty();
    }

    public static boolean isNegotiated(final @Nullable UUID playerId) {
        return playerId != null && NEGOTIATED_CLIENTS.containsKey(playerId);
    }

    public static @Nullable ClientSession getClientSession(final @Nullable UUID playerId) {
        return playerId != null ? NEGOTIATED_CLIENTS.get(playerId) : null;
    }

    public static int negotiatedCount() {
        return NEGOTIATED_CLIENTS.size();
    }

    public static void markNegotiated(final UUID playerId, final int maxRecordsPerWave) {
        markNegotiated(playerId, PROTOCOL_VERSION, ALL_CAPS & ~CAP_PROXY_SAFE_STORED_ZLIB, maxRecordsPerWave);
    }

    public static void markNegotiated(
        final UUID playerId,
        final int version,
        final int capFlags,
        final int maxRecordsPerWave
    ) {
        markNegotiated(playerId, version, capFlags, maxRecordsPerWave, CHANNEL_ID);
    }

    public static void markNegotiated(
        final UUID playerId,
        final int version,
        final int capFlags,
        final int maxRecordsPerWave,
        final Identifier channelId
    ) {
        if (playerId == null) {
            return;
        }
        final int clamped = Math.max(64, Math.min(DICT_SLOT_COUNT, maxRecordsPerWave));
        final int negotiated = (capFlags & ALL_CAPS) | CAP_DENSE_LANES | CAP_CUBIC_CELL_WAVES | CAP_BODY_DICT_AND_WAYPOINTS;
        final Identifier resolvedCh = channelId != null ? channelId : CHANNEL_ID;
        NEGOTIATED_CLIENTS.put(playerId, new ClientSession(version, negotiated, clamped, resolvedCh));
    }

    public static void onPlayerQuit(final @Nullable UUID playerId) {
        if (playerId != null) {
            NEGOTIATED_CLIENTS.remove(playerId);
        }
    }

    /** Frees a despawned or dormant entity's 64K dictionary slot immediately ({@code S-002}, {@code F-001}). */
    public static void onEntityRemoved(final int entityId) {
        GLOBAL_DICT.removeEntity(entityId);
    }

    public static long totalDictMissFallbacks() {
        return GLOBAL_DICT.missFallbackCount();
    }

    public static boolean handleCustomPayload(final ServerGamePacketListenerImpl connection, final byte[] data) {
        return handleCustomPayload(connection, CHANNEL, data);
    }

    public static boolean handleCustomPayload(
        final ServerGamePacketListenerImpl connection,
        final String channel,
        final byte[] data
    ) {
        if (connection == null || connection.player == null || data == null || data.length < 2 || !isEnabled()) {
            return false;
        }
        final Identifier replyChannel = resolveChannelId(channel);
        final byte op = data[0];
        if (op == OP_HELLO) {
            final ClientSession parsed = decodeHello(data);
            if (parsed == null) {
                LOGGER.warn(
                    "[GoldLeaf-GL_ENT_V4 S-004] Ignoring malformed OP_HELLO from {} (len={})",
                    connection.player.getScoreboardName(),
                    data.length
                );
                return true;
            }
            markNegotiated(
                connection.player.getUUID(),
                parsed.protocolVersion(),
                parsed.capabilityFlags(),
                parsed.maxRecordsPerWave(),
                replyChannel
            );
            final byte[] ack = encodeHelloAck(parsed.capabilityFlags(), GLOBAL_DICT.epoch());
            connection.send(new ClientboundCustomPayloadPacket(new DiscardedPayload(replyChannel, ack)));
            return true;
        }
        if (op == OP_DICT_SYNC_REQ || op == OP_BODY_DICT_SYNC_REQ) {
            final ClientSession existing = getClientSession(connection.player.getUUID());
            if (existing == null) {
                return true;
            }
            final short[] requested = decodeDictSyncReq(data);
            if (requested == null) {
                LOGGER.warn(
                    "[GoldLeaf-GL_ENT_V4 S-004] Ignoring malformed sync req op=0x{} from {} (len={})",
                    Integer.toHexString(op & 0xFF),
                    connection.player.getScoreboardName(),
                    data.length
                );
                return true;
            }
            final byte[] resp = op == OP_DICT_SYNC_REQ
                ? GLOBAL_DICT.encodeSyncResponse(requested)
                : GLOBAL_BODY_DICT.encodeSyncResponse(requested);
            if (resp != null) {
                connection.send(new ClientboundCustomPayloadPacket(new DiscardedPayload(existing.channelId(), resp)));
                TOTAL_DICT_RESYNC_SENT.incrementAndGet();
                TOTAL_WIRE_BYTES.addAndGet(resp.length);
            }
            return true;
        }
        LOGGER.warn(
            "[GoldLeaf-GL_ENT_V4 S-004] Ignoring unknown opcode 0x{} from {}",
            Integer.toHexString(op & 0xFF),
            connection.player.getScoreboardName()
        );
        return true;
    }

    public static byte[] encodeHello(final int maxRecordsPerWave) {
        return encodeHello(CAP_DENSE_LANES | CAP_VARINT_ZERO_BYPASS | CAP_CUBIC_CELL_WAVES | CAP_BODY_DICT_AND_WAYPOINTS, maxRecordsPerWave);
    }

    public static byte[] encodeHello(final int capFlags, final int maxRecordsPerWave) {
        final int clamped = Math.max(64, Math.min(DICT_SLOT_COUNT, maxRecordsPerWave));
        final int caps = (capFlags & ALL_CAPS) | CAP_DENSE_LANES | CAP_CUBIC_CELL_WAVES | CAP_BODY_DICT_AND_WAYPOINTS;
        return new byte[] {
            OP_HELLO,
            PROTOCOL_VERSION,
            (byte) ((caps >>> 8) & 0xFF),
            (byte) (caps & 0xFF),
            (byte) ((clamped >>> 8) & 0xFF),
            (byte) (clamped & 0xFF)
        };
    }

    public static @Nullable ClientSession decodeHello(final byte @Nullable [] data) {
        if (data == null || data.length < 2 || data[0] != OP_HELLO) {
            return null;
        }
        final byte ver = data[1];
        if (ver == PROTOCOL_VERSION_V1 && data.length == HELLO_V1_WIRE_BYTES) {
            final int maxRec = ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
            return maxRec >= 64
                ? new ClientSession(PROTOCOL_VERSION_V1, ALL_CAPS & ~CAP_PROXY_SAFE_STORED_ZLIB, Math.min(DICT_SLOT_COUNT, maxRec))
                : null;
        }
        if ((ver == PROTOCOL_VERSION_V2 || ver == PROTOCOL_VERSION_V3 || ver == PROTOCOL_VERSION)
            && data.length == HELLO_V2_WIRE_BYTES) {
            final int caps = ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
            final int maxRec = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
            return maxRec >= 64
                ? new ClientSession(ver, (caps & ALL_CAPS) | CAP_DENSE_LANES | CAP_CUBIC_CELL_WAVES | CAP_BODY_DICT_AND_WAYPOINTS, Math.min(DICT_SLOT_COUNT, maxRec))
                : null;
        }
        return null;
    }

    public static int decodeHelloMaxRecords(final byte @Nullable [] data) {
        final ClientSession s = decodeHello(data);
        return s != null ? s.maxRecordsPerWave() : -1;
    }

    public static byte[] encodeHelloAck(final int negotiatedCaps, final int dictEpoch) {
        final ByteBuffer buf = ByteBuffer.allocate(HELLO_ACK_WIRE_BYTES);
        buf.put(OP_HELLO_ACK);
        buf.put(PROTOCOL_VERSION);
        buf.putShort((short) (negotiatedCaps & ALL_CAPS));
        buf.putInt(dictEpoch);
        return buf.array();
    }

    public static byte[] encodeDictSyncReq(final int @Nullable [] missingSlots) {
        final int count = missingSlots == null ? 0 : Math.min(4096, missingSlots.length);
        final ByteBuffer buf = ByteBuffer.allocate(4 + count * 2);
        buf.put(OP_DICT_SYNC_REQ);
        buf.put(PROTOCOL_VERSION);
        buf.putShort((short) count);
        for (int i = 0; i < count; i++) {
            buf.putShort((short) (missingSlots[i] & DICT_SLOT_MASK));
        }
        return buf.array();
    }

    public static short @Nullable [] decodeDictSyncReq(final byte @Nullable [] data) {
        if (data == null || data.length < 4
            || (data[0] != OP_DICT_SYNC_REQ && data[0] != OP_BODY_DICT_SYNC_REQ)
            || (data[1] != PROTOCOL_VERSION && data[1] != PROTOCOL_VERSION_V3 && data[1] != PROTOCOL_VERSION_V2)) {
            return null;
        }
        final int count = ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
        if (count > 4096 || data.length != 4 + count * 2) {
            return null;
        }
        if (count == 0) {
            return FULL_RESYNC_SENTINEL;
        }
        final short[] slots = new short[count];
        int off = 4;
        for (int i = 0; i < count; i++) {
            slots[i] = (short) (((data[off] & 0xFF) << 8) | (data[off + 1] & 0xFF));
            off += 2;
        }
        return slots;
    }

    /** Returns {@code true} when {@code packet} merges directly into a spatial cubic-cell lane. */
    public static boolean isCompactWavePacket(final @Nullable Packet<?> packet) {
        return packet instanceof ClientboundMoveEntityPacket
            || packet instanceof ClientboundEntityPositionSyncPacket
            || packet instanceof ClientboundRotateHeadPacket
            || packet instanceof ClientboundSwingAnimationPacket
            || packet instanceof ClientboundAnimatePacket
            || packet instanceof ClientboundHurtAnimationPacket
            || packet instanceof ClientboundSetEntityMotionPacket;
    }

    /** Returns body-dict kind ({@code 0..2}) or {@code -1} if {@code packet} is not body-dict eligible. */
    public static int bodyDictKindOf(final @Nullable Packet<?> packet) {
        if (packet instanceof ClientboundUpdateAttributesPacket) {
            return BODY_KIND_ATTRIBUTES;
        }
        if (packet instanceof ClientboundSetEquipmentPacket) {
            return BODY_KIND_EQUIPMENT;
        }
        if (packet instanceof ClientboundSetEntityDataPacket) {
            return BODY_KIND_ENTITY_DATA;
        }
        return -1;
    }

    public static boolean isCompactOrBodyDictPacket(final @Nullable Packet<?> packet) {
        return isCompactWavePacket(packet) || bodyDictKindOf(packet) >= 0;
    }

    public static boolean isWaypointPacket(final @Nullable Packet<?> packet) {
        return packet instanceof ClientboundTrackedWaypointPacket;
    }

    public record CubicWaveHeader(int flags, int tickId, int cellCount) {
    }

    public record CellBlockHeader(
        int cellX,
        int cellY,
        int cellZ,
        int baseOffset,
        int entDictAddCount,
        int bodyDictAddCount,
        int bodyDictAddBytes,
        int absPosCount,
        int posFlatCount,
        int rotActCount,
        int posTinyCount,
        int posRotCount,
        int posFullCount,
        int velZeroCount,
        int velQ6Count,
        int bodyRefCount
    ) {
        public int entDictAddOffset() {
            return this.baseOffset + CELL_BLOCK_HEADER_BYTES;
        }

        public int bodyDictAddOffset() {
            return this.entDictAddOffset() + this.entDictAddCount * DICT_ENTRY_BYTES;
        }

        public int absPosOffset() {
            return this.bodyDictAddOffset() + this.bodyDictAddBytes;
        }

        public int posFlatOffset() {
            return this.absPosOffset() + this.absPosCount * LANE_CELL_ABS_BYTES;
        }

        public int rotActOffset() {
            return this.posFlatOffset() + this.posFlatCount * LANE_POS_FLAT_BYTES;
        }

        public int posTinyOffset() {
            return this.rotActOffset() + this.rotActCount * LANE_ROT_ACT_BYTES;
        }

        public int posRotOffset() {
            return this.posTinyOffset() + this.posTinyCount * LANE_POS_TINY_BYTES;
        }

        public int posFullOffset() {
            return this.posRotOffset() + this.posRotCount * LANE_POS_ROT_BYTES;
        }

        public int velZeroOffset() {
            return this.posFullOffset() + this.posFullCount * LANE_POS_FULL_BYTES;
        }

        public int velQ6Offset() {
            return this.velZeroOffset() + this.velZeroCount * LANE_VEL_ZERO_BYTES;
        }

        public int bodyRefOffset() {
            return this.velQ6Offset() + this.velQ6Count * LANE_VEL_Q6_BYTES;
        }

        public int nextBlockOffset() {
            return this.bodyRefOffset() + this.bodyRefCount * LANE_BODY_REF_BYTES;
        }
    }

    public record CellAbsPosRecord(int slot16, int xQ8, int yQ6, int zQ8, boolean onGround, boolean swingMain, boolean hurt) {
        public double worldX(final int cellX) {
            return (cellX << CELL_SHIFT) + (this.xQ8 / 256.0D);
        }

        public double worldY(final int cellY) {
            return (cellY << CELL_SHIFT) + (this.yQ6 / 64.0D);
        }

        public double worldZ(final int cellZ) {
            return (cellZ << CELL_SHIFT) + (this.zQ8 / 256.0D);
        }
    }

    public record PosFlatRecord(int slot16, short dx, short dz) {
    }

    public record RotActRecord(int slot16, byte headYaw, int flags) {
    }

    public record PosTinyRecord(int slot16, short dx, short dy, short dz, boolean onGround) {
    }

    public record PosRotRecord(int slot16, short dx, short dy, short dz, byte yaw6, byte pitch5, boolean onGround, boolean swingMain, boolean hurt) {
    }

    public record PosFullRecord(int slot16, int flags, byte headYaw, short dx, short dy, short dz, byte yaw, byte pitch) {
    }

    public record VelQ6Record(int slot16, int vxQ6, int vyQ6, int vzQ6) {
    }

    public record BodyRefRecord(int slot16, int bodySlot14, int kind2) {
    }

    public record WaypointWaveHeader(int tickId, int anchorX, int anchorZ, int dictAddCount, int waypointCount) {
        public int dictAddOffset() {
            return WAYPOINT_WAVE_HEADER_BYTES;
        }

        public int waypointOffset() {
            return this.dictAddOffset() + this.dictAddCount * DICT_ENTRY_BYTES;
        }

        public int expectedBytes() {
            return this.waypointOffset() + this.waypointCount * LANE_WAYPOINT_BYTES;
        }
    }

    public record WaypointRecord(int slot16, int blockX, int blockZ) {
    }

    public static @Nullable CubicWaveHeader readCubicWaveHeader(final byte @Nullable [] frame) {
        if (frame == null || frame.length < WAVE_CUBIC_HEADER_BYTES
            || frame[0] != OP_WAVE_CUBIC || frame[1] != PROTOCOL_VERSION) {
            return null;
        }
        final int flags = ((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF);
        final int tickId = readIntBE(frame, 4);
        final int cellCount = ((frame[8] & 0xFF) << 8) | (frame[9] & 0xFF);
        return new CubicWaveHeader(flags, tickId, cellCount);
    }

    public static @Nullable CellBlockHeader readCellBlockHeader(final byte[] frame, final int offset) {
        if (frame == null || offset < 0 || offset + CELL_BLOCK_HEADER_BYTES > frame.length) {
            return null;
        }
        final int cx = readIntBE(frame, offset);
        final int cy = readIntBE(frame, offset + 4);
        final int cz = readIntBE(frame, offset + 8);
        final int nEntDict = readU16BE(frame, offset + 12);
        final int nBodyDict = readU16BE(frame, offset + 14);
        final int bodyDictBytes = readU16BE(frame, offset + 16);
        final int nAbs = readU16BE(frame, offset + 18);
        final int nFlat = readU16BE(frame, offset + 20);
        final int nRotAct = readU16BE(frame, offset + 22);
        final int nTiny = readU16BE(frame, offset + 24);
        final int nPosRot = readU16BE(frame, offset + 26);
        final int nFull = readU16BE(frame, offset + 28);
        final int nVelZero = readU16BE(frame, offset + 30);
        final int nVelQ6 = readU16BE(frame, offset + 32);
        final int nBodyRef = readU16BE(frame, offset + 34);
        final CellBlockHeader h = new CellBlockHeader(
            cx, cy, cz, offset, nEntDict, nBodyDict, bodyDictBytes,
            nAbs, nFlat, nRotAct, nTiny, nPosRot, nFull, nVelZero, nVelQ6, nBodyRef
        );
        return h.nextBlockOffset() <= frame.length ? h : null;
    }

    public static CellAbsPosRecord readCellAbsPos(final byte[] frame, final CellBlockHeader h, final int index) {
        final int off = h.absPosOffset() + index * LANE_CELL_ABS_BYTES;
        final int slot = readU16BE(frame, off);
        final long p = readLong40BE(frame, off + 2);
        final int x13 = (int) ((p >>> 27) & 0x1FFFL);
        final int y11 = (int) ((p >>> 16) & 0x7FFL);
        final int z13 = (int) ((p >>> 3) & 0x1FFFL);
        final int f3 = (int) (p & 0x7L);
        return new CellAbsPosRecord(slot, x13, y11, z13, (f3 & 1) != 0, (f3 & 2) != 0, (f3 & 4) != 0);
    }

    public static PosFlatRecord readPosFlat(final byte[] frame, final CellBlockHeader h, final int index) {
        final int off = h.posFlatOffset() + index * LANE_POS_FLAT_BYTES;
        final int slot = readU16BE(frame, off);
        final int p = ((frame[off + 2] & 0xFF) << 16) | ((frame[off + 3] & 0xFF) << 8) | (frame[off + 4] & 0xFF);
        return new PosFlatRecord(slot, (short) signExtend(p >>> 12, 12), (short) signExtend(p & 0xFFF, 12));
    }

    public static RotActRecord readRotAct(final byte[] frame, final CellBlockHeader h, final int index) {
        final int off = h.rotActOffset() + index * LANE_ROT_ACT_BYTES;
        return new RotActRecord(readU16BE(frame, off), frame[off + 2], frame[off + 3] & 0xFF);
    }

    public static PosTinyRecord readPosTiny(final byte[] frame, final CellBlockHeader h, final int index) {
        final int off = h.posTinyOffset() + index * LANE_POS_TINY_BYTES;
        final int p = readIntBE(frame, off + 2);
        return new PosTinyRecord(
            readU16BE(frame, off),
            (short) signExtend(p >>> 21, 11),
            (short) signExtend((p >>> 12) & 0x1FF, 9),
            (short) signExtend((p >>> 1) & 0x7FF, 11),
            (p & 1) != 0
        );
    }

    public static PosRotRecord readPosRot(final byte[] frame, final CellBlockHeader h, final int index) {
        final int off = h.posRotOffset() + index * LANE_POS_ROT_BYTES;
        final long p = readLong48BE(frame, off + 2);
        final short dx = (short) signExtend((int) ((p >>> 36) & 0xFFFL), 12);
        final short dy = (short) signExtend((int) ((p >>> 26) & 0x3FFL), 10);
        final short dz = (short) signExtend((int) ((p >>> 14) & 0xFFFL), 12);
        final byte yaw6 = (byte) ((p >>> 8) & 0x3FL);
        final byte pitch5 = (byte) ((p >>> 3) & 0x1FL);
        final int f3 = (int) (p & 0x7L);
        return new PosRotRecord(readU16BE(frame, off), dx, dy, dz, yaw6, pitch5, (f3 & 1) != 0, (f3 & 2) != 0, (f3 & 4) != 0);
    }

    public static PosFullRecord readPosFull(final byte[] frame, final CellBlockHeader h, final int index) {
        final int off = h.posFullOffset() + index * LANE_POS_FULL_BYTES;
        final int flags = frame[off + 2] & 0xFF;
        final byte headYaw = frame[off + 3];
        final short dx = (short) readU16BE(frame, off + 4);
        final short dy = (short) readU16BE(frame, off + 6);
        final short dz = (short) readU16BE(frame, off + 8);
        return new PosFullRecord(readU16BE(frame, off), flags, headYaw, dx, dy, dz, frame[off + 10], frame[off + 11]);
    }

    public static int readVelZeroSlot(final byte[] frame, final CellBlockHeader h, final int index) {
        return readU16BE(frame, h.velZeroOffset() + index * LANE_VEL_ZERO_BYTES);
    }

    public static VelQ6Record readVelQ6(final byte[] frame, final CellBlockHeader h, final int index) {
        final int off = h.velQ6Offset() + index * LANE_VEL_Q6_BYTES;
        return new VelQ6Record(readU16BE(frame, off), frame[off + 2], frame[off + 3], frame[off + 4]);
    }

    public static BodyRefRecord readBodyRef(final byte[] frame, final CellBlockHeader h, final int index) {
        final int off = h.bodyRefOffset() + index * LANE_BODY_REF_BYTES;
        final int ref = readU16BE(frame, off + 2);
        return new BodyRefRecord(readU16BE(frame, off), OrderlessBodyDict.unpackBodySlot14(ref), OrderlessBodyDict.unpackBodyKind2(ref));
    }

    public static @Nullable WaypointWaveHeader readWaypointWaveHeader(final byte @Nullable [] frame) {
        if (frame == null || frame.length < WAYPOINT_WAVE_HEADER_BYTES
            || frame[0] != OP_WAYPOINT_WAVE || frame[1] != PROTOCOL_VERSION) {
            return null;
        }
        final WaypointWaveHeader h = new WaypointWaveHeader(
            readIntBE(frame, 2),
            readIntBE(frame, 6),
            readIntBE(frame, 10),
            readU16BE(frame, 14),
            readU16BE(frame, 16)
        );
        return frame.length >= h.expectedBytes() ? h : null;
    }

    public static WaypointRecord readWaypointRecord(final byte[] frame, final WaypointWaveHeader h, final int index) {
        final int off = h.waypointOffset() + index * LANE_WAYPOINT_BYTES;
        final int slot = readU16BE(frame, off);
        final short rx = (short) readU16BE(frame, off + 2);
        final short rz = (short) readU16BE(frame, off + 4);
        return new WaypointRecord(slot, h.anchorX() + rx, h.anchorZ() + rz);
    }

    private static int readU16BE(final byte[] b, final int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static void writeU16BE(final byte[] b, final int off, final int v) {
        b[off] = (byte) ((v >>> 8) & 0xFF);
        b[off + 1] = (byte) (v & 0xFF);
    }

    private static int readIntBE(final byte[] b, final int off) {
        return ((b[off] & 0xFF) << 24)
            | ((b[off + 1] & 0xFF) << 16)
            | ((b[off + 2] & 0xFF) << 8)
            | (b[off + 3] & 0xFF);
    }

    private static void writeIntBE(final byte[] b, final int off, final int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static long readLong40BE(final byte[] b, final int off) {
        return ((long) (b[off] & 0xFF) << 32)
            | ((long) (b[off + 1] & 0xFF) << 24)
            | ((long) (b[off + 2] & 0xFF) << 16)
            | ((long) (b[off + 3] & 0xFF) << 8)
            | (long) (b[off + 4] & 0xFF);
    }

    private static void writeLong40BE(final byte[] b, final int off, final long v) {
        b[off] = (byte) ((v >>> 32) & 0xFF);
        b[off + 1] = (byte) ((v >>> 24) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 8) & 0xFF);
        b[off + 4] = (byte) (v & 0xFF);
    }

    private static long readLong48BE(final byte[] b, final int off) {
        return ((long) (b[off] & 0xFF) << 40)
            | ((long) (b[off + 1] & 0xFF) << 32)
            | ((long) (b[off + 2] & 0xFF) << 24)
            | ((long) (b[off + 3] & 0xFF) << 16)
            | ((long) (b[off + 4] & 0xFF) << 8)
            | (long) (b[off + 5] & 0xFF);
    }

    private static void writeLong48BE(final byte[] b, final int off, final long v) {
        b[off] = (byte) ((v >>> 40) & 0xFF);
        b[off + 1] = (byte) ((v >>> 32) & 0xFF);
        b[off + 2] = (byte) ((v >>> 24) & 0xFF);
        b[off + 3] = (byte) ((v >>> 16) & 0xFF);
        b[off + 4] = (byte) ((v >>> 8) & 0xFF);
        b[off + 5] = (byte) (v & 0xFF);
    }

    private static int signExtend(final int value, final int bits) {
        final int shift = 32 - bits;
        return (value << shift) >> shift;
    }

    private static int clampSigned(final int value, final int bits) {
        final int min = -(1 << (bits - 1));
        final int max = (1 << (bits - 1)) - 1;
        return Math.max(min, Math.min(max, value));
    }

    private static int clampCellQ8(final double worldPos, final int cellCoord) {
        final double rel = worldPos - (cellCoord << CELL_SHIFT);
        final int q = (int) Math.floor(rel * 256.0D);
        return Math.max(0, Math.min(8191, q));
    }

    private static int clampCellQ6(final double worldPos, final int cellCoord) {
        final double rel = worldPos - (cellCoord << CELL_SHIFT);
        final int q = (int) Math.floor(rel * 64.0D);
        return Math.max(0, Math.min(2047, q));
    }

    /**
     * Wraps {@code rawPayload} in an RFC 1950 / RFC 1951 stored-block Zlib envelope
     * ({@code Deflater.NO_COMPRESSION}, level 0 — pure copy + Adler-32, zero LZ77/Huffman CPU).
     */
    public static byte[] encodeStoredZlibBlocks(final byte[] rawPayload, final int off, final int len) {
        final int blockCount = Math.max(1, (len + 65534) / 65535);
        final byte[] out = new byte[2 + len + blockCount * 5 + 4];
        int p = 0;
        out[p++] = 0x78;
        out[p++] = 0x01;
        int rem = len;
        int src = off;
        if (len == 0) {
            out[p++] = 0x01;
            out[p++] = 0x00;
            out[p++] = 0x00;
            out[p++] = (byte) 0xFF;
            out[p++] = (byte) 0xFF;
        } else {
            while (rem > 0) {
                final int chunk = Math.min(rem, 65535);
                final boolean last = chunk == rem;
                out[p++] = (byte) (last ? 0x01 : 0x00);
                out[p++] = (byte) (chunk & 0xFF);
                out[p++] = (byte) ((chunk >>> 8) & 0xFF);
                final int nlen = (~chunk) & 0xFFFF;
                out[p++] = (byte) (nlen & 0xFF);
                out[p++] = (byte) ((nlen >>> 8) & 0xFF);
                System.arraycopy(rawPayload, src, out, p, chunk);
                src += chunk;
                p += chunk;
                rem -= chunk;
            }
        }
        final Adler32 adler = new Adler32();
        adler.update(rawPayload, off, len);
        final long sum = adler.getValue();
        writeIntBE(out, p, (int) sum);
        return out;
    }

    /**
     * Computes the progressive in-cell background entity cohort stride ({@code 1..4}) from local
     * region crowd density, global uplink send headroom, and region load tier ({@code goldleaf-ADR-063}).
     * Combat, hurt, swing, and newly discovered dictionary entries always bypass cohort striding ({@code S-001}).
     */
    public static int computeInCellCohortStride(
        final int localCrowdSize,
        final double uplinkHeadroom,
        final int loadTier
    ) {
        if (localCrowdSize > 200 || uplinkHeadroom < 0.25D || loadTier >= 3) {
            return 4;
        }
        if (localCrowdSize > 128 || uplinkHeadroom < 0.45D || loadTier >= 2) {
            return 3;
        }
        if (localCrowdSize > 64 || uplinkHeadroom < 0.80D || loadTier >= 1) {
            return 2;
        }
        return 1;
    }

    /**
     * Computes the adaptive cubic cell range ({@code 2} = +/-64..96b calm, {@code 1} = +/-32..64b dense/constrained).
     */
    public static int computeCubicRangeCells(
        final int localCrowdSize,
        final double uplinkHeadroom,
        final int loadTier
    ) {
        if (localCrowdSize > 160 || uplinkHeadroom < 0.35D || loadTier >= 2) {
            return 1;
        }
        return CUBIC_RANGE_CELLS;
    }

    /**
     * Computes the stationary/jitter skip tolerance in Q8 cell units ({@code 1/256} block = {@code 3.9 mm}).
     * Always {@code 0} when calm (suppresses only exact stationary duplicates within 5s keyframes).
     */
    public static int computePosSkipToleranceQ8(
        final int localCrowdSize,
        final double uplinkHeadroom,
        final int loadTier
    ) {
        if (localCrowdSize > 200 || uplinkHeadroom < 0.25D || loadTier >= 3) {
            return 12;
        }
        if (localCrowdSize > 120 || uplinkHeadroom < 0.50D || loadTier >= 2) {
            return 6;
        }
        if (localCrowdSize > 48 || uplinkHeadroom < 0.80D || loadTier >= 1) {
            return 2;
        }
        return 0;
    }

    /** Computes progressive waypoint cohort rotation stride ({@code 1..6}) so waypoints scale O(N). */
    public static int computeWaypointCohortStride(
        final int localCrowdSize,
        final double uplinkHeadroom,
        final int loadTier
    ) {
        if (localCrowdSize > 200 || uplinkHeadroom < 0.25D || loadTier >= 3) {
            return 6;
        }
        if (localCrowdSize > 128 || uplinkHeadroom < 0.45D || loadTier >= 2) {
            return 4;
        }
        if (localCrowdSize > 64 || uplinkHeadroom < 0.75D || loadTier >= 1) {
            return 2;
        }
        return 1;
    }

    private static long packLastAbsPosWord(
        final int cellHash27,
        final int x13,
        final int y11,
        final int z13
    ) {
        return (((long) (cellHash27 & 0x7FFFFFF)) << 37)
            | (((long) (x13 & 0x1FFF)) << 24)
            | (((long) (y11 & 0x7FF)) << 13)
            | ((long) (z13 & 0x1FFF));
    }

    private static int cellHash27(final int cx, final int cy, final int cz) {
        final int h = cx * 73856093 ^ cy * 19349663 ^ cz * 83492791;
        return h & 0x7FFFFFF;
    }

    /**
     * 2-Pass thread-confined per-region Cubic-Cell SoA + Body-Dict + Waypoint wave builder
     * with {@code O(1)} viewer registration, stationary/jitter suppression, and density-adaptive
     * cohort budgeting ({@code F-001}, {@code S-001}, {@code S-002}).
     */
    public static final class TickWaveBuilder {
        private final OrderlessAtomicEntityDict dict;
        private final OrderlessBodyDict bodyDict;
        private final boolean[] newlyInsertedScratch = new boolean[1];

        // Bounded per-region stationary/jitter suppression cache (F-001 thread-confined, S-002 bounded)
        private final it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap lastAbsPosWord =
            new it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap(256);
        private final Int2IntOpenHashMap lastAbsPosTick = new Int2IntOpenHashMap(256);

        // Pass 1: Entity SoA records linked per 32x32x32 cell
        private final Int2IntOpenHashMap entityToRecordIdx = new Int2IntOpenHashMap(256);
        private int[] recEntityId = new int[128];
        private int[] recSlot16 = new int[128];
        private boolean[] recNewDict = new boolean[128];
        private int[] recFlags = new int[128];
        private byte[] recHeadYaw = new byte[128];
        private short[] recDx = new short[128];
        private short[] recDy = new short[128];
        private short[] recDz = new short[128];
        private byte[] recYaw = new byte[128];
        private byte[] recPitch = new byte[128];
        private byte[] recVxQ6 = new byte[128];
        private byte[] recVyQ6 = new byte[128];
        private byte[] recVzQ6 = new byte[128];
        private short[] recAbsX13 = new short[128];
        private short[] recAbsY11 = new short[128];
        private short[] recAbsZ13 = new short[128];
        private int[] recNext = new int[128];
        private int recordCount;

        // Pass 1: BODY_REF records linked per 32x32x32 cell (UPDATE_ATTRIBUTES / SET_EQUIPMENT / SET_ENTITY_DATA)
        private int[] bodyRefSlot16 = new int[128];
        private int[] bodyRefWord16 = new int[128];
        private int[] bodyRefNext = new int[128];
        private int bodyRefCount;

        // Pass 1: Active 32x32x32 entity cells + inline entity & body dict additions linked per cell
        private final Long2IntOpenHashMap entityCellToIdx = new Long2IntOpenHashMap(32);
        private int[] eCellX = new int[32];
        private int[] eCellY = new int[32];
        private int[] eCellZ = new int[32];
        private int[] eCellRecHead = new int[32];
        private int[] eCellBodyRefHead = new int[32];
        private int[] eCellDictHead = new int[32];
        private int[] eCellBodyDictHead = new int[32];
        private int[] eCellSlabOff = new int[32];
        private int[] eCellSlabLen = new int[32];
        private int entityCellCount;

        private DictSlotEntry[] dictAddEntries = new DictSlotEntry[64];
        private int[] dictAddNext = new int[64];
        private int dictAddCount;

        private BodyDictEntry[] bodyDictAddEntries = new BodyDictEntry[64];
        private int[] bodyDictAddNext = new int[64];
        private int bodyDictAddCount;

        // Reused contiguous slab for Pass 1 pre-encoded entity cells
        private byte[] cellSlab = new byte[8192];
        private int cellSlabLen;

        // Scratch lane index arrays
        private int[] absPosIdx = new int[64];
        private int[] posFlatIdx = new int[64];
        private int[] rotActIdx = new int[64];
        private int[] posTinyIdx = new int[64];
        private int[] posRotIdx = new int[64];
        private int[] posFullIdx = new int[64];
        private int[] velZeroIdx = new int[64];
        private int[] velQ6Idx = new int[64];

        // Pass 2: O(1) viewer deduplication + viewer-cell grouping
        private final ReferenceOpenHashSet<ServerPlayerConnection> registeredTargets = new ReferenceOpenHashSet<>(256);
        private final Long2IntOpenHashMap viewerCellToIdx = new Long2IntOpenHashMap(32);
        private int[] vCellX = new int[32];
        private int[] vCellY = new int[32];
        private int[] vCellZ = new int[32];
        private int[] vCellHead = new int[32];
        private int viewerCellCount;

        private @Nullable ServerPlayerConnection[] targets = new ServerPlayerConnection[64];
        private int[] targetNext = new int[64];
        private int targetCount;
        private int[] selectedCellsScratch = new int[32];

        // Region-wide compact waypoint wave (6 B per waypoint vs 48.7 B vanilla)
        private int[] wpSlot16 = new int[64];
        private int[] wpBlockX = new int[64];
        private int[] wpBlockZ = new int[64];
        private int wpCount;
        private DictSlotEntry[] wpDictAdds = new DictSlotEntry[16];
        private int wpDictAddCount;
        private final ReferenceOpenHashSet<ServerPlayerConnection> wpRegisteredTargets = new ReferenceOpenHashSet<>(256);
        private @Nullable ServerPlayerConnection[] wpTargets = new ServerPlayerConnection[64];
        private int wpTargetCount;

        public TickWaveBuilder() {
            this(GLOBAL_DICT, GLOBAL_BODY_DICT);
        }

        public TickWaveBuilder(final OrderlessAtomicEntityDict dict, final OrderlessBodyDict bodyDict) {
            this.dict = dict;
            this.bodyDict = bodyDict;
            this.entityToRecordIdx.defaultReturnValue(-1);
            this.entityCellToIdx.defaultReturnValue(-1);
            this.viewerCellToIdx.defaultReturnValue(-1);
            this.lastAbsPosWord.defaultReturnValue(Long.MIN_VALUE);
            this.lastAbsPosTick.defaultReturnValue(Integer.MIN_VALUE);
        }

        public void clearStationaryCache() {
            this.lastAbsPosWord.clear();
            this.lastAbsPosTick.clear();
        }

        public int targetCount() {
            return this.targetCount;
        }

        public int entityCellCount() {
            return this.entityCellCount;
        }

        public int viewerCellCount() {
            return this.viewerCellCount;
        }

        public int viewerCellHead(final int vCellIdx) {
            return this.vCellHead[vCellIdx];
        }

        public int targetNext(final int targetIdx) {
            return this.targetNext[targetIdx];
        }

        public @Nullable ServerPlayerConnection targetAt(final int targetIdx) {
            return this.targets[targetIdx];
        }

        public int bodyRefCount() {
            return this.bodyRefCount;
        }

        public int waypointCount() {
            return this.wpCount;
        }

        public int waypointTargetCount() {
            return this.wpTargetCount;
        }

        public @Nullable ServerPlayerConnection waypointTargetAt(final int index) {
            return this.wpTargets[index];
        }

        /** O(1) viewer registration into its 32x32x32 viewer cell (eliminates O(N^2) linear scan). */
        @SuppressWarnings("java:S2583") // ServerPlayerConnection#getPlayer() is @NullMarked but may return null on test mocks
        public void registerTarget(final ServerPlayerConnection viewer) {
            if (viewer == null || !this.registeredTargets.add(viewer)) {
                return;
            }
            final ServerPlayer p = viewer.getPlayer();
            final int vcx = p != null ? cellCoord(p.getX()) : 0;
            final int vcy = p != null ? cellCoord(p.getY()) : 0;
            final int vcz = p != null ? cellCoord(p.getZ()) : 0;
            final long vKey = packCellKey(vcx, vcy, vcz);
            int vcIdx = this.viewerCellToIdx.get(vKey);
            if (vcIdx < 0) {
                vcIdx = this.viewerCellCount;
                if (vcIdx >= this.vCellX.length) {
                    final int next = this.vCellX.length << 1;
                    this.vCellX = Arrays.copyOf(this.vCellX, next);
                    this.vCellY = Arrays.copyOf(this.vCellY, next);
                    this.vCellZ = Arrays.copyOf(this.vCellZ, next);
                    this.vCellHead = Arrays.copyOf(this.vCellHead, next);
                }
                this.vCellX[vcIdx] = vcx;
                this.vCellY[vcIdx] = vcy;
                this.vCellZ[vcIdx] = vcz;
                this.vCellHead[vcIdx] = -1;
                this.viewerCellToIdx.put(vKey, vcIdx);
                this.viewerCellCount = vcIdx + 1;
            }
            final int tIdx = this.targetCount;
            if (tIdx >= this.targets.length) {
                final int next = this.targets.length << 1;
                this.targets = Arrays.copyOf(this.targets, next);
                this.targetNext = Arrays.copyOf(this.targetNext, next);
            }
            this.targets[tIdx] = viewer;
            this.targetNext[tIdx] = this.vCellHead[vcIdx];
            this.vCellHead[vcIdx] = tIdx;
            this.targetCount = tIdx + 1;
        }

        public void registerWaypointTarget(final ServerPlayerConnection viewer) {
            if (viewer == null || !this.wpRegisteredTargets.add(viewer)) {
                return;
            }
            if (this.wpTargetCount >= this.wpTargets.length) {
                this.wpTargets = Arrays.copyOf(this.wpTargets, this.wpTargets.length << 1);
            }
            this.wpTargets[this.wpTargetCount++] = viewer;
        }

        public boolean recordWaypoint(final Entity entity) {
            final DictSlotEntry entry = this.dict.getOrInsert(entity, this.newlyInsertedScratch);
            if (entry == null) {
                return false;
            }
            if (this.newlyInsertedScratch[0]) {
                if (this.wpDictAddCount >= this.wpDictAdds.length) {
                    this.wpDictAdds = Arrays.copyOf(this.wpDictAdds, this.wpDictAdds.length << 1);
                }
                this.wpDictAdds[this.wpDictAddCount++] = entry;
            }
            if (this.wpCount >= this.wpSlot16.length) {
                final int next = this.wpSlot16.length << 1;
                this.wpSlot16 = Arrays.copyOf(this.wpSlot16, next);
                this.wpBlockX = Arrays.copyOf(this.wpBlockX, next);
                this.wpBlockZ = Arrays.copyOf(this.wpBlockZ, next);
            }
            this.wpSlot16[this.wpCount] = entry.slot16();
            this.wpBlockX[this.wpCount] = Mth.floor(entity.getX());
            this.wpBlockZ[this.wpCount] = Mth.floor(entity.getZ());
            this.wpCount++;
            TOTAL_RECORDS_MERGED.incrementAndGet();
            return true;
        }

        public byte @Nullable [] buildWaypointWave(final int tickId) {
            return this.buildWaypointWave(tickId, 0, 1.0D, 0);
        }

        public byte @Nullable [] buildWaypointWave(
            final int tickId,
            final int localCrowdSize,
            final double uplinkHeadroom,
            final int loadTier
        ) {
            if (this.wpCount <= 0) {
                return null;
            }
            final int wpStride = computeWaypointCohortStride(localCrowdSize, uplinkHeadroom, loadTier);
            final int nDict = this.wpDictAddCount;
            int selectedWp = 0;
            if (wpStride <= 1) {
                selectedWp = this.wpCount;
            } else {
                for (int i = 0; i < this.wpCount; i++) {
                    if ((((this.wpSlot16[i] + tickId) & 0x7FFFFFFF) % wpStride) == 0) {
                        selectedWp++;
                    }
                }
            }
            if (selectedWp <= 0 && nDict <= 0) {
                return null;
            }
            final int anchorX = this.wpBlockX[0];
            final int anchorZ = this.wpBlockZ[0];
            final byte[] out = new byte[WAYPOINT_WAVE_HEADER_BYTES + nDict * DICT_ENTRY_BYTES + selectedWp * LANE_WAYPOINT_BYTES];
            out[0] = OP_WAYPOINT_WAVE;
            out[1] = PROTOCOL_VERSION;
            writeIntBE(out, 2, tickId);
            writeIntBE(out, 6, anchorX);
            writeIntBE(out, 10, anchorZ);
            writeU16BE(out, 14, nDict);
            writeU16BE(out, 16, selectedWp);
            int off = WAYPOINT_WAVE_HEADER_BYTES;
            for (int i = 0; i < nDict; i++) {
                writeDictEntry(out, off, this.wpDictAdds[i]);
                off += DICT_ENTRY_BYTES;
            }
            for (int i = 0; i < this.wpCount; i++) {
                if (wpStride > 1 && ((((this.wpSlot16[i] + tickId) & 0x7FFFFFFF) % wpStride) != 0)) {
                    continue;
                }
                final int rx = Math.max(-32768, Math.min(32767, this.wpBlockX[i] - anchorX));
                final int rz = Math.max(-32768, Math.min(32767, this.wpBlockZ[i] - anchorZ));
                writeU16BE(out, off, this.wpSlot16[i]);
                writeU16BE(out, off + 2, rx & 0xFFFF);
                writeU16BE(out, off + 4, rz & 0xFFFF);
                off += LANE_WAYPOINT_BYTES;
            }
            return out;
        }

        private int getOrCreateEntityCell(final int cx, final int cy, final int cz) {
            final long key = packCellKey(cx, cy, cz);
            int cellIdx = this.entityCellToIdx.get(key);
            if (cellIdx >= 0) {
                return cellIdx;
            }
            cellIdx = this.entityCellCount;
            if (cellIdx >= this.eCellX.length) {
                final int next = this.eCellX.length << 1;
                this.eCellX = Arrays.copyOf(this.eCellX, next);
                this.eCellY = Arrays.copyOf(this.eCellY, next);
                this.eCellZ = Arrays.copyOf(this.eCellZ, next);
                this.eCellRecHead = Arrays.copyOf(this.eCellRecHead, next);
                this.eCellBodyRefHead = Arrays.copyOf(this.eCellBodyRefHead, next);
                this.eCellDictHead = Arrays.copyOf(this.eCellDictHead, next);
                this.eCellBodyDictHead = Arrays.copyOf(this.eCellBodyDictHead, next);
                this.eCellSlabOff = Arrays.copyOf(this.eCellSlabOff, next);
                this.eCellSlabLen = Arrays.copyOf(this.eCellSlabLen, next);
            }
            this.eCellX[cellIdx] = cx;
            this.eCellY[cellIdx] = cy;
            this.eCellZ[cellIdx] = cz;
            this.eCellRecHead[cellIdx] = -1;
            this.eCellBodyRefHead[cellIdx] = -1;
            this.eCellDictHead[cellIdx] = -1;
            this.eCellBodyDictHead[cellIdx] = -1;
            this.eCellSlabOff[cellIdx] = 0;
            this.eCellSlabLen[cellIdx] = 0;
            this.entityCellToIdx.put(key, cellIdx);
            this.entityCellCount = cellIdx + 1;
            return cellIdx;
        }

        private void linkEntDictAdd(final int cellIdx, final DictSlotEntry entry) {
            final int dIdx = this.dictAddCount;
            if (dIdx >= this.dictAddEntries.length) {
                final int next = this.dictAddEntries.length << 1;
                this.dictAddEntries = Arrays.copyOf(this.dictAddEntries, next);
                this.dictAddNext = Arrays.copyOf(this.dictAddNext, next);
            }
            this.dictAddEntries[dIdx] = entry;
            this.dictAddNext[dIdx] = this.eCellDictHead[cellIdx];
            this.eCellDictHead[cellIdx] = dIdx;
            this.dictAddCount = dIdx + 1;
        }

        /** Records an {@code UPDATE_ATTRIBUTES}, {@code SET_EQUIPMENT}, or {@code SET_ENTITY_DATA} body into a 4 B {@code BODY_REF}. */
        public boolean recordBodyDictPacket(
            final Entity entity,
            final int kind2,
            final byte[] rawBodyBuf,
            final int rawBodyOff,
            final int rawBodyLen
        ) {
            final DictSlotEntry entEntry = this.dict.getOrInsert(entity, this.newlyInsertedScratch);
            if (entEntry == null) {
                return false;
            }
            final boolean entNew = this.newlyInsertedScratch[0];
            final BodyDictEntry bodyEntry = this.bodyDict.getOrInsert(kind2, rawBodyBuf, rawBodyOff, rawBodyLen, this.newlyInsertedScratch);
            if (bodyEntry == null) {
                return false;
            }
            final boolean bodyNew = this.newlyInsertedScratch[0];

            final int cellIdx = this.getOrCreateEntityCell(
                cellCoord(entity.getX()), cellCoord(entity.getY()), cellCoord(entity.getZ())
            );
            if (entNew) {
                this.linkEntDictAdd(cellIdx, entEntry);
            }
            if (bodyNew) {
                final int bdIdx = this.bodyDictAddCount;
                if (bdIdx >= this.bodyDictAddEntries.length) {
                    final int next = this.bodyDictAddEntries.length << 1;
                    this.bodyDictAddEntries = Arrays.copyOf(this.bodyDictAddEntries, next);
                    this.bodyDictAddNext = Arrays.copyOf(this.bodyDictAddNext, next);
                }
                this.bodyDictAddEntries[bdIdx] = bodyEntry;
                this.bodyDictAddNext[bdIdx] = this.eCellBodyDictHead[cellIdx];
                this.eCellBodyDictHead[cellIdx] = bdIdx;
                this.bodyDictAddCount = bdIdx + 1;
            }

            final int rIdx = this.bodyRefCount;
            if (rIdx >= this.bodyRefSlot16.length) {
                final int next = this.bodyRefSlot16.length << 1;
                this.bodyRefSlot16 = Arrays.copyOf(this.bodyRefSlot16, next);
                this.bodyRefWord16 = Arrays.copyOf(this.bodyRefWord16, next);
                this.bodyRefNext = Arrays.copyOf(this.bodyRefNext, next);
            }
            this.bodyRefSlot16[rIdx] = entEntry.slot16();
            this.bodyRefWord16[rIdx] = bodyEntry.bodyRef16();
            this.bodyRefNext[rIdx] = this.eCellBodyRefHead[cellIdx];
            this.eCellBodyRefHead[cellIdx] = rIdx;
            this.bodyRefCount = rIdx + 1;
            TOTAL_RECORDS_MERGED.incrementAndGet();
            return true;
        }

        public boolean recordPacket(final Entity entity, final Packet<? super ClientGamePacketListener> packet) {
            final DictSlotEntry entry = this.dict.getOrInsert(entity, this.newlyInsertedScratch);
            if (entry == null) {
                return false;
            }
            final int cx = cellCoord(entity.getX());
            final int cy = cellCoord(entity.getY());
            final int cz = cellCoord(entity.getZ());
            final int cellIdx = this.getOrCreateEntityCell(cx, cy, cz);

            final boolean entNewlyAdded = this.newlyInsertedScratch[0];
            if (entNewlyAdded) {
                this.linkEntDictAdd(cellIdx, entry);
            }

            final int entityId = entity.getId();
            int idx = this.entityToRecordIdx.get(entityId);
            if (idx < 0) {
                idx = this.recordCount;
                if (idx >= this.recSlot16.length) {
                    final int next = this.recSlot16.length << 1;
                    this.recEntityId = Arrays.copyOf(this.recEntityId, next);
                    this.recSlot16 = Arrays.copyOf(this.recSlot16, next);
                    this.recNewDict = Arrays.copyOf(this.recNewDict, next);
                    this.recFlags = Arrays.copyOf(this.recFlags, next);
                    this.recHeadYaw = Arrays.copyOf(this.recHeadYaw, next);
                    this.recDx = Arrays.copyOf(this.recDx, next);
                    this.recDy = Arrays.copyOf(this.recDy, next);
                    this.recDz = Arrays.copyOf(this.recDz, next);
                    this.recYaw = Arrays.copyOf(this.recYaw, next);
                    this.recPitch = Arrays.copyOf(this.recPitch, next);
                    this.recVxQ6 = Arrays.copyOf(this.recVxQ6, next);
                    this.recVyQ6 = Arrays.copyOf(this.recVyQ6, next);
                    this.recVzQ6 = Arrays.copyOf(this.recVzQ6, next);
                    this.recAbsX13 = Arrays.copyOf(this.recAbsX13, next);
                    this.recAbsY11 = Arrays.copyOf(this.recAbsY11, next);
                    this.recAbsZ13 = Arrays.copyOf(this.recAbsZ13, next);
                    this.recNext = Arrays.copyOf(this.recNext, next);
                }
                this.recEntityId[idx] = entityId;
                this.recSlot16[idx] = entry.slot16();
                this.recNewDict[idx] = entNewlyAdded;
                this.recFlags[idx] = 0;
                this.recHeadYaw[idx] = 0;
                this.recDx[idx] = 0;
                this.recDy[idx] = 0;
                this.recDz[idx] = 0;
                this.recYaw[idx] = 0;
                this.recPitch[idx] = 0;
                this.recVxQ6[idx] = 0;
                this.recVyQ6[idx] = 0;
                this.recVzQ6[idx] = 0;
                this.recAbsX13[idx] = 0;
                this.recAbsY11[idx] = 0;
                this.recAbsZ13[idx] = 0;
                this.recNext[idx] = this.eCellRecHead[cellIdx];
                this.eCellRecHead[cellIdx] = idx;
                this.entityToRecordIdx.put(entityId, idx);
                this.recordCount = idx + 1;
            }
            int flags = this.recFlags[idx];
            if (packet instanceof ClientboundEntityPositionSyncPacket sync) {
                final Vec3 pos = sync.position().endPosition();
                flags |= FLAG_HAS_ABS_POS;
                if (sync.onGround()) {
                    flags |= FLAG_ON_GROUND;
                }
                this.recAbsX13[idx] = (short) clampCellQ8(pos.x, cx);
                this.recAbsY11[idx] = (short) clampCellQ6(pos.y, cy);
                this.recAbsZ13[idx] = (short) clampCellQ8(pos.z, cz);
            } else if (packet instanceof ClientboundMoveEntityPacket move) {
                if (move.hasPosition()) {
                    final VecDelta vd = move.getPositionDelta();
                    int sumX = 0;
                    int sumY = 0;
                    int sumZ = 0;
                    if (vd instanceof VecDelta.Linear(short xa, short ya, short za)) {
                        sumX = xa;
                        sumY = ya;
                        sumZ = za;
                    } else if (vd instanceof VecDelta.Stepped(List<VecDelta.Stepped.DeltaStep> steps)) {
                        for (int s = 0, n = steps.size(); s < n; s++) {
                            final VecDelta.Stepped.DeltaStep step = steps.get(s);
                            sumX += step.xa();
                            sumY += step.ya();
                            sumZ += step.za();
                        }
                    } else {
                        return false;
                    }
                    flags |= FLAG_HAS_POS;
                    this.recDx[idx] = (short) clampSigned(this.recDx[idx] + sumX, 16);
                    this.recDy[idx] = (short) clampSigned(this.recDy[idx] + sumY, 16);
                    this.recDz[idx] = (short) clampSigned(this.recDz[idx] + sumZ, 16);
                }
                if (move.hasRotation()) {
                    flags |= FLAG_HAS_ROT;
                    this.recYaw[idx] = Mth.packDegrees(move.getYRot());
                    this.recPitch[idx] = Mth.packDegrees(move.getXRot());
                }
                if (move.isOnGround()) {
                    flags |= FLAG_ON_GROUND;
                }
            } else if (packet instanceof ClientboundRotateHeadPacket rot) {
                flags |= FLAG_HAS_HEAD_YAW;
                this.recHeadYaw[idx] = Mth.packDegrees(rot.getYHeadRot());
            } else if (packet instanceof ClientboundSwingAnimationPacket swing) {
                flags |= (swing.hand() == InteractionHand.OFF_HAND) ? FLAG_SWING_OFF : FLAG_SWING_MAIN;
            } else if (packet instanceof ClientboundAnimatePacket) {
                flags |= FLAG_SWING_MAIN;
            } else if (packet instanceof ClientboundHurtAnimationPacket) {
                flags |= FLAG_HURT;
            } else if (packet instanceof ClientboundSetEntityMotionPacket motion) {
                final Vec3 v = motion.movement();
                flags |= FLAG_HAS_VEL;
                this.recVxQ6[idx] = (byte) clampSigned((int) Math.round(v.x * 64.0D), 8);
                this.recVyQ6[idx] = (byte) clampSigned((int) Math.round(v.y * 64.0D), 8);
                this.recVzQ6[idx] = (byte) clampSigned((int) Math.round(v.z * 64.0D), 8);
            } else {
                return false;
            }
            this.recFlags[idx] = flags;
            TOTAL_RECORDS_MERGED.incrementAndGet();
            return true;
        }

        private void ensureCellSlabCapacity(final int needed) {
            if (needed <= this.cellSlab.length) {
                return;
            }
            int next = this.cellSlab.length;
            while (next < needed) {
                next <<= 1;
            }
            this.cellSlab = Arrays.copyOf(this.cellSlab, next);
        }

        /** Pass 1 (Prep, calm/lossless): encodes each active 32x32x32 entity cell ONCE into reused cellSlab. */
        public void prepareEntityCells() {
            this.prepareEntityCells(0, 0, 1.0D, 0);
        }

        /**
         * Pass 1 (Prep, density + uplink-adaptive): applies bounded stationary/jitter suppression on
         * redundant {@code CELL_ABS_POS} resyncs and deterministic cohort striding on non-combat
         * background entities while keeping combat, hurt, swing, and dict additions 20 Hz lossless ({@code S-001}).
         */
        public void prepareEntityCells(
            final int tickId,
            final int localCrowdSize,
            final double uplinkHeadroom,
            final int loadTier
        ) {
            final int inCellStride = computeInCellCohortStride(localCrowdSize, uplinkHeadroom, loadTier);
            final int posSkipTolQ8 = computePosSkipToleranceQ8(localCrowdSize, uplinkHeadroom, loadTier);
            final int posSkipTolY = posSkipTolQ8 >>> 2;
            if (this.lastAbsPosWord.size() > MAX_LAST_POS_CACHE_ENTRIES) {
                this.lastAbsPosWord.clear();
                this.lastAbsPosTick.clear();
            }

            this.cellSlabLen = 0;
            for (int c = 0; c < this.entityCellCount; c++) {
                final int cHash27 = cellHash27(this.eCellX[c], this.eCellY[c], this.eCellZ[c]);
                int nEntDict = 0;
                for (int d = this.eCellDictHead[c]; d >= 0; d = this.dictAddNext[d]) {
                    nEntDict++;
                }
                int nBodyDict = 0;
                int bodyDictBytes = 0;
                for (int bd = this.eCellBodyDictHead[c]; bd >= 0; bd = this.bodyDictAddNext[bd]) {
                    nBodyDict++;
                    bodyDictBytes += 4 + this.bodyDictAddEntries[bd].bodyBytes().length;
                }
                int nBodyRef = 0;
                for (int br = this.eCellBodyRefHead[c]; br >= 0; br = this.bodyRefNext[br]) {
                    nBodyRef++;
                }

                int nAbs = 0;
                int nFlat = 0;
                int nRotAct = 0;
                int nTiny = 0;
                int nPosRot = 0;
                int nFull = 0;
                int nVelZero = 0;
                int nVelQ6 = 0;

                for (int i = this.eCellRecHead[c]; i >= 0; i = this.recNext[i]) {
                    final int f = this.recFlags[i];
                    final boolean combatOrNew = this.recNewDict[i]
                        || (f & (FLAG_HURT | FLAG_SWING_MAIN | FLAG_SWING_OFF)) != 0;

                    if (inCellStride > 1 && !combatOrNew
                        && ((((this.recSlot16[i] + tickId) & 0x7FFFFFFF) % inCellStride) != 0)) {
                        TOTAL_COHORT_DEFERRALS.incrementAndGet();
                        continue;
                    }

                    if ((f & FLAG_HAS_VEL) != 0) {
                        if (this.recVxQ6[i] == 0 && this.recVyQ6[i] == 0 && this.recVzQ6[i] == 0) {
                            if (nVelZero >= this.velZeroIdx.length) {
                                this.velZeroIdx = Arrays.copyOf(this.velZeroIdx, this.velZeroIdx.length << 1);
                            }
                            this.velZeroIdx[nVelZero++] = i;
                        } else {
                            if (nVelQ6 >= this.velQ6Idx.length) {
                                this.velQ6Idx = Arrays.copyOf(this.velQ6Idx, this.velQ6Idx.length << 1);
                            }
                            this.velQ6Idx[nVelQ6++] = i;
                        }
                    }
                    if ((f & FLAG_HAS_ABS_POS) != 0) {
                        final int eid = this.recEntityId[i];
                        final int curX = this.recAbsX13[i] & 0x1FFF;
                        final int curY = this.recAbsY11[i] & 0x7FF;
                        final int curZ = this.recAbsZ13[i] & 0x1FFF;
                        final long curWord = packLastAbsPosWord(cHash27, curX, curY, curZ);
                        boolean skipStationary = false;
                        if (!combatOrNew) {
                            final long prevWord = this.lastAbsPosWord.get(eid);
                            if (prevWord != Long.MIN_VALUE) {
                                final int prevTick = this.lastAbsPosTick.get(eid);
                                final int age = tickId - prevTick;
                                if (age >= 0 && age < STATIONARY_KEYFRAME_TICKS
                                    && ((int) ((prevWord >>> 37) & 0x7FFFFFFL)) == cHash27) {
                                    final int px = (int) ((prevWord >>> 24) & 0x1FFFL);
                                    final int py = (int) ((prevWord >>> 13) & 0x7FFL);
                                    final int pz = (int) (prevWord & 0x1FFFL);
                                    if (Math.abs(curX - px) <= posSkipTolQ8
                                        && Math.abs(curZ - pz) <= posSkipTolQ8
                                        && Math.abs(curY - py) <= posSkipTolY) {
                                        skipStationary = true;
                                    }
                                }
                            }
                        }
                        if (skipStationary) {
                            TOTAL_STATIONARY_SKIPS.incrementAndGet();
                            continue;
                        }
                        this.lastAbsPosWord.put(eid, curWord);
                        this.lastAbsPosTick.put(eid, tickId);
                        if (nAbs >= this.absPosIdx.length) {
                            this.absPosIdx = Arrays.copyOf(this.absPosIdx, this.absPosIdx.length << 1);
                        }
                        this.absPosIdx[nAbs++] = i;
                        continue;
                    }
                    final int core = f & 0x7F;
                    if (core == 0) {
                        continue;
                    }
                    final boolean hasPos = (core & FLAG_HAS_POS) != 0;
                    final boolean hasRot = (core & FLAG_HAS_ROT) != 0;
                    final boolean hasHead = (core & FLAG_HAS_HEAD_YAW) != 0;
                    final boolean hasSwingOff = (core & FLAG_SWING_OFF) != 0;
                    final boolean hasAction = (core & (FLAG_SWING_MAIN | FLAG_SWING_OFF | FLAG_HURT)) != 0;

                    if (!hasPos && !hasRot) {
                        if (nRotAct >= this.rotActIdx.length) {
                            this.rotActIdx = Arrays.copyOf(this.rotActIdx, this.rotActIdx.length << 1);
                        }
                        this.rotActIdx[nRotAct++] = i;
                    } else if (hasPos && !hasRot && !hasHead && !hasAction && this.recDy[i] == 0
                        && this.recDx[i] >= FLAT_XZ_MIN && this.recDx[i] <= FLAT_XZ_MAX
                        && this.recDz[i] >= FLAT_XZ_MIN && this.recDz[i] <= FLAT_XZ_MAX) {
                        if (nFlat >= this.posFlatIdx.length) {
                            this.posFlatIdx = Arrays.copyOf(this.posFlatIdx, this.posFlatIdx.length << 1);
                        }
                        this.posFlatIdx[nFlat++] = i;
                    } else if (hasPos && !hasRot && !hasHead && !hasAction
                        && this.recDx[i] >= TINY_XZ_MIN && this.recDx[i] <= TINY_XZ_MAX
                        && this.recDy[i] >= TINY_Y_MIN && this.recDy[i] <= TINY_Y_MAX
                        && this.recDz[i] >= TINY_XZ_MIN && this.recDz[i] <= TINY_XZ_MAX) {
                        if (nTiny >= this.posTinyIdx.length) {
                            this.posTinyIdx = Arrays.copyOf(this.posTinyIdx, this.posTinyIdx.length << 1);
                        }
                        this.posTinyIdx[nTiny++] = i;
                    } else if (!hasSwingOff && (!hasHead || this.recHeadYaw[i] == this.recYaw[i])
                        && this.recDx[i] >= ROT_XZ_MIN && this.recDx[i] <= ROT_XZ_MAX
                        && this.recDy[i] >= ROT_Y_MIN && this.recDy[i] <= ROT_Y_MAX
                        && this.recDz[i] >= ROT_XZ_MIN && this.recDz[i] <= ROT_XZ_MAX) {
                        if (nPosRot >= this.posRotIdx.length) {
                            this.posRotIdx = Arrays.copyOf(this.posRotIdx, this.posRotIdx.length << 1);
                        }
                        this.posRotIdx[nPosRot++] = i;
                    } else {
                        if (nFull >= this.posFullIdx.length) {
                            this.posFullIdx = Arrays.copyOf(this.posFullIdx, this.posFullIdx.length << 1);
                        }
                        this.posFullIdx[nFull++] = i;
                    }
                }

                final int totalItems = nEntDict + nBodyDict + nAbs + nFlat + nRotAct
                    + nTiny + nPosRot + nFull + nVelZero + nVelQ6 + nBodyRef;
                if (totalItems == 0) {
                    this.eCellSlabOff[c] = 0;
                    this.eCellSlabLen[c] = 0;
                    continue;
                }
                final int blockLen = CELL_BLOCK_HEADER_BYTES
                    + nEntDict * DICT_ENTRY_BYTES
                    + bodyDictBytes
                    + nAbs * LANE_CELL_ABS_BYTES
                    + nFlat * LANE_POS_FLAT_BYTES
                    + nRotAct * LANE_ROT_ACT_BYTES
                    + nTiny * LANE_POS_TINY_BYTES
                    + nPosRot * LANE_POS_ROT_BYTES
                    + nFull * LANE_POS_FULL_BYTES
                    + nVelZero * LANE_VEL_ZERO_BYTES
                    + nVelQ6 * LANE_VEL_Q6_BYTES
                    + nBodyRef * LANE_BODY_REF_BYTES;
                final int base = this.cellSlabLen;
                this.ensureCellSlabCapacity(base + blockLen);
                final byte[] out = this.cellSlab;

                writeIntBE(out, base, this.eCellX[c]);
                writeIntBE(out, base + 4, this.eCellY[c]);
                writeIntBE(out, base + 8, this.eCellZ[c]);
                writeU16BE(out, base + 12, nEntDict);
                writeU16BE(out, base + 14, nBodyDict);
                writeU16BE(out, base + 16, bodyDictBytes);
                writeU16BE(out, base + 18, nAbs);
                writeU16BE(out, base + 20, nFlat);
                writeU16BE(out, base + 22, nRotAct);
                writeU16BE(out, base + 24, nTiny);
                writeU16BE(out, base + 26, nPosRot);
                writeU16BE(out, base + 28, nFull);
                writeU16BE(out, base + 30, nVelZero);
                writeU16BE(out, base + 32, nVelQ6);
                writeU16BE(out, base + 34, nBodyRef);

                int off = base + CELL_BLOCK_HEADER_BYTES;
                for (int d = this.eCellDictHead[c]; d >= 0; d = this.dictAddNext[d]) {
                    writeDictEntry(out, off, this.dictAddEntries[d]);
                    off += DICT_ENTRY_BYTES;
                }
                for (int bd = this.eCellBodyDictHead[c]; bd >= 0; bd = this.bodyDictAddNext[bd]) {
                    off = writeBodyDictEntry(out, off, this.bodyDictAddEntries[bd]);
                }
                for (int k = 0; k < nAbs; k++) {
                    final int i = this.absPosIdx[k];
                    final int f = this.recFlags[i];
                    final int f3 = (((f & FLAG_ON_GROUND) != 0) ? 1 : 0)
                        | (((f & FLAG_SWING_MAIN) != 0) ? 2 : 0)
                        | (((f & FLAG_HURT) != 0) ? 4 : 0);
                    final long p40 = (((long) (this.recAbsX13[i] & 0x1FFF)) << 27)
                        | (((long) (this.recAbsY11[i] & 0x7FF)) << 16)
                        | (((long) (this.recAbsZ13[i] & 0x1FFF)) << 3)
                        | (long) f3;
                    writeU16BE(out, off, this.recSlot16[i]);
                    writeLong40BE(out, off + 2, p40);
                    off += LANE_CELL_ABS_BYTES;
                }
                for (int k = 0; k < nFlat; k++) {
                    final int i = this.posFlatIdx[k];
                    final int p24 = ((this.recDx[i] & 0xFFF) << 12) | (this.recDz[i] & 0xFFF);
                    writeU16BE(out, off, this.recSlot16[i]);
                    out[off + 2] = (byte) ((p24 >>> 16) & 0xFF);
                    out[off + 3] = (byte) ((p24 >>> 8) & 0xFF);
                    out[off + 4] = (byte) (p24 & 0xFF);
                    off += LANE_POS_FLAT_BYTES;
                }
                for (int k = 0; k < nRotAct; k++) {
                    final int i = this.rotActIdx[k];
                    writeU16BE(out, off, this.recSlot16[i]);
                    out[off + 2] = this.recHeadYaw[i];
                    out[off + 3] = (byte) (this.recFlags[i] & 0x7F);
                    off += LANE_ROT_ACT_BYTES;
                }
                for (int k = 0; k < nTiny; k++) {
                    final int i = this.posTinyIdx[k];
                    final int packed = ((this.recDx[i] & 0x7FF) << 21)
                        | ((this.recDy[i] & 0x1FF) << 12)
                        | ((this.recDz[i] & 0x7FF) << 1)
                        | (((this.recFlags[i] & FLAG_ON_GROUND) != 0) ? 1 : 0);
                    writeU16BE(out, off, this.recSlot16[i]);
                    writeIntBE(out, off + 2, packed);
                    off += LANE_POS_TINY_BYTES;
                }
                for (int k = 0; k < nPosRot; k++) {
                    final int i = this.posRotIdx[k];
                    final int f = this.recFlags[i];
                    final int f3 = (((f & FLAG_ON_GROUND) != 0) ? 1 : 0)
                        | (((f & FLAG_SWING_MAIN) != 0) ? 2 : 0)
                        | (((f & FLAG_HURT) != 0) ? 4 : 0);
                    final int yaw6 = (this.recYaw[i] & 0xFF) >>> 2;
                    final int pitch5 = (this.recPitch[i] & 0xFF) >>> 3;
                    final long packed48 = (((long) (this.recDx[i] & 0xFFF)) << 36)
                        | (((long) (this.recDy[i] & 0x3FF)) << 26)
                        | (((long) (this.recDz[i] & 0xFFF)) << 14)
                        | (((long) yaw6) << 8)
                        | (((long) pitch5) << 3)
                        | (long) f3;
                    writeU16BE(out, off, this.recSlot16[i]);
                    writeLong48BE(out, off + 2, packed48);
                    off += LANE_POS_ROT_BYTES;
                }
                for (int k = 0; k < nFull; k++) {
                    final int i = this.posFullIdx[k];
                    writeU16BE(out, off, this.recSlot16[i]);
                    out[off + 2] = (byte) (this.recFlags[i] & 0x7F);
                    out[off + 3] = this.recHeadYaw[i];
                    writeU16BE(out, off + 4, this.recDx[i] & 0xFFFF);
                    writeU16BE(out, off + 6, this.recDy[i] & 0xFFFF);
                    writeU16BE(out, off + 8, this.recDz[i] & 0xFFFF);
                    out[off + 10] = this.recYaw[i];
                    out[off + 11] = this.recPitch[i];
                    off += LANE_POS_FULL_BYTES;
                }
                for (int k = 0; k < nVelZero; k++) {
                    writeU16BE(out, off, this.recSlot16[this.velZeroIdx[k]]);
                    off += LANE_VEL_ZERO_BYTES;
                }
                for (int k = 0; k < nVelQ6; k++) {
                    final int i = this.velQ6Idx[k];
                    writeU16BE(out, off, this.recSlot16[i]);
                    out[off + 2] = this.recVxQ6[i];
                    out[off + 3] = this.recVyQ6[i];
                    out[off + 4] = this.recVzQ6[i];
                    off += LANE_VEL_Q6_BYTES;
                }
                for (int br = this.eCellBodyRefHead[c]; br >= 0; br = this.bodyRefNext[br]) {
                    writeU16BE(out, off, this.bodyRefSlot16[br]);
                    writeU16BE(out, off + 2, this.bodyRefWord16[br]);
                    off += LANE_BODY_REF_BYTES;
                }
                this.eCellSlabOff[c] = base;
                this.eCellSlabLen[c] = blockLen;
                this.cellSlabLen = base + blockLen;
            }
        }

        /** Pass 2 (Batched Send): assembles ONE OP_WAVE_CUBIC frame per occupied viewer cell. */
        public byte @Nullable [] buildCubicWaveForViewerCell(
            final int vCellIdx,
            final int tickId,
            final int outerCellStride
        ) {
            return this.buildCubicWaveForViewerCell(vCellIdx, tickId, outerCellStride, 0, 1.0D, 0);
        }

        /**
         * Pass 2 (Batched Send, density + uplink-adaptive): tightens {@code cubicRangeCells}
         * ({@code 2 -> 1} at {@code > 160p} or severe pressure) and applies extra adjacent/outer-cell
         * striding without ever dropping cells carrying inline dict additions or body-ref state changes.
         */
        public byte @Nullable [] buildCubicWaveForViewerCell(
            final int vCellIdx,
            final int tickId,
            final int outerCellStride,
            final int localCrowdSize,
            final double uplinkHeadroom,
            final int loadTier
        ) {
            final int vcx = this.vCellX[vCellIdx];
            final int vcy = this.vCellY[vCellIdx];
            final int vcz = this.vCellZ[vCellIdx];
            final int maxRangeCells = computeCubicRangeCells(localCrowdSize, uplinkHeadroom, loadTier);
            final int adjCellExtraStride = (localCrowdSize > 96 || uplinkHeadroom < 0.50D || loadTier >= 2) ? 2 : 1;
            final int farCellStride = Math.max(
                Math.max(1, outerCellStride),
                (localCrowdSize > 96 || uplinkHeadroom < 0.65D || loadTier >= 1) ? 4 : 2
            );

            int selCount = 0;
            int payloadLen = WAVE_CUBIC_HEADER_BYTES;
            for (int c = 0; c < this.entityCellCount; c++) {
                final int len = this.eCellSlabLen[c];
                if (len <= 0) {
                    continue;
                }
                final int dcx = Math.abs(this.eCellX[c] - vcx);
                final int dcy = Math.abs(this.eCellY[c] - vcy);
                final int dcz = Math.abs(this.eCellZ[c] - vcz);
                final int distCheb = Math.max(dcx, Math.max(dcy, dcz));
                final boolean hasCriticalMeta = this.eCellDictHead[c] >= 0
                    || this.eCellBodyDictHead[c] >= 0
                    || this.eCellBodyRefHead[c] >= 0;
                if (distCheb > maxRangeCells) {
                    if (!(distCheb <= CUBIC_RANGE_CELLS && hasCriticalMeta)) {
                        continue;
                    }
                }
                if (!hasCriticalMeta) {
                    if (distCheb == 1 && adjCellExtraStride > 1) {
                        final int phase = (tickId + this.eCellX[c] * 31 + this.eCellZ[c] * 17) & 0x7FFFFFFF;
                        if ((phase % adjCellExtraStride) != 0) {
                            continue;
                        }
                    } else if (distCheb >= 2 && farCellStride > 1) {
                        final int phase = (tickId + this.eCellX[c] * 31 + this.eCellZ[c] * 17) & 0x7FFFFFFF;
                        if ((phase % farCellStride) != 0) {
                            continue;
                        }
                    }
                }
                if (selCount >= this.selectedCellsScratch.length) {
                    this.selectedCellsScratch = Arrays.copyOf(this.selectedCellsScratch, this.selectedCellsScratch.length << 1);
                }
                this.selectedCellsScratch[selCount++] = c;
                payloadLen += len;
            }
            if (selCount == 0) {
                return null;
            }
            final byte[] out = new byte[payloadLen];
            out[0] = OP_WAVE_CUBIC;
            out[1] = PROTOCOL_VERSION;
            out[2] = 0;
            out[3] = 0;
            writeIntBE(out, 4, tickId);
            writeU16BE(out, 8, selCount);
            int off = WAVE_CUBIC_HEADER_BYTES;
            for (int k = 0; k < selCount; k++) {
                final int c = this.selectedCellsScratch[k];
                final int len = this.eCellSlabLen[c];
                System.arraycopy(this.cellSlab, this.eCellSlabOff[c], out, off, len);
                off += len;
            }
            return out;
        }

        /** Standalone flush used by headless unit tests. */
        public void flushAndReset(final int tickId) {
            try {
                if (this.targetCount > 0 && (this.recordCount > 0 || this.bodyRefCount > 0)) {
                    this.prepareEntityCells();
                    for (int vc = 0; vc < this.viewerCellCount; vc++) {
                        final byte[] waveFrame = this.buildCubicWaveForViewerCell(vc, tickId, 1);
                        if (waveFrame == null) {
                            continue;
                        }
                        final ClientboundCustomPayloadPacket wavePkt =
                            new ClientboundCustomPayloadPacket(new DiscardedPayload(CHANNEL_ID, waveFrame));
                        for (int t = this.vCellHead[vc]; t >= 0; t = this.targetNext[t]) {
                            final ServerPlayerConnection viewer = this.targets[t];
                            if (viewer != null) {
                                viewer.send(wavePkt);
                                TOTAL_WAVES_SENT.incrementAndGet();
                                TOTAL_WIRE_BYTES.addAndGet(waveFrame.length);
                            }
                        }
                    }
                }
                if (this.wpCount > 0 && this.wpTargetCount > 0) {
                    final byte[] wpFrame = this.buildWaypointWave(tickId);
                    if (wpFrame != null) {
                        final ClientboundCustomPayloadPacket wpPkt =
                            new ClientboundCustomPayloadPacket(new DiscardedPayload(CHANNEL_ID, wpFrame));
                        for (int i = 0; i < this.wpTargetCount; i++) {
                            final ServerPlayerConnection viewer = this.wpTargets[i];
                            if (viewer != null) {
                                viewer.send(wpPkt);
                                TOTAL_WAVES_SENT.incrementAndGet();
                                TOTAL_WIRE_BYTES.addAndGet(wpFrame.length);
                            }
                        }
                    }
                }
            } finally {
                this.resetTick();
            }
        }

        public void recordWaveMetrics(final int viewersSent, final long totalBytes) {
            if (viewersSent > 0) {
                TOTAL_WAVES_SENT.addAndGet(viewersSent);
            }
            if (totalBytes > 0L) {
                TOTAL_WIRE_BYTES.addAndGet(totalBytes);
            }
        }

        public void resetTick() {
            if (this.dictAddCount > 0) {
                Arrays.fill(this.dictAddEntries, 0, this.dictAddCount, null);
                this.dictAddCount = 0;
            }
            if (this.bodyDictAddCount > 0) {
                Arrays.fill(this.bodyDictAddEntries, 0, this.bodyDictAddCount, null);
                this.bodyDictAddCount = 0;
            }
            if (this.recordCount > 0) {
                this.entityToRecordIdx.clear();
                this.recordCount = 0;
            }
            this.bodyRefCount = 0;
            if (this.entityCellCount > 0) {
                this.entityCellToIdx.clear();
                this.entityCellCount = 0;
            }
            if (this.viewerCellCount > 0) {
                this.viewerCellToIdx.clear();
                this.viewerCellCount = 0;
            }
            if (!this.registeredTargets.isEmpty()) {
                this.registeredTargets.clear();
            }
            if (this.targetCount > 0) {
                Arrays.fill(this.targets, 0, this.targetCount, null);
                this.targetCount = 0;
            }
            if (this.wpDictAddCount > 0) {
                Arrays.fill(this.wpDictAdds, 0, this.wpDictAddCount, null);
                this.wpDictAddCount = 0;
            }
            this.wpCount = 0;
            if (!this.wpRegisteredTargets.isEmpty()) {
                this.wpRegisteredTargets.clear();
            }
            if (this.wpTargetCount > 0) {
                Arrays.fill(this.wpTargets, 0, this.wpTargetCount, null);
                this.wpTargetCount = 0;
            }
            this.cellSlabLen = 0;
            if (this.cellSlab.length > 262_144) {
                this.cellSlab = new byte[8192];
            }
        }

        public int recordCount() {
            return this.recordCount;
        }
    }

    public static long totalWavesSent() {
        return TOTAL_WAVES_SENT.get();
    }

    public static long totalRecordsMerged() {
        return TOTAL_RECORDS_MERGED.get();
    }

    public static long totalDictResyncSent() {
        return TOTAL_DICT_RESYNC_SENT.get();
    }

    public static long totalWireBytes() {
        return TOTAL_WIRE_BYTES.get();
    }

    public static long totalStationarySkips() {
        return TOTAL_STATIONARY_SKIPS.get();
    }

    public static long totalCohortDeferrals() {
        return TOTAL_COHORT_DEFERRALS.get();
    }

    public static void resetForTest() {
        GLOBAL_DICT.clear();
        GLOBAL_BODY_DICT.clear();
        NEGOTIATED_CLIENTS.clear();
        TOTAL_WAVES_SENT.set(0L);
        TOTAL_RECORDS_MERGED.set(0L);
        TOTAL_DICT_RESYNC_SENT.set(0L);
        TOTAL_WIRE_BYTES.set(0L);
        TOTAL_STATIONARY_SKIPS.set(0L);
        TOTAL_COHORT_DEFERRALS.set(0L);
    }
}
