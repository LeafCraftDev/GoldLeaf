package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerPlayerConnection;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GoldLeaf shard-side sender for the capability-negotiated {@code quicksilver:entity_fanout}
 * proxy-side entity broadcast fan-out channel ({@code quicksilver-ADR-001},
 * {@code goldleaf-ADR-036}, {@code goldleaf-ADR-051}).
 *
 * <p>Mirrors {@link QuicksilverChunkRefSender}: once {@code Quicksilver} sends
 * {@link #OP_CAPABILITY_HELLO} on backend connect, crowded cosmetic entity waves are coalesced
 * per tick and transmitted once per viewer group ({@code O(N)}) over the carrier TCP stream
 * instead of {@code O(N^2)} per-viewer copies. Any non-capable or intercepted viewer
 * ({@link ConnectionInterceptorGuard}) transparently falls back to standard per-viewer
 * {@link EventLoopBroadcastWave} delivery ({@code S-004}). All per-player capability state and
 * per-tick batch references are cleared on disconnect and tick end ({@code S-002}).</p>
 *
 * @governedBy quicksilver-ADR-001, goldleaf-ADR-036, goldleaf-ADR-051, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
public final class QuicksilverEntityFanOutSender {

    private static final Logger LOGGER = LoggerFactory.getLogger(QuicksilverEntityFanOutSender.class);

    public static final String CHANNEL = "quicksilver:entity_fanout";
    public static final Identifier CHANNEL_ID = Identifier.parse(CHANNEL);
    public static final byte PROTOCOL_VERSION = 0x01;

    public static final byte OP_CAPABILITY_HELLO = 0x01;
    public static final byte OP_GROUP_UPSERT = 0x02;
    public static final byte OP_GROUP_DELTA = 0x03;
    public static final byte OP_FANOUT_WAVE = 0x04;
    public static final byte OP_GROUP_REMOVE = 0x05;
    public static final byte OP_FANOUT_BATCH = 0x06;
    public static final byte OP_UPLINK_HINT = 0x07;
    public static final int UPLINK_HINT_WIRE_BYTES = 18; // [ver:1][op:1][wanTxKbps:4][wanBudgetKbps:4][lanTxKbps:4][negRatioPpm:4]

    public static final int DEFAULT_MAX_WAVE_BYTES = 262_144;
    public static final int MAX_ALLOWED_WAVE_BYTES = 900_000;
    public static final int MAX_VIEWERS_PER_GROUP = 4096;
    public static final int MAX_PACKETS_PER_WAVE = 2048;

    private static final QuicksilverEntityFanOutSender GLOBAL = new QuicksilverEntityFanOutSender();
    private static final AtomicInteger NEXT_GROUP_ID = new AtomicInteger(1);

    private final ConcurrentHashMap<UUID, Integer> capablePlayers = new ConcurrentHashMap<>();
    private final AtomicLong totalWavesSent = new AtomicLong();
    private final AtomicLong totalPacketsFannedOut = new AtomicLong();
    private final AtomicLong totalShardBytesSent = new AtomicLong();
    private final AtomicLong totalClientBytesEquivalent = new AtomicLong();

    public static QuicksilverEntityFanOutSender global() {
        return GLOBAL;
    }

    public static boolean isConfigEnabled() {
        return GoldLeafConfig.get().network.quicksilverEntityFanoutEnabled;
    }

    public static int minViewers() {
        return Math.max(2, GoldLeafConfig.get().network.quicksilverEntityFanoutMinViewers);
    }

    public boolean isCapable(final @Nullable UUID playerId) {
        return playerId != null && this.capablePlayers.containsKey(playerId);
    }

    public int maxWaveBytes(final @Nullable UUID playerId) {
        if (playerId == null) {
            return DEFAULT_MAX_WAVE_BYTES;
        }
        return this.capablePlayers.getOrDefault(playerId, DEFAULT_MAX_WAVE_BYTES);
    }

    public boolean hasAnyCapablePlayer() {
        return !this.capablePlayers.isEmpty();
    }

    public void markCapable(final UUID playerId, final int maxWaveBytes) {
        Objects.requireNonNull(playerId, "playerId");
        final int clamped = Math.max(4096, Math.min(maxWaveBytes, MAX_ALLOWED_WAVE_BYTES));
        this.capablePlayers.put(playerId, clamped);
    }

    /** Releases capability state on player disconnect ({@code S-002}). */
    public void onPlayerQuit(final @Nullable UUID playerId) {
        if (playerId != null) {
            this.capablePlayers.remove(playerId);
        }
    }

    /**
     * Handles an inbound {@code quicksilver:entity_fanout} plugin message from {@code Quicksilver}.
     * Only {@link #OP_CAPABILITY_HELLO} is expected from proxy to shard; malformed payloads are
     * logged and ignored fail-closed ({@code S-004}).
     */
    public boolean handleCustomPayload(final ServerGamePacketListenerImpl connection, final byte[] data) {
        if (connection == null || connection.player == null || data == null) {
            return false;
        }
        if (data.length == UPLINK_HINT_WIRE_BYTES
            && data[0] == PROTOCOL_VERSION
            && data[1] == OP_UPLINK_HINT) {
            return handleProxyUplinkHint(data, System.nanoTime());
        }
        final int maxBytes = decodeCapabilityHelloMaxBytes(data);
        if (maxBytes <= 0) {
            LOGGER.warn(
                "[GoldLeaf-EntityFanOut S-004] Ignoring malformed quicksilver:entity_fanout payload from {} (len={})",
                connection.player.getScoreboardName(),
                data.length
            );
            return true;
        }
        this.markCapable(connection.player.getUUID(), maxBytes);
        return true;
    }

    /**
     * Decodes a {@code Proxy -> Shard} {@link #OP_UPLINK_HINT} frame and publishes it to
     * {@link OutboundBandwidthTelemetry} ({@code goldleaf-ADR-063}, {@code S-004}).
     */
    public static boolean handleProxyUplinkHint(final byte @Nullable [] data, final long nowNanos) {
        if (data == null || data.length != UPLINK_HINT_WIRE_BYTES
            || data[0] != PROTOCOL_VERSION || data[1] != OP_UPLINK_HINT) {
            return false;
        }
        final ByteBuffer buf = ByteBuffer.wrap(data);
        buf.position(2);
        final long wanTxKbps = Integer.toUnsignedLong(buf.getInt());
        final long wanBudgetKbps = Integer.toUnsignedLong(buf.getInt());
        final long lanTxKbps = Integer.toUnsignedLong(buf.getInt());
        final int negPpm = buf.getInt();
        if (negPpm < 0 || negPpm > 1_000_000) {
            return false;
        }
        OutboundBandwidthTelemetry.global().publishProxyUplinkHint(
            wanTxKbps / 1000.0D,
            wanBudgetKbps / 1000.0D,
            lanTxKbps / 1000.0D,
            negPpm / 1_000_000.0D,
            nowNanos
        );
        return true;
    }

    /** Encodes a {@code Proxy -> Shard} {@link #OP_UPLINK_HINT} payload. */
    public static byte[] encodeUplinkHint(
        final int wanTxKbps,
        final int wanBudgetKbps,
        final int lanTxKbps,
        final double negotiatedClientFraction
    ) {
        final int negPpm = (int) Math.round(Math.max(0.0D, Math.min(1.0D, negotiatedClientFraction)) * 1_000_000.0D);
        final ByteBuffer buf = ByteBuffer.allocate(UPLINK_HINT_WIRE_BYTES);
        buf.put(PROTOCOL_VERSION);
        buf.put(OP_UPLINK_HINT);
        buf.putInt(Math.max(0, wanTxKbps));
        buf.putInt(Math.max(0, wanBudgetKbps));
        buf.putInt(Math.max(0, lanTxKbps));
        buf.putInt(negPpm);
        return buf.array();
    }

    /**
     * Decodes a {@code Proxy -> Shard} {@link #OP_CAPABILITY_HELLO} payload, returning
     * {@code maxWaveBytes} or {@code -1} if malformed ({@code S-004}).
     */
    public static int decodeCapabilityHelloMaxBytes(final byte @Nullable [] data) {
        if (data == null || data.length != 7) {
            return -1;
        }
        if (data[0] != PROTOCOL_VERSION || data[1] != OP_CAPABILITY_HELLO) {
            return -1;
        }
        final int maxBytes = ((data[2] & 0xFF) << 24)
            | ((data[3] & 0xFF) << 16)
            | ((data[4] & 0xFF) << 8)
            | (data[5] & 0xFF);
        if (maxBytes < 4096 || maxBytes > MAX_ALLOWED_WAVE_BYTES) {
            return -1;
        }
        return maxBytes;
    }

    /** Encodes a {@link #OP_GROUP_UPSERT} wire frame matching {@code QuicksilverEntityFanOutCodec}. */
    public static byte[] encodeGroupUpsert(final int groupId, final UUID[] members, final int count) {
        if (count < 0 || count > MAX_VIEWERS_PER_GROUP || count > members.length) {
            throw new IllegalArgumentException("Invalid viewer count: " + count);
        }
        final ByteBuffer buf = ByteBuffer.allocate(8 + count * 16);
        buf.put(PROTOCOL_VERSION);
        buf.put(OP_GROUP_UPSERT);
        buf.putInt(groupId);
        buf.putShort((short) count);
        for (int i = 0; i < count; i++) {
            final UUID id = members[i];
            buf.putLong(id.getMostSignificantBits());
            buf.putLong(id.getLeastSignificantBits());
        }
        return buf.array();
    }

    /** Encodes a {@link #OP_GROUP_DELTA} wire frame matching {@code QuicksilverEntityFanOutCodec}. */
    public static byte[] encodeGroupDelta(
        final int groupId,
        final List<UUID> added,
        final List<UUID> removed
    ) {
        if (added.size() > MAX_VIEWERS_PER_GROUP || removed.size() > MAX_VIEWERS_PER_GROUP) {
            throw new IllegalArgumentException("Group delta exceeds max viewers");
        }
        final ByteBuffer buf = ByteBuffer.allocate(10 + (added.size() + removed.size()) * 16);
        buf.put(PROTOCOL_VERSION);
        buf.put(OP_GROUP_DELTA);
        buf.putInt(groupId);
        buf.putShort((short) added.size());
        for (final UUID id : added) {
            buf.putLong(id.getMostSignificantBits());
            buf.putLong(id.getLeastSignificantBits());
        }
        buf.putShort((short) removed.size());
        for (final UUID id : removed) {
            buf.putLong(id.getMostSignificantBits());
            buf.putLong(id.getLeastSignificantBits());
        }
        return buf.array();
    }

    /** Encodes a {@link #OP_GROUP_REMOVE} wire frame. */
    public static byte[] encodeGroupRemove(final int groupId) {
        final ByteBuffer buf = ByteBuffer.allocate(6);
        buf.put(PROTOCOL_VERSION);
        buf.put(OP_GROUP_REMOVE);
        buf.putInt(groupId);
        return buf.array();
    }

    /**
     * Encodes a slice {@code packets[fromIdx..toIdx)} into an {@link #OP_FANOUT_WAVE} payload
     * matching {@code QuicksilverEntityFanOutCodec}.
     */
    public static byte[] encodeFanOutWave(
        final int groupId,
        final @Nullable UUID excludeViewerUuid,
        final List<byte[]> packets,
        final int fromIdx,
        final int toIdx
    ) {
        final int pktCount = toIdx - fromIdx;
        if (pktCount <= 0 || pktCount > MAX_PACKETS_PER_WAVE) {
            throw new IllegalArgumentException("Invalid fan-out wave packet count: " + pktCount);
        }
        int totalBytes = 9 + (excludeViewerUuid != null ? 16 : 0);
        for (int i = fromIdx; i < toIdx; i++) {
            totalBytes += 4 + packets.get(i).length;
        }
        final ByteBuffer buf = ByteBuffer.allocate(totalBytes);
        buf.put(PROTOCOL_VERSION);
        buf.put(OP_FANOUT_WAVE);
        buf.putInt(groupId);
        if (excludeViewerUuid != null) {
            buf.put((byte) 1);
            buf.putLong(excludeViewerUuid.getMostSignificantBits());
            buf.putLong(excludeViewerUuid.getLeastSignificantBits());
        } else {
            buf.put((byte) 0);
        }
        buf.putShort((short) pktCount);
        for (int i = fromIdx; i < toIdx; i++) {
            final byte[] raw = packets.get(i);
            buf.putInt(raw.length);
            buf.put(raw);
        }
        return buf.array();
    }

    /** Encodes a slice of per-packet-excluded packets into a single {@link #OP_FANOUT_BATCH} frame. */
    public static byte[] encodeFanOutBatch(
        final int groupId,
        final List<@Nullable UUID> excludes,
        final List<byte[]> packets,
        final int fromIdx,
        final int toIdx
    ) {
        final int pktCount = toIdx - fromIdx;
        if (pktCount <= 0 || pktCount > MAX_PACKETS_PER_WAVE) {
            throw new IllegalArgumentException("Invalid fan-out batch packet count: " + pktCount);
        }
        int totalBytes = 8;
        for (int i = fromIdx; i < toIdx; i++) {
            totalBytes += 1 + (excludes.get(i) != null ? 16 : 0) + 4 + packets.get(i).length;
        }
        final ByteBuffer buf = ByteBuffer.allocate(totalBytes);
        buf.put(PROTOCOL_VERSION);
        buf.put(OP_FANOUT_BATCH);
        buf.putInt(groupId);
        buf.putShort((short) pktCount);
        for (int i = fromIdx; i < toIdx; i++) {
            final UUID excl = excludes.get(i);
            if (excl != null) {
                buf.put((byte) 1);
                buf.putLong(excl.getMostSignificantBits());
                buf.putLong(excl.getLeastSignificantBits());
            } else {
                buf.put((byte) 0);
            }
            final byte[] raw = packets.get(i);
            buf.putInt(raw.length);
            buf.put(raw);
        }
        return buf.array();
    }

    public static void sendPluginPayload(final ServerPlayerConnection carrier, final byte[] payload) {
        OutboundBandwidthTelemetry.global().recordOutboundBytes(
            OutboundBandwidthTelemetry.TRAFFIC_CLASS_LAN_REPLICATION,
            payload.length
        );
        carrier.send(new ClientboundCustomPayloadPacket(new DiscardedPayload(CHANNEL_ID, payload)));
    }

    public long totalWavesSent() {
        return this.totalWavesSent.get();
    }

    public long totalPacketsFannedOut() {
        return this.totalPacketsFannedOut.get();
    }

    public long totalShardBytesSent() {
        return this.totalShardBytesSent.get();
    }

    public long totalClientBytesEquivalent() {
        return this.totalClientBytesEquivalent.get();
    }

    /**
     * {@code TickThread}-confined per-tick batch coalescer grouping multiple entity movement
     * packets targeting the same viewer group into single {@link #OP_FANOUT_WAVE} frames.
     * Cleared unconditionally at {@code endTrackerTickBatch()} ({@code S-002}).
     */
    public static final class TickBatch {

        private static final int MAX_SYNCED_GROUPS = 256;

        private static final class SyncedGroup {
            final int groupId;
            final UUID[] members;
            final long xorFp;
            final long sumFp;
            boolean syncedToProxy;

            SyncedGroup(final int groupId, final UUID[] members, final long xorFp, final long sumFp) {
                this.groupId = groupId;
                this.members = members;
                this.xorFp = xorFp;
                this.sumFp = sumFp;
            }

            boolean matches(final UUID[] candidate, final int count, final long xor, final long sum) {
                if (this.members.length != count || this.xorFp != xor || this.sumFp != sum) {
                    return false;
                }
                for (int i = 0; i < count; i++) {
                    if (!this.members[i].equals(candidate[i])) {
                        return false;
                    }
                }
                return true;
            }
        }

        private static final class PendingWave {
            final SyncedGroup group;
            @Nullable ServerPlayerConnection carrier;
            int maxWaveBytes;
            boolean hasMixedExcludes;
            @Nullable UUID uniformExclude;
            boolean uniformExcludeSet;
            final ArrayList<@Nullable UUID> excludes = new ArrayList<>(32);
            final ArrayList<byte[]> packets = new ArrayList<>(32);

            PendingWave(
                final SyncedGroup group,
                final ServerPlayerConnection carrier,
                final int maxWaveBytes
            ) {
                this.group = group;
                this.carrier = carrier;
                this.maxWaveBytes = maxWaveBytes;
            }

            void addPacket(final @Nullable UUID excludeUuid, final byte[] rawPlayPacket) {
                if (!this.uniformExcludeSet) {
                    this.uniformExclude = excludeUuid;
                    this.uniformExcludeSet = true;
                } else if (!Objects.equals(this.uniformExclude, excludeUuid)) {
                    this.hasMixedExcludes = true;
                }
                this.excludes.add(excludeUuid);
                this.packets.add(rawPlayPacket);
            }
        }

        private final Long2ObjectOpenHashMap<SyncedGroup> syncedGroups = new Long2ObjectOpenHashMap<>(64);
        private final it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<PendingWave> pendingWaves =
            new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>(32);
        private final QuicksilverEntityFanOutSender owner;

        public TickBatch(final QuicksilverEntityFanOutSender owner) {
            this.owner = Objects.requireNonNull(owner, "owner");
        }

        /**
         * Enqueues a single pre-serialized Play packet for proxy-side fan-out to
         * {@code members[0..memberCount-1]} (excluding {@code excludeUuid} if non-null).
         * All packets targeting the same viewer group coalesce into a single frame per tick.
         */
        public void enqueue(
            final UUID[] members,
            final int memberCount,
            final @Nullable UUID excludeUuid,
            final ServerPlayerConnection carrier,
            final byte[] rawPlayPacket,
            final int maxWaveBytes
        ) {
            if (memberCount <= 0 || memberCount > MAX_VIEWERS_PER_GROUP || rawPlayPacket.length == 0) {
                return;
            }
            long xor = 0L;
            long sum = 0L;
            for (int i = 0; i < memberCount; i++) {
                final UUID id = members[i];
                final long h = id.getMostSignificantBits() ^ Long.rotateLeft(id.getLeastSignificantBits(), 23);
                xor ^= h;
                sum += h;
            }
            final long key = xor ^ Long.rotateLeft(sum, 17) ^ ((long) memberCount * 0x9E3779B97F4A7C15L);
            SyncedGroup group = this.syncedGroups.get(key);
            if (group == null || !group.matches(members, memberCount, xor, sum)) {
                if (this.syncedGroups.size() >= MAX_SYNCED_GROUPS) {
                    this.syncedGroups.clear();
                }
                final UUID[] copy = new UUID[memberCount];
                System.arraycopy(members, 0, copy, 0, memberCount);
                group = new SyncedGroup(NEXT_GROUP_ID.getAndIncrement(), copy, xor, sum);
                this.syncedGroups.put(key, group);
            }

            PendingWave wave = this.pendingWaves.get(group.groupId);
            if (wave == null) {
                wave = new PendingWave(group, carrier, Math.max(4096, Math.min(maxWaveBytes, MAX_ALLOWED_WAVE_BYTES)));
                this.pendingWaves.put(group.groupId, wave);
            } else {
                wave.carrier = carrier;
                wave.maxWaveBytes = Math.min(wave.maxWaveBytes, Math.max(4096, Math.min(maxWaveBytes, MAX_ALLOWED_WAVE_BYTES)));
            }
            wave.addPacket(excludeUuid, rawPlayPacket);
        }

        /** Flushes all coalesced waves using standard Minecraft custom payload packets. */
        public void flushAndReset() {
            this.flushAndReset(QuicksilverEntityFanOutSender::sendPluginPayload);
        }

        /** Flushes all coalesced waves through a custom payload sink (production + unit tests). */
        public void flushAndReset(final BiConsumer<ServerPlayerConnection, byte[]> sink) {
            if (this.pendingWaves.isEmpty()) {
                return;
            }
            try {
                for (final PendingWave wave : this.pendingWaves.values()) {
                    final ServerPlayerConnection carrier = wave.carrier;
                    if (carrier == null || wave.packets.isEmpty()) {
                        continue;
                    }
                    final SyncedGroup group = wave.group;
                    if (!group.syncedToProxy) {
                        final byte[] upsert = encodeGroupUpsert(group.groupId, group.members, group.members.length);
                        sink.accept(carrier, upsert);
                        this.owner.totalShardBytesSent.addAndGet(upsert.length);
                        group.syncedToProxy = true;
                    }

                    final boolean useBatchOpcode = wave.hasMixedExcludes;
                    final int limitBytes = Math.max(4096, wave.maxWaveBytes);
                    final int totalPkts = wave.packets.size();
                    int start = 0;
                    while (start < totalPkts) {
                        int end = start;
                        int bytes = useBatchOpcode ? 8 : (9 + (wave.uniformExclude != null ? 16 : 0));
                        long rawSum = 0L;
                        while (end < totalPkts && (end - start) < MAX_PACKETS_PER_WAVE) {
                            final int pLen = wave.packets.get(end).length;
                            final int perPktOverhead = useBatchOpcode
                                ? (1 + (wave.excludes.get(end) != null ? 16 : 0) + 4)
                                : 4;
                            if (end > start && bytes + perPktOverhead + pLen > limitBytes) {
                                break;
                            }
                            bytes += perPktOverhead + pLen;
                            rawSum += pLen;
                            end++;
                        }
                        final byte[] frame = useBatchOpcode
                            ? encodeFanOutBatch(group.groupId, wave.excludes, wave.packets, start, end)
                            : encodeFanOutWave(group.groupId, wave.uniformExclude, wave.packets, start, end);
                        sink.accept(carrier, frame);
                        final int effectiveViewers = (!useBatchOpcode && wave.uniformExclude == null)
                            ? group.members.length
                            : Math.max(1, group.members.length - 1);
                        this.owner.totalWavesSent.incrementAndGet();
                        this.owner.totalPacketsFannedOut.addAndGet((long) (end - start) * effectiveViewers);
                        this.owner.totalShardBytesSent.addAndGet(frame.length);
                        this.owner.totalClientBytesEquivalent.addAndGet(rawSum * effectiveViewers);
                        start = end;
                    }
                }
            } finally {
                for (final PendingWave wave : this.pendingWaves.values()) {
                    wave.carrier = null;
                    wave.excludes.clear();
                    wave.packets.clear();
                }
                this.pendingWaves.clear();
            }
        }

        public int pendingWaveCount() {
            return this.pendingWaves.size();
        }
    }
}
