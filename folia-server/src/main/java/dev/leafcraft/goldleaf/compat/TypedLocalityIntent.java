package dev.leafcraft.goldleaf.compat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Sealed, wire-serializable Class 3 auto-routed mutation intents ({@code goldleaf-ADR-044}
 * §5, §7.2, {@code COMPAT-03}, {@code COMPAT-09}).
 *
 * <p>Replaces opaque Java closures for Engine-Managed Locality Class 3 mutations so identical
 * records execute on local regional sub-tick immediate inboxes and forward cleanly across
 * multi-machine {@code LSHD} shard seams with lease-epoch fencing and receiver-side
 * {@code (chainId, chainSeq)} idempotency deduplication.</p>
 */
public sealed interface TypedLocalityIntent permits
    TypedLocalityIntent.SendMessage,
    TypedLocalityIntent.SetGameMode,
    TypedLocalityIntent.SetHealth,
    TypedLocalityIntent.GiveExp,
    TypedLocalityIntent.KickPlayer,
    TypedLocalityIntent.DispatchCommand,
    TypedLocalityIntent.SetSingleBlock,
    TypedLocalityIntent.TeleportEntity,
    TypedLocalityIntent.VirtualScoreboardDelta {

    int WIRE_MAGIC = 0x474C4931; // "GLI1"
    byte KIND_SEND_MESSAGE = 1;
    byte KIND_SET_GAMEMODE = 2;
    byte KIND_SET_HEALTH = 3;
    byte KIND_GIVE_EXP = 4;
    byte KIND_KICK_PLAYER = 5;
    byte KIND_DISPATCH_COMMAND = 6;
    byte KIND_SET_SINGLE_BLOCK = 7;
    byte KIND_TELEPORT_ENTITY = 8;
    byte KIND_VIRTUAL_SCOREBOARD_DELTA = 9;

    CausalTicket ticket();

    long expectedLeaseEpoch();

    record SendMessage(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        UUID targetPlayerId,
        String payload,
        boolean jsonComponent
    ) implements TypedLocalityIntent {
        public SendMessage {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(targetPlayerId, "targetPlayerId");
            Objects.requireNonNull(payload, "payload");
        }
    }

    record SetGameMode(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        UUID targetPlayerId,
        int gameModeId
    ) implements TypedLocalityIntent {
        public SetGameMode {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(targetPlayerId, "targetPlayerId");
        }
    }

    record SetHealth(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        UUID targetEntityId,
        double health
    ) implements TypedLocalityIntent {
        public SetHealth {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(targetEntityId, "targetEntityId");
            if (!Double.isFinite(health) || health < 0.0D) {
                throw new IllegalArgumentException("health must be finite and >= 0, got " + health);
            }
        }
    }

    record GiveExp(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        UUID targetPlayerId,
        int amount
    ) implements TypedLocalityIntent {
        public GiveExp {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(targetPlayerId, "targetPlayerId");
        }
    }

    record KickPlayer(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        UUID targetPlayerId,
        String reason
    ) implements TypedLocalityIntent {
        public KickPlayer {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(targetPlayerId, "targetPlayerId");
            Objects.requireNonNull(reason, "reason");
        }
    }

    record DispatchCommand(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        @Nullable UUID senderEntityId,
        @Nullable String worldName,
        int blockX,
        int blockY,
        int blockZ,
        String commandLine
    ) implements TypedLocalityIntent {
        public DispatchCommand {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(commandLine, "commandLine");
        }
    }

    record SetSingleBlock(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        String worldName,
        int blockX,
        int blockY,
        int blockZ,
        String blockDataSpec,
        boolean applyPhysics
    ) implements TypedLocalityIntent {
        public SetSingleBlock {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(worldName, "worldName");
            Objects.requireNonNull(blockDataSpec, "blockDataSpec");
        }
    }

    record TeleportEntity(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        UUID targetEntityId,
        String destWorldName,
        double x,
        double y,
        double z,
        float yaw,
        float pitch
    ) implements TypedLocalityIntent {
        public TeleportEntity {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(targetEntityId, "targetEntityId");
            Objects.requireNonNull(destWorldName, "destWorldName");
        }
    }

    record VirtualScoreboardDelta(
        CausalTicket ticket,
        long expectedLeaseEpoch,
        UUID targetPlayerId,
        long boardId,
        String objectiveName,
        String entry,
        int score,
        boolean reset
    ) implements TypedLocalityIntent {
        public VirtualScoreboardDelta {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(targetPlayerId, "targetPlayerId");
            Objects.requireNonNull(objectiveName, "objectiveName");
            Objects.requireNonNull(entry, "entry");
        }
    }

    static byte[] encode(final TypedLocalityIntent intent) throws IOException {
        Objects.requireNonNull(intent, "intent");
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(WIRE_MAGIC);
            writeTicket(out, intent.ticket());
            out.writeLong(intent.expectedLeaseEpoch());
            switch (intent) {
                case SendMessage m -> {
                    out.writeByte(KIND_SEND_MESSAGE);
                    writeUuid(out, m.targetPlayerId());
                    out.writeUTF(m.payload());
                    out.writeBoolean(m.jsonComponent());
                }
                case SetGameMode m -> {
                    out.writeByte(KIND_SET_GAMEMODE);
                    writeUuid(out, m.targetPlayerId());
                    out.writeInt(m.gameModeId());
                }
                case SetHealth m -> {
                    out.writeByte(KIND_SET_HEALTH);
                    writeUuid(out, m.targetEntityId());
                    out.writeDouble(m.health());
                }
                case GiveExp m -> {
                    out.writeByte(KIND_GIVE_EXP);
                    writeUuid(out, m.targetPlayerId());
                    out.writeInt(m.amount());
                }
                case KickPlayer m -> {
                    out.writeByte(KIND_KICK_PLAYER);
                    writeUuid(out, m.targetPlayerId());
                    out.writeUTF(m.reason());
                }
                case DispatchCommand m -> {
                    out.writeByte(KIND_DISPATCH_COMMAND);
                    out.writeBoolean(m.senderEntityId() != null);
                    if (m.senderEntityId() != null) {
                        writeUuid(out, m.senderEntityId());
                    }
                    out.writeBoolean(m.worldName() != null);
                    if (m.worldName() != null) {
                        out.writeUTF(m.worldName());
                    }
                    out.writeInt(m.blockX());
                    out.writeInt(m.blockY());
                    out.writeInt(m.blockZ());
                    out.writeUTF(m.commandLine());
                }
                case SetSingleBlock m -> {
                    out.writeByte(KIND_SET_SINGLE_BLOCK);
                    out.writeUTF(m.worldName());
                    out.writeInt(m.blockX());
                    out.writeInt(m.blockY());
                    out.writeInt(m.blockZ());
                    out.writeUTF(m.blockDataSpec());
                    out.writeBoolean(m.applyPhysics());
                }
                case TeleportEntity m -> {
                    out.writeByte(KIND_TELEPORT_ENTITY);
                    writeUuid(out, m.targetEntityId());
                    out.writeUTF(m.destWorldName());
                    out.writeDouble(m.x());
                    out.writeDouble(m.y());
                    out.writeDouble(m.z());
                    out.writeFloat(m.yaw());
                    out.writeFloat(m.pitch());
                }
                case VirtualScoreboardDelta m -> {
                    out.writeByte(KIND_VIRTUAL_SCOREBOARD_DELTA);
                    writeUuid(out, m.targetPlayerId());
                    out.writeLong(m.boardId());
                    out.writeUTF(m.objectiveName());
                    out.writeUTF(m.entry());
                    out.writeInt(m.score());
                    out.writeBoolean(m.reset());
                }
            }
        }
        return baos.toByteArray();
    }

    static TypedLocalityIntent decode(final byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final int magic = in.readInt();
            if (magic != WIRE_MAGIC) {
                throw new IOException("Invalid TypedLocalityIntent wire magic: 0x" + Integer.toHexString(magic));
            }
            final CausalTicket ticket = readTicket(in);
            final long expectedLeaseEpoch = in.readLong();
            final byte kind = in.readByte();
            return switch (kind) {
                case KIND_SEND_MESSAGE -> new SendMessage(
                    ticket, expectedLeaseEpoch, readUuid(in), in.readUTF(), in.readBoolean()
                );
                case KIND_SET_GAMEMODE -> new SetGameMode(
                    ticket, expectedLeaseEpoch, readUuid(in), in.readInt()
                );
                case KIND_SET_HEALTH -> new SetHealth(
                    ticket, expectedLeaseEpoch, readUuid(in), in.readDouble()
                );
                case KIND_GIVE_EXP -> new GiveExp(
                    ticket, expectedLeaseEpoch, readUuid(in), in.readInt()
                );
                case KIND_KICK_PLAYER -> new KickPlayer(
                    ticket, expectedLeaseEpoch, readUuid(in), in.readUTF()
                );
                case KIND_DISPATCH_COMMAND -> {
                    final UUID senderId = in.readBoolean() ? readUuid(in) : null;
                    final String worldName = in.readBoolean() ? in.readUTF() : null;
                    yield new DispatchCommand(
                        ticket, expectedLeaseEpoch, senderId, worldName,
                        in.readInt(), in.readInt(), in.readInt(), in.readUTF()
                    );
                }
                case KIND_SET_SINGLE_BLOCK -> new SetSingleBlock(
                    ticket, expectedLeaseEpoch, in.readUTF(),
                    in.readInt(), in.readInt(), in.readInt(), in.readUTF(), in.readBoolean()
                );
                case KIND_TELEPORT_ENTITY -> new TeleportEntity(
                    ticket, expectedLeaseEpoch, readUuid(in), in.readUTF(),
                    in.readDouble(), in.readDouble(), in.readDouble(), in.readFloat(), in.readFloat()
                );
                case KIND_VIRTUAL_SCOREBOARD_DELTA -> new VirtualScoreboardDelta(
                    ticket, expectedLeaseEpoch, readUuid(in), in.readLong(),
                    in.readUTF(), in.readUTF(), in.readInt(), in.readBoolean()
                );
                default -> throw new IOException("Unknown TypedLocalityIntent kind: " + kind);
            };
        }
    }

    private static void writeTicket(final DataOutputStream out, final CausalTicket t) throws IOException {
        out.writeLong(t.chainId());
        out.writeLong(t.chainSeq());
        out.writeLong(t.causalParentSeq());
        out.writeLong(t.lamportTs());
        out.writeInt(t.originNodeId());
        out.writeUTF(t.affinityKey());
    }

    private static CausalTicket readTicket(final DataInputStream in) throws IOException {
        return new CausalTicket(
            in.readLong(),
            in.readLong(),
            in.readLong(),
            in.readLong(),
            in.readInt(),
            in.readUTF()
        );
    }

    private static void writeUuid(final DataOutputStream out, final UUID uuid) throws IOException {
        out.writeLong(uuid.getMostSignificantBits());
        out.writeLong(uuid.getLeastSignificantBits());
    }

    private static UUID readUuid(final DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }

    /**
     * Receiver-side bounded {@code (chainId, chainSeq)} idempotency deduplication table for
     * cross-shard {@code LSHD} intent delivery ({@code COMPAT-09}).
     */
    final class IntentDeduplicationCache {
        private final int maxEntries;
        private final ConcurrentHashMap<Long, Long> highestSeqByChain = new ConcurrentHashMap<>();

        public IntentDeduplicationCache(final int maxEntries) {
            if (maxEntries <= 0) {
                throw new IllegalArgumentException("maxEntries must be > 0");
            }
            this.maxEntries = maxEntries;
        }

        /**
         * Returns {@code true} if {@code (chainId, chainSeq)} is new and has now been recorded;
         * returns {@code false} if it is a duplicate or already-applied sequence number.
         */
        public boolean acceptIfNew(final CausalTicket ticket) {
            Objects.requireNonNull(ticket, "ticket");
            if (this.highestSeqByChain.size() >= this.maxEntries
                && !this.highestSeqByChain.containsKey(ticket.chainId())) {
                this.highestSeqByChain.clear();
            }
            final boolean[] accepted = {false};
            this.highestSeqByChain.compute(ticket.chainId(), (k, prev) -> {
                if (prev == null || ticket.chainSeq() > prev) {
                    accepted[0] = true;
                    return ticket.chainSeq();
                }
                return prev;
            });
            return accepted[0];
        }

        public int size() {
            return this.highestSeqByChain.size();
        }
    }
}
