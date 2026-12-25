package dev.leafcraft.goldleaf.network;

import io.papermc.paper.threadedregions.RegionizedServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GoldLeaf-side sender for the {@code quicksilver:chunk_ref} shard-to-proxy chunk-digest
 * referencing protocol ({@code quicksilver-ADR-001}, {@code goldleaf-ADR-009}, {@code S-002},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Activated strictly for player connections that receive Quicksilver's
 * {@link #OP_CAPABILITY_HELLO} advertisement. For the first viewer of a clean (non-Anti-Xray)
 * chunk, emits a tiny {@link #OP_CHUNK_TAG} frame immediately before the full
 * {@link ClientboundLevelChunkWithLightPacket} so Quicksilver indexes it without hashing the full
 * packet bytes on its Netty event loop. For subsequent viewers of the unchanged chunk while at
 * least one viewer remains, emits only a {@link #OP_CHUNK_REF} digest frame and skips chunk packet
 * serialization and TCP transmission altogether.</p>
 */
public final class QuicksilverChunkRefSender {

    private static final Logger LOGGER = LoggerFactory.getLogger(QuicksilverChunkRefSender.class);

    public static final String CHANNEL = "quicksilver:chunk_ref";
    public static final Identifier CHANNEL_ID = Identifier.parse(CHANNEL);
    public static final byte PROTOCOL_VERSION = 0x01;

    public static final byte OP_CAPABILITY_HELLO = 0x01;
    public static final byte OP_CHUNK_TAG = 0x02;
    public static final byte OP_CHUNK_REF = 0x03;
    public static final byte OP_CHUNK_MISS = 0x04;

    public static final int MAX_WORLD_ID_BYTES = 128;
    private static final int MIN_CHUNK_FRAME_BYTES = 1 + 1 + 4 + 4 + 8 + 2 + 1;

    private static final QuicksilverChunkRefSender GLOBAL = new QuicksilverChunkRefSender();

    public record ChunkCoordKey(String worldId, int chunkX, int chunkZ) {
        public ChunkCoordKey {
            Objects.requireNonNull(worldId, "worldId");
        }
    }

    public record ChunkRefFrame(
        byte opcode,
        int chunkX,
        int chunkZ,
        long contentHash,
        String worldId
    ) {
        public ChunkRefFrame {
            Objects.requireNonNull(worldId, "worldId");
        }
    }

    private static final class KnownProxyChunk {
        final long contentHash;
        final Set<UUID> viewers = ConcurrentHashMap.newKeySet();

        KnownProxyChunk(final long contentHash, final UUID firstViewer) {
            this.contentHash = contentHash;
            this.viewers.add(firstViewer);
        }
    }

    private final Set<UUID> capablePlayers = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<ChunkCoordKey, KnownProxyChunk> proxyKnownChunks =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<ChunkCoordKey>> playerHeldChunks =
        new ConcurrentHashMap<>();

    private final AtomicLong chunkTagsSent = new AtomicLong();
    private final AtomicLong digestRefsSent = new AtomicLong();
    private final AtomicLong chunkMissesHandled = new AtomicLong();

    public static QuicksilverChunkRefSender global() {
        return GLOBAL;
    }

    /**
     * Computes a fast, allocation-free 64-bit content digest over {@code worldId}, chunk
     * coordinates, every {@link LevelChunkSection#paper$getSectionEpoch()}, and
     * {@link LevelChunk#goldleaf$getChunkContentEpoch()} (which bumps on block-entity/save
     * mutations).
     */
    public static long computeChunkContentHash(final String worldId, final LevelChunk chunk) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(chunk, "chunk");
        final LevelChunkSection[] sections = chunk.getSections();
        final int[] sectionEpochs = new int[sections.length];
        for (int i = 0; i < sections.length; i++) {
            sectionEpochs[i] = sections[i] != null ? sections[i].paper$getSectionEpoch() : 0;
        }
        return computeChunkContentHash(
            worldId,
            chunk.getPos().x(),
            chunk.getPos().z(),
            sectionEpochs,
            chunk.goldleaf$getChunkContentEpoch(),
            chunk.getBlockEntities().size()
        );
    }

    /**
     * Pure deterministic digest computation over chunk coordinates, section epochs, and block
     * entity mutation counters (unit-testable without NMS server bootstrap).
     */
    public static long computeChunkContentHash(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int[] sectionEpochs,
        final int chunkContentEpoch,
        final int blockEntityCount
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(sectionEpochs, "sectionEpochs");
        long h = 0x9e3779b97f4a7c15L;
        for (int i = 0; i < worldId.length(); i++) {
            h = mix64(h ^ worldId.charAt(i));
        }
        h = mix64(h ^ (((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL)));
        h = mix64(h ^ (((long) chunkContentEpoch << 32) | (blockEntityCount & 0xFFFFFFFFL)));
        for (final int epoch : sectionEpochs) {
            h = mix64(h ^ (epoch + 0x517cc1b727220a95L));
        }
        return h;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    public static byte[] encodeChunkFrame(
        final byte opcode,
        final int chunkX,
        final int chunkZ,
        final long contentHash,
        final String worldId
    ) {
        if (opcode != OP_CHUNK_TAG && opcode != OP_CHUNK_REF && opcode != OP_CHUNK_MISS) {
            throw new IllegalArgumentException("Unsupported chunk_ref opcode: " + opcode);
        }
        Objects.requireNonNull(worldId, "worldId");
        final byte[] worldBytes = worldId.getBytes(StandardCharsets.UTF_8);
        if (worldBytes.length == 0 || worldBytes.length > MAX_WORLD_ID_BYTES) {
            throw new IllegalArgumentException(
                "chunk_ref worldId UTF-8 length out of range [1, " + MAX_WORLD_ID_BYTES + "]: "
                    + worldBytes.length
            );
        }
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream(20 + worldBytes.length);
        try (DataOutputStream out = new DataOutputStream(outBuf)) {
            out.writeByte(PROTOCOL_VERSION);
            out.writeByte(opcode);
            out.writeInt(chunkX);
            out.writeInt(chunkZ);
            out.writeLong(contentHash);
            out.writeShort(worldBytes.length);
            out.write(worldBytes);
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return outBuf.toByteArray();
    }

    public static @Nullable ChunkRefFrame decodeChunkFrame(final byte[] data) {
        if (data == null || data.length < MIN_CHUNK_FRAME_BYTES) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            final byte version = in.readByte();
            if (version != PROTOCOL_VERSION) {
                return null;
            }
            final byte opcode = in.readByte();
            if (opcode != OP_CHUNK_TAG && opcode != OP_CHUNK_REF && opcode != OP_CHUNK_MISS) {
                return null;
            }
            final int chunkX = in.readInt();
            final int chunkZ = in.readInt();
            final long contentHash = in.readLong();
            final int worldLen = in.readUnsignedShort();
            if (worldLen <= 0 || worldLen > MAX_WORLD_ID_BYTES || in.available() != worldLen) {
                return null;
            }
            final byte[] worldBytes = in.readNBytes(worldLen);
            if (worldBytes.length != worldLen) {
                return null;
            }
            final String worldId = new String(worldBytes, StandardCharsets.UTF_8);
            if (worldId.isBlank()) {
                return null;
            }
            return new ChunkRefFrame(opcode, chunkX, chunkZ, contentHash, worldId);
        } catch (final IOException ex) {
            return null;
        }
    }

    public boolean isCapable(final UUID playerId) {
        return playerId != null && this.capablePlayers.contains(playerId);
    }

    public void markCapable(final UUID playerId) {
        if (playerId != null) {
            this.capablePlayers.add(playerId);
        }
    }

    /**
     * Live server hook invoked from {@code PaperNetworkSpi#trySendChunk}.
     *
     * @return {@code true} if a compact {@link #OP_CHUNK_REF} was sent (skipping full chunk packet
     *         serialization and transmission); {@code false} to proceed with full chunk transmission
     *         (preceded by {@link #OP_CHUNK_TAG} when the connection is Quicksilver-capable)
     */
    public boolean trySendChunk(
        final ServerGamePacketListenerImpl connection,
        final ServerLevel level,
        final LevelChunk chunk,
        final boolean shouldModifyAntiXray
    ) {
        if (shouldModifyAntiXray || connection == null || connection.player == null
            || level == null || chunk == null || !connection.isAcceptingMessages()) {
            return false;
        }
        if (SharedBroadcastPacketEncoder.defaultHasPerPlayerInterceptor(connection)) {
            return false;
        }
        final UUID playerId = connection.player.getUUID();
        if (!this.capablePlayers.contains(playerId)) {
            return false;
        }
        final String worldId = level.dimension().identifier().toString();
        if (worldId.isBlank() || worldId.getBytes(StandardCharsets.UTF_8).length > MAX_WORLD_ID_BYTES) {
            return false;
        }
        final long contentHash = computeChunkContentHash(worldId, chunk);
        return this.trySendOrTag(
            playerId,
            worldId,
            chunk.getPos().x(),
            chunk.getPos().z(),
            contentHash,
            payload -> connection.send(new ClientboundCustomPayloadPacket(new DiscardedPayload(CHANNEL_ID, payload)))
        );
    }

    /**
     * Core state-machine seam for unit tests and live sends: either emits {@link #OP_CHUNK_REF}
     * (returning {@code true}) or emits {@link #OP_CHUNK_TAG} (returning {@code false}).
     */
    public boolean trySendOrTag(
        final UUID playerId,
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final long contentHash,
        final Consumer<byte[]> payloadSink
    ) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(payloadSink, "payloadSink");
        if (!this.capablePlayers.contains(playerId)) {
            return false;
        }
        final ChunkCoordKey coordKey = new ChunkCoordKey(worldId, chunkX, chunkZ);
        final boolean[] reuseRef = new boolean[1];
        this.proxyKnownChunks.compute(coordKey, (ignored, existing) -> {
            if (existing != null && existing.contentHash == contentHash && !existing.viewers.isEmpty()) {
                existing.viewers.add(playerId);
                reuseRef[0] = true;
                return existing;
            }
            return new KnownProxyChunk(contentHash, playerId);
        });
        this.playerHeldChunks.computeIfAbsent(playerId, ignored -> ConcurrentHashMap.newKeySet()).add(coordKey);

        if (reuseRef[0]) {
            payloadSink.accept(encodeChunkFrame(OP_CHUNK_REF, chunkX, chunkZ, contentHash, worldId));
            this.digestRefsSent.incrementAndGet();
            return true;
        }
        payloadSink.accept(encodeChunkFrame(OP_CHUNK_TAG, chunkX, chunkZ, contentHash, worldId));
        this.chunkTagsSent.incrementAndGet();
        return false;
    }

    /**
     * Handles inbound {@code quicksilver:chunk_ref} plugin messages from Quicksilver
     * ({@link #OP_CAPABILITY_HELLO} or {@link #OP_CHUNK_MISS}).
     */
    public boolean handleCustomPayload(
        final ServerGamePacketListenerImpl connection,
        final byte[] data
    ) {
        if (connection == null || connection.player == null || data == null || data.length < 2) {
            return false;
        }
        if (data[0] != PROTOCOL_VERSION) {
            LOGGER.warn(
                "[GoldLeaf-ChunkRef S-004] Ignoring quicksilver:chunk_ref with unsupported version {}",
                data[0]
            );
            return true;
        }
        final byte op = data[1];
        if (op == OP_CAPABILITY_HELLO && data.length == 2) {
            this.capablePlayers.add(connection.player.getUUID());
            return true;
        }
        if (op == OP_CHUNK_MISS) {
            final ChunkRefFrame frame = decodeChunkFrame(data);
            if (frame == null) {
                LOGGER.warn(
                    "[GoldLeaf-ChunkRef S-004] Ignoring malformed OP_CHUNK_MISS frame for {}",
                    connection.player.getScoreboardName()
                );
                return true;
            }
            this.invalidateKnownChunk(frame.worldId(), frame.chunkX(), frame.chunkZ(), frame.contentHash());
            this.chunkMissesHandled.incrementAndGet();
            this.scheduleRegionThreadChunkResend(connection, frame);
            return true;
        }
        LOGGER.warn(
            "[GoldLeaf-ChunkRef S-004] Ignoring unknown quicksilver:chunk_ref opcode 0x{}",
            Integer.toHexString(op & 0xFF)
        );
        return true;
    }

    /**
     * Evicts a cached proxy-known chunk entry when Quicksilver reports {@link #OP_CHUNK_MISS}.
     */
    public void invalidateKnownChunk(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final long expectedContentHash
    ) {
        final ChunkCoordKey coordKey = new ChunkCoordKey(worldId, chunkX, chunkZ);
        this.proxyKnownChunks.computeIfPresent(coordKey, (ignored, existing) ->
            existing.contentHash == expectedContentHash ? null : existing
        );
        CompressedWireSliceCache.global().invalidate(
            new CompressedWireSliceCache.SliceKey(worldId, chunkX, chunkZ, expectedContentHash)
        );
    }

    // MinecraftServer.getServer() can be null in headless unit tests.
    @SuppressWarnings("java:S2583")
    private void scheduleRegionThreadChunkResend(
        final ServerGamePacketListenerImpl connection,
        final ChunkRefFrame frame
    ) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        ServerLevel targetLevel = null;
        for (final ServerLevel level : server.getAllLevels()) {
            if (frame.worldId().equals(level.dimension().identifier().toString())) {
                targetLevel = level;
                break;
            }
        }
        if (targetLevel == null) {
            return;
        }
        final ServerLevel level = targetLevel;
        final UUID playerId = connection.player.getUUID();
        RegionizedServer.getInstance().taskQueue.queueTickTaskQueue(
            level,
            frame.chunkX(),
            frame.chunkZ(),
            () -> {
                if (!connection.isAcceptingMessages() || connection.player.hasDisconnected()) {
                    return;
                }
                final LevelChunk chunk = level.getChunkIfLoaded(frame.chunkX(), frame.chunkZ());
                if (chunk == null) {
                    return;
                }
                final long freshHash = computeChunkContentHash(frame.worldId(), chunk);
                final ChunkCoordKey coordKey = new ChunkCoordKey(frame.worldId(), frame.chunkX(), frame.chunkZ());
                this.proxyKnownChunks.put(coordKey, new KnownProxyChunk(freshHash, playerId));
                this.playerHeldChunks.computeIfAbsent(playerId, ignored -> ConcurrentHashMap.newKeySet()).add(coordKey);
                connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
                connection.send(new ClientboundCustomPayloadPacket(new DiscardedPayload(
                    CHANNEL_ID,
                    encodeChunkFrame(OP_CHUNK_TAG, frame.chunkX(), frame.chunkZ(), freshHash, frame.worldId())
                )));
                connection.send(new ClientboundLevelChunkWithLightPacket(
                    chunk, level.getLightEngine(), null, null, false
                ));
                connection.send(new ClientboundChunkBatchFinishedPacket(1));
                this.chunkTagsSent.incrementAndGet();
            }
        );
    }

    /**
     * Releases viewer tracking for a single dropped chunk ({@code S-002}).
     */
    public void onPlayerDropChunk(
        final UUID playerId,
        final String worldId,
        final int chunkX,
        final int chunkZ
    ) {
        if (playerId == null || worldId == null) {
            return;
        }
        final ChunkCoordKey coordKey = new ChunkCoordKey(worldId, chunkX, chunkZ);
        final Set<ChunkCoordKey> held = this.playerHeldChunks.get(playerId);
        if (held != null) {
            held.remove(coordKey);
            if (held.isEmpty()) {
                this.playerHeldChunks.remove(playerId, held);
            }
        }
        removeViewerFromKnownChunk(coordKey, playerId);
    }

    /**
     * Releases all viewer tracking and capability state on player disconnect ({@code S-002}).
     */
    public void onPlayerQuit(final UUID playerId) {
        if (playerId == null) {
            return;
        }
        this.capablePlayers.remove(playerId);
        final Set<ChunkCoordKey> held = this.playerHeldChunks.remove(playerId);
        if (held != null) {
            for (final ChunkCoordKey coordKey : held) {
                removeViewerFromKnownChunk(coordKey, playerId);
            }
            held.clear();
        }
    }

    private void removeViewerFromKnownChunk(final ChunkCoordKey coordKey, final UUID playerId) {
        this.proxyKnownChunks.computeIfPresent(coordKey, (ignored, existing) -> {
            existing.viewers.remove(playerId);
            return existing.viewers.isEmpty() ? null : existing;
        });
    }

    public int activeKnownChunkCount() {
        return this.proxyKnownChunks.size();
    }

    public int capablePlayerCount() {
        return this.capablePlayers.size();
    }

    public long chunkTagsSent() {
        return this.chunkTagsSent.get();
    }

    public long digestRefsSent() {
        return this.digestRefsSent.get();
    }

    public long chunkMissesHandled() {
        return this.chunkMissesHandled.get();
    }

    public void resetForTest() {
        this.capablePlayers.clear();
        this.proxyKnownChunks.clear();
        this.playerHeldChunks.clear();
        this.chunkTagsSent.set(0L);
        this.digestRefsSent.set(0L);
        this.chunkMissesHandled.set(0L);
    }
}
