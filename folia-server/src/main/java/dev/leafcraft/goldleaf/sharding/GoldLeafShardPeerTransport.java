package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.DatagramChannel;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 non-blocking {@code LSHD} v1 ({@code 0x4C534844}) peer mesh transport and binary codec
 * for GoldLeaf's native sharding engine ({@code goldleaf-ADR-001} Stage 4, {@code S-002},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Supports either a live UDP {@link DatagramChannel} I/O loop on a dedicated daemon thread
 * (never touching Folia tick threads) or an injectable loopback {@link BiConsumer} for
 * deterministic unit tests. Multiplexes Tier 4 chunk probes ({@code 0x0D}/{@code 0x0E}) alongside
 * native sharding control/data frames ({@code 0x10}..{@code 0x14}).</p>
 */
public final class GoldLeafShardPeerTransport implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafShardPeerTransport.class);

    public static final int PEER_FRAME_MAGIC = LshdRemoteShardRpcClient.PEER_FRAME_MAGIC;
    public static final byte PEER_FRAME_VERSION = LshdRemoteShardRpcClient.PEER_FRAME_VERSION;

    /** Frame {@code 0x10}: Dirty-voxel halo batch flushed from {@code RegionizedWorldData}. */
    public static final byte FRAME_HALO_VOXEL_BATCH = 0x10;
    /** Frame {@code 0x11}: Cross-seam scheduled block/fluid tick forwarded from {@code LevelTicks}. */
    public static final byte FRAME_SEAM_SCHEDULED_TICK = 0x11;
    /** Frame {@code 0x12}: Cross-seam combat damage intent or authoritative resolution. */
    public static final byte FRAME_COMBAT_ARBITRATION = 0x12;
    /** Frame {@code 0x13}: Epoch-fenced region lease announcement / transfer. */
    public static final byte FRAME_LEASE_SYNC = 0x13;
    /** Frame {@code 0x14}: Cross-shard player handoff / proxy switch request. */
    public static final byte FRAME_PLAYER_HANDOFF = 0x14;
    /** Frame {@code 0x15}: MTU-safe fragmented, CRC-32C-verified player-state snapshot ({@code goldleaf-ADR-034}). */
    public static final byte FRAME_PLAYER_STATE_SNAPSHOT = 0x15;
    /** Frame {@code 0x16}: Reliable-UDP ACK confirming reassembly of a {@code 0x15} transfer ({@code goldleaf-ADR-034}). */
    public static final byte FRAME_PLAYER_STATE_ACK = 0x16;

    public static final int MAX_UDP_DATAGRAM_BYTES = 65_507;
    public static final int MAX_HALO_BATCH_ENTRIES = 16_384;
    /** MTU-safe per-fragment payload size for {@code 0x15} UDP datagrams to avoid IP fragmentation. */
    public static final int PLAYER_STATE_FRAGMENT_MTU_BYTES = 1_200;
    /** Maximum fragments per {@code 0x15} transfer (128 * 1,200B = 153,600B max reassembled state). */
    public static final int MAX_PLAYER_STATE_FRAGMENTS = 128;
    /** Maximum total reassembled player-state payload bytes ({@code S-004}). */
    public static final int MAX_PLAYER_STATE_SNAPSHOT_BYTES = PLAYER_STATE_FRAGMENT_MTU_BYTES * MAX_PLAYER_STATE_FRAGMENTS;

    public record HaloVoxelBatch(
        String worldId,
        long regionId,
        long[] chunkKeys,
        int[] sectionYs,
        int[] packedCells,
        int count
    ) {
    }

    public record SeamScheduledTick(
        String worldId,
        boolean isBlock,
        int x,
        int y,
        int z,
        long triggerTick,
        int priority,
        String tickTypeId
    ) {
    }

    public record CombatArbitration(
        String worldId,
        UUID victimId,
        @Nullable UUID attackerId,
        float damage,
        String damageType,
        boolean resolution,
        boolean approved
    ) {
    }

    public record LeaseSync(RegionShardFence.RegionLeaseRecord lease) {
    }

    public record PlayerHandoff(
        String worldId,
        UUID playerId,
        String sourceShardId,
        String targetShardId,
        int targetChunkX,
        int targetChunkZ
    ) {
    }

    public record PlayerStateSnapshotFragment(
        String worldId,
        UUID playerId,
        String sourceShardId,
        String targetShardId,
        long transferId,
        int fragmentIndex,
        int totalFragments,
        int crc32c,
        byte[] fragmentBytes
    ) {
    }

    public record PlayerStateAck(
        UUID playerId,
        String ackingShardId,
        long transferId
    ) {
    }

    private final String localNodeId;
    private final ConcurrentHashMap<String, InetSocketAddress> peerAddresses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<InetSocketAddress, String> addressToPeerId = new ConcurrentHashMap<>();
    private final @Nullable BiConsumer<String, byte[]> customSender;
    private final @Nullable DatagramChannel channel;
    private final @Nullable Thread ioThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile @Nullable BiConsumer<String, byte[]> inboundHandler;

    private GoldLeafShardPeerTransport(
        final String localNodeId,
        final Map<String, InetSocketAddress> peers,
        final @Nullable BiConsumer<String, byte[]> customSender,
        final @Nullable DatagramChannel channel,
        final @Nullable Thread ioThread
    ) {
        this.localNodeId = localNodeId;
        for (final var entry : peers.entrySet()) {
            this.peerAddresses.put(entry.getKey(), entry.getValue());
            this.addressToPeerId.put(entry.getValue(), entry.getKey());
        }
        this.customSender = customSender;
        this.channel = channel;
        this.ioThread = ioThread;
    }

    /**
     * Creates an in-memory / custom-sender peer transport with no OS socket allocation (ideal for
     * unit tests or embedded transports).
     */
    public static GoldLeafShardPeerTransport createLoopback(
        final String localNodeId,
        final Set<String> peerIds,
        final BiConsumer<String, byte[]> sender
    ) {
        Objects.requireNonNull(localNodeId, "localNodeId");
        Objects.requireNonNull(peerIds, "peerIds");
        Objects.requireNonNull(sender, "sender");
        final Map<String, InetSocketAddress> placeholderPeers = new LinkedHashMap<>();
        int idx = 1;
        for (final String peerId : peerIds) {
            if (peerId != null && !peerId.isBlank() && !peerId.equals(localNodeId)) {
                placeholderPeers.put(peerId, InetSocketAddress.createUnresolved("loopback-" + idx++, 0));
            }
        }
        return new GoldLeafShardPeerTransport(localNodeId, placeholderPeers, sender, null, null);
    }

    /**
     * Opens a live UDP {@link DatagramChannel} bound to {@code bindHost:bindPort} and spawns a
     * single daemon I/O reader thread ({@code S-005}).
     */
    public static GoldLeafShardPeerTransport openUdp(
        final String localNodeId,
        final String bindHost,
        final int bindPort,
        final Map<String, String> peerEndpoints,
        final BiConsumer<String, byte[]> inboundHandler
    ) throws IOException {
        Objects.requireNonNull(localNodeId, "localNodeId");
        Objects.requireNonNull(bindHost, "bindHost");
        Objects.requireNonNull(peerEndpoints, "peerEndpoints");
        Objects.requireNonNull(inboundHandler, "inboundHandler");

        final Map<String, InetSocketAddress> resolvedPeers = new LinkedHashMap<>();
        for (final var entry : peerEndpoints.entrySet()) {
            if (entry.getKey().equals(localNodeId)) {
                continue;
            }
            resolvedPeers.put(entry.getKey(), parseEndpoint(entry.getValue()));
        }

        final DatagramChannel ch = DatagramChannel.open();
        try {
            ch.setOption(java.net.StandardSocketOptions.SO_REUSEADDR, true);
            ch.configureBlocking(true);
            ch.bind(new InetSocketAddress(bindHost, bindPort));
        } catch (final IOException ex) {
            ch.close();
            throw ex;
        }

        final GoldLeafShardPeerTransport[] holder = new GoldLeafShardPeerTransport[1];
        final Thread reader = new Thread(() -> {
            final ByteBuffer buf = ByteBuffer.allocate(MAX_UDP_DATAGRAM_BYTES);
            while (!Thread.currentThread().isInterrupted()) {
                final GoldLeafShardPeerTransport self = holder[0];
                if (self != null && self.closed.get()) {
                    break;
                }
                try {
                    buf.clear();
                    final SocketAddress remote = ch.receive(buf);
                    if (remote == null) {
                        continue;
                    }
                    buf.flip();
                    final byte[] packet = new byte[buf.remaining()];
                    buf.get(packet);
                    final String fromId = (self != null && remote instanceof InetSocketAddress isa)
                        ? self.addressToPeerId.getOrDefault(isa, isa.toString())
                        : String.valueOf(remote);
                    final BiConsumer<String, byte[]> handler = self != null ? self.inboundHandler : inboundHandler;
                    if (handler != null) {
                        handler.accept(fromId, packet);
                    }
                } catch (final AsynchronousCloseException expected) {
                    break;
                } catch (final IOException ex) {
                    if (holder[0] != null && holder[0].closed.get()) {
                        break;
                    }
                    LOGGER.warn("[GoldLeaf-Shard S-004] UDP peer receive fault on node {}: {}", localNodeId, ex.getMessage(), ex);
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-Shard S-004] Unhandled exception dispatching inbound peer frame on node {}", localNodeId, t);
                }
            }
        }, "GoldLeaf-Shard-UDP-IO-" + localNodeId);
        reader.setDaemon(true);

        final GoldLeafShardPeerTransport transport = new GoldLeafShardPeerTransport(
            localNodeId,
            resolvedPeers,
            null,
            ch,
            reader
        );
        transport.inboundHandler = inboundHandler;
        holder[0] = transport;
        reader.start();
        return transport;
    }

    public void setInboundHandler(final @Nullable BiConsumer<String, byte[]> handler) {
        this.inboundHandler = handler;
    }

    public Set<String> peerIds() {
        return Collections.unmodifiableSet(this.peerAddresses.keySet());
    }

    public int boundPort() throws IOException {
        if (this.channel != null && this.channel.getLocalAddress() instanceof InetSocketAddress isa) {
            return isa.getPort();
        }
        return -1;
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    /**
     * Sends a binary {@code LSHD} frame to {@code targetShardId}. Never throws silently on fault
     * ({@code S-004}).
     */
    public boolean sendFrame(final String targetShardId, final byte[] frameBytes) {
        Objects.requireNonNull(targetShardId, "targetShardId");
        Objects.requireNonNull(frameBytes, "frameBytes");
        if (this.closed.get()) {
            return false;
        }
        if (this.customSender != null) {
            this.customSender.accept(targetShardId, frameBytes);
            return true;
        }
        if (this.channel == null) {
            return false;
        }
        final InetSocketAddress target = this.peerAddresses.get(targetShardId);
        if (target == null) {
            LOGGER.warn("[GoldLeaf-Shard S-004] Unknown peer shard '{}' on node '{}'", targetShardId, this.localNodeId);
            return false;
        }
        try {
            this.channel.send(ByteBuffer.wrap(frameBytes), target);
            return true;
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Failed sending {} byte LSHD frame from '{}' to '{}': {}",
                frameBytes.length,
                this.localNodeId,
                targetShardId,
                ex.getMessage(),
                ex
            );
            return false;
        }
    }

    public int broadcastFrame(final byte[] frameBytes) {
        int sent = 0;
        for (final String peerId : this.peerAddresses.keySet()) {
            if (this.sendFrame(peerId, frameBytes)) {
                sent++;
            }
        }
        return sent;
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        if (this.channel != null) {
            try {
                this.channel.close();
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-Shard S-002] Error closing UDP channel on node {}", this.localNodeId, ex);
            }
        }
        if (this.ioThread != null) {
            this.ioThread.interrupt();
        }
    }

    // =========================================================================
    // LSHD v1 Binary Frame Codecs (0x10..0x14)
    // =========================================================================

    public static byte peekFrameType(final byte[] frameBytes) throws IOException {
        Objects.requireNonNull(frameBytes, "frameBytes");
        if (frameBytes.length < 6) {
            throw new IOException("Truncated LSHD frame header: " + frameBytes.length + " bytes");
        }
        final int magic = ((frameBytes[0] & 0xFF) << 24)
            | ((frameBytes[1] & 0xFF) << 16)
            | ((frameBytes[2] & 0xFF) << 8)
            | (frameBytes[3] & 0xFF);
        if (magic != PEER_FRAME_MAGIC) {
            throw new IOException("Invalid LSHD magic: 0x" + Integer.toHexString(magic));
        }
        if (frameBytes[4] != PEER_FRAME_VERSION) {
            throw new IOException("Unsupported LSHD version: " + frameBytes[4]);
        }
        return frameBytes[5];
    }

    public static byte[] encodeHaloVoxelBatch(
        final String worldId,
        final long regionId,
        final long[] chunkKeys,
        final int[] sectionYs,
        final int[] packedCells,
        final int count
    ) {
        final int clampedCount = Math.min(count, MAX_HALO_BATCH_ENTRIES);
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(32 + clampedCount * 16);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_HALO_VOXEL_BATCH);
            out.writeUTF(worldId);
            out.writeLong(regionId);
            out.writeInt(clampedCount);
            for (int i = 0; i < clampedCount; i++) {
                out.writeLong(chunkKeys[i]);
                out.writeInt(sectionYs[i]);
                out.writeInt(packedCells[i]);
            }
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static HaloVoxelBatch decodeHaloVoxelBatch(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_HALO_VOXEL_BATCH)) {
            final String worldId = in.readUTF();
            final long regionId = in.readLong();
            final int count = in.readInt();
            if (count < 0 || count > MAX_HALO_BATCH_ENTRIES) {
                throw new IOException("Invalid halo batch count: " + count);
            }
            final long[] chunkKeys = new long[count];
            final int[] sectionYs = new int[count];
            final int[] packedCells = new int[count];
            for (int i = 0; i < count; i++) {
                chunkKeys[i] = in.readLong();
                sectionYs[i] = in.readInt();
                packedCells[i] = in.readInt();
            }
            return new HaloVoxelBatch(worldId, regionId, chunkKeys, sectionYs, packedCells, count);
        }
    }

    public static byte[] encodeSeamScheduledTick(final SeamScheduledTick tick) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_SEAM_SCHEDULED_TICK);
            out.writeUTF(tick.worldId());
            out.writeBoolean(tick.isBlock());
            out.writeInt(tick.x());
            out.writeInt(tick.y());
            out.writeInt(tick.z());
            out.writeLong(tick.triggerTick());
            out.writeInt(tick.priority());
            out.writeUTF(tick.tickTypeId());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static SeamScheduledTick decodeSeamScheduledTick(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_SEAM_SCHEDULED_TICK)) {
            final String worldId = in.readUTF();
            final boolean isBlock = in.readBoolean();
            final int x = in.readInt();
            final int y = in.readInt();
            final int z = in.readInt();
            final long triggerTick = in.readLong();
            final int priority = in.readInt();
            final String tickTypeId = in.readUTF();
            return new SeamScheduledTick(worldId, isBlock, x, y, z, triggerTick, priority, tickTypeId);
        }
    }

    public static byte[] encodeCombatArbitration(final CombatArbitration msg) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(72);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_COMBAT_ARBITRATION);
            out.writeUTF(msg.worldId());
            out.writeLong(msg.victimId().getMostSignificantBits());
            out.writeLong(msg.victimId().getLeastSignificantBits());
            out.writeBoolean(msg.attackerId() != null);
            if (msg.attackerId() != null) {
                out.writeLong(msg.attackerId().getMostSignificantBits());
                out.writeLong(msg.attackerId().getLeastSignificantBits());
            }
            out.writeFloat(msg.damage());
            out.writeUTF(msg.damageType());
            out.writeBoolean(msg.resolution());
            out.writeBoolean(msg.approved());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static CombatArbitration decodeCombatArbitration(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_COMBAT_ARBITRATION)) {
            final String worldId = in.readUTF();
            final UUID victimId = new UUID(in.readLong(), in.readLong());
            final UUID attackerId = in.readBoolean() ? new UUID(in.readLong(), in.readLong()) : null;
            final float damage = in.readFloat();
            final String damageType = in.readUTF();
            final boolean resolution = in.readBoolean();
            final boolean approved = in.readBoolean();
            return new CombatArbitration(worldId, victimId, attackerId, damage, damageType, resolution, approved);
        }
    }

    public static byte[] encodeLeaseSync(final RegionShardFence.RegionLeaseRecord lease) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_LEASE_SYNC);
            out.writeUTF(lease.worldName());
            out.writeInt(lease.sectionX());
            out.writeInt(lease.sectionZ());
            out.writeUTF(lease.ownerShardId());
            out.writeLong(lease.leaseEpoch());
            out.writeLong(lease.expiresAtMillis());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static LeaseSync decodeLeaseSync(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_LEASE_SYNC)) {
            final String worldName = in.readUTF();
            final int sectionX = in.readInt();
            final int sectionZ = in.readInt();
            final String ownerShardId = in.readUTF();
            final long leaseEpoch = in.readLong();
            final long expiresAtMillis = in.readLong();
            return new LeaseSync(new RegionShardFence.RegionLeaseRecord(
                worldName, sectionX, sectionZ, ownerShardId, leaseEpoch, expiresAtMillis
            ));
        } catch (final IllegalArgumentException ex) {
            throw new IOException("Invalid lease sync payload: " + ex.getMessage(), ex);
        }
    }

    public static byte[] encodePlayerHandoff(final PlayerHandoff handoff) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_PLAYER_HANDOFF);
            out.writeUTF(handoff.worldId());
            out.writeLong(handoff.playerId().getMostSignificantBits());
            out.writeLong(handoff.playerId().getLeastSignificantBits());
            out.writeUTF(handoff.sourceShardId());
            out.writeUTF(handoff.targetShardId());
            out.writeInt(handoff.targetChunkX());
            out.writeInt(handoff.targetChunkZ());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static PlayerHandoff decodePlayerHandoff(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_HANDOFF)) {
            final String worldId = in.readUTF();
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final String sourceShardId = in.readUTF();
            final String targetShardId = in.readUTF();
            final int targetChunkX = in.readInt();
            final int targetChunkZ = in.readInt();
            return new PlayerHandoff(worldId, playerId, sourceShardId, targetShardId, targetChunkX, targetChunkZ);
        }
    }

    public static byte[] encodePlayerStateFragment(final PlayerStateSnapshotFragment fragment) throws IOException {
        Objects.requireNonNull(fragment, "fragment");
        final byte[] payload = Objects.requireNonNull(fragment.fragmentBytes(), "fragmentBytes");
        if (payload.length == 0 || payload.length > PLAYER_STATE_FRAGMENT_MTU_BYTES) {
            throw new IOException(
                "Player state fragment size out of bounds (1.." + PLAYER_STATE_FRAGMENT_MTU_BYTES + "): " + payload.length
            );
        }
        if (fragment.totalFragments() <= 0 || fragment.totalFragments() > MAX_PLAYER_STATE_FRAGMENTS
            || fragment.fragmentIndex() < 0 || fragment.fragmentIndex() >= fragment.totalFragments()) {
            throw new IOException(
                "Invalid fragment bounds: index=" + fragment.fragmentIndex() + ", total=" + fragment.totalFragments()
            );
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(96 + payload.length);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_PLAYER_STATE_SNAPSHOT);
            out.writeUTF(fragment.worldId());
            out.writeLong(fragment.playerId().getMostSignificantBits());
            out.writeLong(fragment.playerId().getLeastSignificantBits());
            out.writeUTF(fragment.sourceShardId());
            out.writeUTF(fragment.targetShardId());
            out.writeLong(fragment.transferId());
            out.writeShort(fragment.fragmentIndex());
            out.writeShort(fragment.totalFragments());
            out.writeInt(fragment.crc32c());
            out.writeInt(payload.length);
            out.write(payload);
        }
        return baos.toByteArray();
    }

    public static PlayerStateSnapshotFragment decodePlayerStateFragment(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_STATE_SNAPSHOT)) {
            final String worldId = in.readUTF();
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final String sourceShardId = in.readUTF();
            final String targetShardId = in.readUTF();
            final long transferId = in.readLong();
            final int fragmentIndex = in.readUnsignedShort();
            final int totalFragments = in.readUnsignedShort();
            final int expectedCrc = in.readInt();
            final int fragLen = in.readInt();
            if (totalFragments <= 0 || totalFragments > MAX_PLAYER_STATE_FRAGMENTS
                || fragmentIndex >= totalFragments
                || fragLen <= 0 || fragLen > PLAYER_STATE_FRAGMENT_MTU_BYTES) {
                throw new IOException(
                    "Invalid 0x15 fragment header: index=" + fragmentIndex + "/" + totalFragments + ", len=" + fragLen
                );
            }
            final byte[] payload = in.readNBytes(fragLen);
            if (payload.length != fragLen) {
                throw new IOException("Truncated 0x15 fragment: expected " + fragLen + ", got " + payload.length);
            }
            final int actualCrc = computeCrc32c(payload);
            if (actualCrc != expectedCrc) {
                throw new IOException(
                    "CRC-32C mismatch on 0x15 fragment: expected=0x" + Integer.toHexString(expectedCrc)
                        + ", actual=0x" + Integer.toHexString(actualCrc)
                );
            }
            return new PlayerStateSnapshotFragment(
                worldId,
                playerId,
                sourceShardId,
                targetShardId,
                transferId,
                fragmentIndex,
                totalFragments,
                expectedCrc,
                payload
            );
        }
    }

    public static byte[] encodePlayerStateAck(final PlayerStateAck ack) {
        Objects.requireNonNull(ack, "ack");
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeHeader(out, FRAME_PLAYER_STATE_ACK);
            out.writeLong(ack.playerId().getMostSignificantBits());
            out.writeLong(ack.playerId().getLeastSignificantBits());
            out.writeUTF(ack.ackingShardId());
            out.writeLong(ack.transferId());
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return baos.toByteArray();
    }

    public static PlayerStateAck decodePlayerStateAck(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedStream(frameBytes, FRAME_PLAYER_STATE_ACK)) {
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final String ackingShardId = in.readUTF();
            final long transferId = in.readLong();
            return new PlayerStateAck(playerId, ackingShardId, transferId);
        }
    }

    public static int computeCrc32c(final byte[] bytes) {
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(bytes, 0, bytes.length);
        return (int) crc.getValue();
    }

    private static void writeHeader(final DataOutputStream out, final byte frameType) throws IOException {
        out.writeInt(PEER_FRAME_MAGIC);
        out.writeByte(PEER_FRAME_VERSION);
        out.writeByte(frameType);
    }

    private static DataInputStream openValidatedStream(final byte[] frameBytes, final byte expectedType) throws IOException {
        final byte actualType = peekFrameType(frameBytes);
        if (actualType != expectedType) {
            throw new IOException(
                "Unexpected LSHD frame type: expected 0x" + Integer.toHexString(expectedType & 0xFF)
                    + ", got 0x" + Integer.toHexString(actualType & 0xFF)
            );
        }
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(frameBytes, 6, frameBytes.length - 6));
        return in;
    }

    private static InetSocketAddress parseEndpoint(final String hostPort) throws IOException {
        final int sep = hostPort.lastIndexOf(':');
        if (sep <= 0 || sep >= hostPort.length() - 1) {
            throw new IOException("Invalid shard peer endpoint (expected host:port): " + hostPort);
        }
        final String host = hostPort.substring(0, sep).trim();
        final int port;
        try {
            port = Integer.parseInt(hostPort.substring(sep + 1).trim());
        } catch (final NumberFormatException ex) {
            throw new IOException("Invalid shard peer port in endpoint: " + hostPort, ex);
        }
        if (port < 1 || port > 65535) {
            throw new IOException("Shard peer port out of range [1, 65535]: " + port);
        }
        return new InetSocketAddress(host, port);
    }
}
