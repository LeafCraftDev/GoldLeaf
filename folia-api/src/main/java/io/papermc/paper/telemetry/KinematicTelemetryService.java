package io.papermc.paper.telemetry;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * Public plugin-facing service for zero-allocation kinematic telemetry, clamped hitbox rewind,
 * outbound transaction watermarks, non-combat impulse/teleport correlation, local voxel-delta
 * queries, read-only published base-terrain reads, and consumer-agnostic clip archival triggers.
 *
 * <p>Plugins may discover this service via {@link #get()} (which returns {@code null} when no
 * provider is registered). When disabled or unsubscribed, runtime capture overhead is a single
 * volatile read ({@code ~0 ns}, {@code 0 B/tick}).</p>
 */
public interface KinematicTelemetryService {

    /** Maximum number of plugin-supplied metadata tags per enrolled actor. */
    int MAX_ACTOR_TAGS = 8;

    /** Maximum character length of a metadata tag key or value. */
    int MAX_ACTOR_TAG_LENGTH = 64;

    /** Bit flag in {@link ActorMetadata#clientFlags()} indicating a Bedrock / Geyser client. */
    int CLIENT_FLAG_BEDROCK_GEYSER = 1 << 0;

    /** Bit flag in {@link ActorMetadata#clientFlags()} indicating proxy-rewritten packets. */
    int CLIENT_FLAG_PROXY_REWRITTEN = 1 << 1;

    /** Bit flag in {@link ActorMetadata#clientFlags()} indicating protocol translation. */
    int CLIENT_FLAG_VIAVERSION_TRANSLATED = 1 << 2;

    /** Bit flag in {@link ActorMetadata#clientFlags()} indicating a synthetic bot actor. */
    int CLIENT_FLAG_SYNTHETIC_BOT = 1 << 3;

    /** Generalized enrolled actor classification. */
    enum ActorKind {
        /** Online player actor. */
        PLAYER(0),
        /** Non-player living entity actor. */
        LIVING_ENTITY(1),
        /** Vehicle entity actor. */
        VEHICLE(2),
        /** Projectile entity actor. */
        PROJECTILE(3),
        /** Plugin-defined virtual actor. */
        CUSTOM_VIRTUAL(4);

        private final int code;

        ActorKind(final int code) {
            this.code = code;
        }

        /**
         * Returns the wire code for this actor kind.
         *
         * @return integer actor kind code
         */
        public int code() {
            return this.code;
        }

        /**
         * Decodes an {@link ActorKind} from its integer wire code.
         *
         * @param code integer actor kind code
         * @return matching actor kind
         * @throws IllegalArgumentException if {@code code} does not match a known actor kind
         */
        public static ActorKind fromCode(final int code) {
            return switch (code) {
                case 0 -> PLAYER;
                case 1 -> LIVING_ENTITY;
                case 2 -> VEHICLE;
                case 3 -> PROJECTILE;
                case 4 -> CUSTOM_VIRTUAL;
                default -> throw new IllegalArgumentException("Unknown ActorKind code: " + code);
            };
        }
    }

    /**
     * Immutable enrollment-scoped client protocol and multi-client metadata for an actor.
     *
     * @param actorSlotId           enrolled actor slot identifier
     * @param actorUuid             actor UUID
     * @param actorKind             actor kind classification
     * @param clientProtocolVersion client protocol version number
     * @param clientFlags           bitmask of {@code CLIENT_FLAG_*} values
     * @param tags                  immutable plugin-supplied metadata tags
     */
    record ActorMetadata(
        int actorSlotId,
        UUID actorUuid,
        ActorKind actorKind,
        int clientProtocolVersion,
        int clientFlags,
        Map<String, String> tags
    ) {
        /**
         * Validates required fields and wraps {@code tags} defensively.
         *
         * @param actorSlotId           enrolled actor slot identifier
         * @param actorUuid             actor UUID
         * @param actorKind             actor kind classification
         * @param clientProtocolVersion client protocol version number
         * @param clientFlags           bitmask of {@code CLIENT_FLAG_*} values
         * @param tags                  immutable plugin-supplied metadata tags
         */
        public ActorMetadata {
            Objects.requireNonNull(actorUuid, "actorUuid");
            Objects.requireNonNull(actorKind, "actorKind");
            tags = tags == null ? Map.of() : Collections.unmodifiableMap(Map.copyOf(tags));
        }

        /**
         * Returns whether this actor is marked as a Bedrock / Geyser client.
         *
         * @return {@code true} if {@link #CLIENT_FLAG_BEDROCK_GEYSER} is set
         */
        public boolean isBedrockGeyser() {
            return (this.clientFlags & CLIENT_FLAG_BEDROCK_GEYSER) != 0;
        }

        /**
         * Returns whether this actor is marked as proxy-rewritten.
         *
         * @return {@code true} if {@link #CLIENT_FLAG_PROXY_REWRITTEN} is set
         */
        public boolean isProxyRewritten() {
            return (this.clientFlags & CLIENT_FLAG_PROXY_REWRITTEN) != 0;
        }

        /**
         * Returns whether this actor is marked as protocol-translated.
         *
         * @return {@code true} if {@link #CLIENT_FLAG_VIAVERSION_TRANSLATED} is set
         */
        public boolean isViaVersionTranslated() {
            return (this.clientFlags & CLIENT_FLAG_VIAVERSION_TRANSLATED) != 0;
        }

        /**
         * Returns whether this actor is marked as a synthetic bot.
         *
         * @return {@code true} if {@link #CLIENT_FLAG_SYNTHETIC_BOT} is set
         */
        public boolean isSyntheticBot() {
            return (this.clientFlags & CLIENT_FLAG_SYNTHETIC_BOT) != 0;
        }
    }

    /** Caller-allocated reusable flyweight populated on synchronous reads and async SPMC drains. */
    final class KinematicFrameCursor {
        /** Monotonic frame sequence number. */
        public long sequence;
        /** Packet arrival timestamp in monotonic nanoseconds. */
        public long arrivalNanoTime;
        /** Server tick number when captured. */
        public long serverTick;
        /** Enrolled actor slot identifier. */
        public int actorSlotId;
        /** Encoded {@link ActorKind#code()} value. */
        public int actorKindCode;
        /** Per-frame bitflags. */
        public int frameFlags;
        /** World X coordinate. */
        public double x;
        /** World Y coordinate. */
        public double y;
        /** World Z coordinate. */
        public double z;
        /** Entity yaw angle in degrees. */
        public float yaw;
        /** Entity pitch angle in degrees. */
        public float pitch;
        /** Last acknowledged outbound transaction sequence. */
        public int ackedTransactionSeq;
        /** Smoothed round-trip time in microseconds. */
        public int rttMicros;
        /** Round-trip time jitter estimate in microseconds. */
        public int rttJitterMicros;
        /** Packed 56-bit input and pose bitmask. */
        public long inputAndPoseMask56;
        /** Quantized head yaw delta byte. */
        public byte headYawDelta8;
        /** Packed 64-bit physics context bitmask. */
        public long physicsContextMask64;
        /** Quantized X velocity residual. */
        public int residualDx;
        /** Quantized Y velocity residual. */
        public int residualDy;
        /** Quantized Z velocity residual. */
        public int residualDz;
        /** Low 28 bits of the region mutation sequence. */
        public int regionMutationSeqLow28;

        /** Resets all cursor fields to their default sentinel values. */
        public void reset() {
            this.sequence = -1L;
            this.arrivalNanoTime = 0L;
            this.serverTick = 0L;
            this.actorSlotId = 0;
            this.actorKindCode = 0;
            this.frameFlags = 0;
            this.x = 0.0;
            this.y = 0.0;
            this.z = 0.0;
            this.yaw = 0.0f;
            this.pitch = 0.0f;
            this.ackedTransactionSeq = 0;
            this.rttMicros = 0;
            this.rttJitterMicros = 0;
            this.inputAndPoseMask56 = 0L;
            this.headYawDelta8 = 0;
            this.physicsContextMask64 = 0L;
            this.residualDx = 0;
            this.residualDy = 0;
            this.residualDz = 0;
            this.regionMutationSeqLow28 = 0;
        }
    }

    /** Caller-allocated reusable flyweight for outbound transaction watermarks. */
    final class TransactionWatermarkCursor {
        /** Monotonic watermark sequence number. */
        public long sequence;
        /** Outbound transaction sequence identifier. */
        public int outboundTransactionSeq;
        /** Pending block interaction sequence identifier. */
        public int pendingBlockInteractionSeq;
        /** Region mutation sequence observed when the watermark was sent. */
        public long regionMutationSeqAtSend;
        /** Watermark bitflags. */
        public int watermarkFlags;

        /** Resets all cursor fields to their default sentinel values. */
        public void reset() {
            this.sequence = -1L;
            this.outboundTransactionSeq = 0;
            this.pendingBlockInteractionSeq = 0;
            this.regionMutationSeqAtSend = 0L;
            this.watermarkFlags = 0;
        }
    }

    /** Caller-allocated reusable flyweight for non-combat impulses and outbound teleports. */
    final class ImpulseTeleportCursor {
        /** Monotonic record sequence number. */
        public long sequence;
        /** Issue timestamp in monotonic nanoseconds. */
        public long issueNanoTime;
        /** Server tick when issued. */
        public long serverTick;
        /** Record kind discriminator. */
        public int recordKind;
        /** Impulse kind discriminator. */
        public int impulseKind;
        /** 12-bit impulse sequence identifier. */
        public int impulseSeq12;
        /** 4-bit record flags. */
        public int flags4;
        /** Associated outbound transaction sequence. */
        public int outboundTransactionSeq;
        /** Outbound teleport confirmation identifier. */
        public int teleportId;
        /** Impulse X velocity component. */
        public float vx;
        /** Impulse Y velocity component. */
        public float vy;
        /** Impulse Z velocity component. */
        public float vz;
        /** Quantized teleport target X coordinate. */
        public int teleportTargetQx;
        /** Quantized teleport target Y coordinate. */
        public int teleportTargetQy;
        /** Quantized teleport target Z coordinate. */
        public int teleportTargetQz;
        /** Source actor slot identifier, or {@code 0xFFFF} if none. */
        public int sourceActorSlotId;
        /** Relative teleport axis bitmask. */
        public int relativeAxisMask;

        /** Resets all cursor fields to their default sentinel values. */
        public void reset() {
            this.sequence = -1L;
            this.issueNanoTime = 0L;
            this.serverTick = 0L;
            this.recordKind = 0;
            this.impulseKind = 0;
            this.impulseSeq12 = 0;
            this.flags4 = 0;
            this.outboundTransactionSeq = 0;
            this.teleportId = 0;
            this.vx = 0.0f;
            this.vy = 0.0f;
            this.vz = 0.0f;
            this.teleportTargetQx = 0;
            this.teleportTargetQy = 0;
            this.teleportTargetQz = 0;
            this.sourceActorSlotId = 0xFFFF;
            this.relativeAxisMask = 0;
        }
    }

    /** Caller-allocated reusable flyweight for clamped hitbox rewind queries. */
    final class RewoundAabbCursor {
        /** Minimum X coordinate of the rewound bounding box. */
        public double minX;
        /** Minimum Y coordinate of the rewound bounding box. */
        public double minY;
        /** Minimum Z coordinate of the rewound bounding box. */
        public double minZ;
        /** Maximum X coordinate of the rewound bounding box. */
        public double maxX;
        /** Maximum Y coordinate of the rewound bounding box. */
        public double maxY;
        /** Maximum Z coordinate of the rewound bounding box. */
        public double maxZ;
        /** Timestamp of the matched sample in monotonic nanoseconds. */
        public long sampleNanoTime;
        /** Applied rewind duration in microseconds. */
        public long appliedRewindMicros;
        /** Whether the bounding box was interpolated between two adjacent samples. */
        public boolean interpolated;

        /** Resets all cursor fields to their default sentinel values. */
        public void reset() {
            this.minX = 0.0;
            this.minY = 0.0;
            this.minZ = 0.0;
            this.maxX = 0.0;
            this.maxY = 0.0;
            this.maxZ = 0.0;
            this.sampleNanoTime = 0L;
            this.appliedRewindMicros = 0L;
            this.interpolated = false;
        }
    }

    /** Synchronous read-only region-thread observer callback (throwing observers are quarantined). */
    @FunctionalInterface
    interface KinematicFrameObserver {
        /**
         * Invoked on the actor's owning region thread when a kinematic frame is captured.
         *
         * @param actorSlotId enrolled actor slot identifier
         * @param frame       reusable frame cursor populated for this invocation only
         */
        void onFrame(int actorSlotId, KinematicFrameCursor frame);
    }

    /** Zero-allocation visitor for off-tick SPMC frame drains. */
    @FunctionalInterface
    interface KinematicFrameVisitor {
        /**
         * Receives a single drained frame in {@code frame}.
         *
         * @param frame reusable frame cursor populated for this invocation only
         */
        void accept(KinematicFrameCursor frame);
    }

    /** Zero-allocation visitor for impulse/teleport correlation queries. */
    @FunctionalInterface
    interface ImpulseTeleportVisitor {
        /**
         * Receives a single impulse or teleport record in {@code cursor}.
         *
         * @param cursor reusable impulse/teleport cursor populated for this invocation only
         */
        void accept(ImpulseTeleportCursor cursor);
    }

    /** Zero-allocation visitor for local voxel-delta AABB queries. */
    @FunctionalInterface
    interface VoxelDeltaVisitor {
        /**
         * Receives a single local block mutation record.
         *
         * @param tick        server tick of the mutation
         * @param mutationSeq monotonic region mutation sequence
         * @param x           block X coordinate
         * @param y           block Y coordinate
         * @param z           block Z coordinate
         * @param oldStateId  previous runtime block state ID
         * @param newStateId  new runtime block state ID
         * @param flags       mutation bitflags
         */
        void accept(
            long tick,
            long mutationSeq,
            int x,
            int y,
            int z,
            int oldStateId,
            int newStateId,
            int flags
        );
    }

    /** Optional read-only viewer-scoped block override hook for effective collision parity. */
    @FunctionalInterface
    interface EffectiveCollisionResolver {
        /**
         * Returns the overridden runtime block state ID for {@code (actorSlotId, worldSlot, x, y, z)},
         * or {@code -1} if no viewer-scoped override applies.
         *
         * @param actorSlotId enrolled actor slot identifier
         * @param worldSlot   world slot identifier
         * @param x           block X coordinate
         * @param y           block Y coordinate
         * @param z           block Z coordinate
         * @return overridden runtime block state ID, or {@code -1} if none applies
         */
        int resolveEffectiveBlockState(int actorSlotId, int worldSlot, int x, int y, int z);
    }

    /**
     * Filter selecting which actors are delivered on an async SPMC stream subscription.
     *
     * @param actorKindMask   bitmask of {@link ActorKind#code()} bits to accept
     * @param singleActorUuid optional single actor UUID restriction, or {@code null} for all matching kinds
     */
    record StreamFilter(int actorKindMask, @Nullable UUID singleActorUuid) {
        /** Bitmask matching every {@link ActorKind}. */
        public static final int ALL_KINDS_MASK = 0x1F;

        /**
         * Returns a filter matching all enrolled actors.
         *
         * @return all-actors filter
         */
        public static StreamFilter allActors() {
            return new StreamFilter(ALL_KINDS_MASK, null);
        }

        /**
         * Returns a filter matching only player actors.
         *
         * @return players-only filter
         */
        public static StreamFilter playersOnly() {
            return new StreamFilter(1 << ActorKind.PLAYER.code(), null);
        }

        /**
         * Returns a filter matching only the specified actor UUID.
         *
         * @param actorUuid target actor UUID
         * @return single-actor filter
         */
        public static StreamFilter singleActor(final UUID actorUuid) {
            return new StreamFilter(ALL_KINDS_MASK, Objects.requireNonNull(actorUuid, "actorUuid"));
        }
    }

    /** Lock-free off-tick SPMC stream handle drained with zero per-frame allocations. */
    interface KinematicStreamSubscription extends AutoCloseable {
        /**
         * Returns the consumer identifier registered for this stream.
         *
         * @return consumer identifier
         */
        String consumerId();

        /**
         * Drains up to {@code maxFrames} queued frames into {@code visitor} using {@code scratch}.
         *
         * @param scratch   caller-allocated reusable frame cursor
         * @param visitor   visitor receiving each drained frame
         * @param maxFrames maximum number of frames to drain
         * @return number of frames drained
         */
        int drain(KinematicFrameCursor scratch, KinematicFrameVisitor visitor, int maxFrames);

        /**
         * Returns the number of dropped frames observed during the most recent drain.
         *
         * @return dropped frame count from last drain
         */
        long lastDroppedFrames();

        /**
         * Returns the cumulative number of dropped frames observed by this subscription.
         *
         * @return total dropped frame count
         */
        long totalDroppedFrames();

        /**
         * Returns whether this subscription has been closed.
         *
         * @return {@code true} if closed
         */
        boolean isClosed();

        @Override
        void close();
    }

    /**
     * Consumer-agnostic clip archival trigger request.
     *
     * @param triggerKind         trigger classification identifier
     * @param sourceConsumerId    originating consumer identifier
     * @param anchorActorUuid     primary anchor actor UUID
     * @param optionalExtraActors optional additional actor UUIDs to include
     * @param spatialRadiusBlocks spatial capture radius in blocks
     * @param preSeconds          pre-trigger history window in seconds
     * @param postSeconds         post-trigger capture window in seconds
     * @param fidelityMode        requested archival fidelity mode
     * @param annotationTag       optional metadata annotation tag
     */
    record ClipTriggerRequest(
        String triggerKind,
        String sourceConsumerId,
        UUID anchorActorUuid,
        List<UUID> optionalExtraActors,
        int spatialRadiusBlocks,
        int preSeconds,
        int postSeconds,
        String fidelityMode,
        String annotationTag
    ) {
        /**
         * Validates required fields and applies default values for optional fields.
         *
         * @param triggerKind         trigger classification identifier
         * @param sourceConsumerId    originating consumer identifier
         * @param anchorActorUuid     primary anchor actor UUID
         * @param optionalExtraActors optional additional actor UUIDs to include
         * @param spatialRadiusBlocks spatial capture radius in blocks
         * @param preSeconds          pre-trigger history window in seconds
         * @param postSeconds         post-trigger capture window in seconds
         * @param fidelityMode        requested archival fidelity mode
         * @param annotationTag       optional metadata annotation tag
         */
        public ClipTriggerRequest {
            Objects.requireNonNull(triggerKind, "triggerKind");
            Objects.requireNonNull(sourceConsumerId, "sourceConsumerId");
            Objects.requireNonNull(anchorActorUuid, "anchorActorUuid");
            optionalExtraActors =
                optionalExtraActors == null ? List.of() : List.copyOf(optionalExtraActors);
            fidelityMode = fidelityMode == null ? "lossless-forensic" : fidelityMode;
            annotationTag = annotationTag == null ? "" : annotationTag;
        }
    }

    /** Outcome of a clip trigger request. */
    enum ClipTriggerStatus {
        /** A new clip archival job was started. */
        STARTED,
        /** The request coalesced into an active overlapping clip job. */
        COALESCED,
        /** Clip archival is disabled in configuration. */
        REJECTED_DISABLED,
        /** The request exceeded configured clip rate limits. */
        REJECTED_RATE_LIMITED,
        /** The request exceeded the maximum concurrent active clips cap. */
        REJECTED_CONCURRENT_CAP,
        /** The request contained out-of-range spatial or temporal bounds. */
        REJECTED_INVALID_BOUNDS
    }

    /**
     * Result returned by {@link #requestClip(ClipTriggerRequest)}.
     *
     * @param status                request outcome status
     * @param clipId                assigned clip UUID, or {@code null} when rejected
     * @param coalescedTriggerCount number of triggers coalesced into this clip
     * @param message               human-readable diagnostic summary
     */
    record ClipTriggerResult(
        ClipTriggerStatus status,
        @Nullable UUID clipId,
        int coalescedTriggerCount,
        String message
    ) { }

    /**
     * Returns whether kinematic telemetry is enabled in server configuration.
     *
     * @return {@code true} if enabled
     */
    boolean isKinematicTelemetryEnabled();

    /**
     * Returns whether kinematic telemetry currently has active capture consumers.
     *
     * @return {@code true} if actively capturing
     */
    boolean isKinematicTelemetryActive();

    /**
     * Resolves the enrolled actor slot ID for {@code actorUuid}, or {@code -1} if unenrolled.
     *
     * @param actorUuid actor UUID
     * @return actor slot ID, or {@code -1}
     */
    int actorSlotFor(UUID actorUuid);

    /**
     * Resolves the internal world slot ID for {@code worldId}, or {@code -1} if unknown.
     *
     * @param worldId world identifier name
     * @return world slot ID, or {@code -1}
     */
    int worldSlotFor(String worldId);

    /**
     * Enrolls a non-player entity into kinematic telemetry capture.
     *
     * @param entityUuid entity UUID
     * @param kind       actor classification
     * @return {@code true} if enrolled
     */
    boolean enrollNonPlayerActor(UUID entityUuid, ActorKind kind);

    /**
     * Removes an actor from kinematic telemetry capture and releases its resources.
     *
     * @param actorUuid actor UUID
     */
    void unenrollActor(UUID actorUuid);

    /**
     * Returns immutable enrollment metadata for {@code actorSlotId}, or {@code null} if unknown.
     *
     * @param actorSlotId enrolled actor slot identifier
     * @return actor metadata, or {@code null}
     */
    @Nullable ActorMetadata actorMetadata(int actorSlotId);

    /**
     * Sets a bounded metadata tag on an enrolled actor.
     *
     * @param actorUuid actor UUID
     * @param key       tag key
     * @param value     tag value
     * @return {@code true} if stored
     */
    boolean setActorTag(UUID actorUuid, String key, String value);

    /**
     * Populates {@code out} with the latest captured kinematic frame for {@code actorSlotId}.
     *
     * @param actorSlotId enrolled actor slot identifier
     * @param out         caller-allocated cursor to populate
     * @return {@code true} if a frame was available
     */
    boolean readLatestFrame(int actorSlotId, KinematicFrameCursor out);

    /**
     * Populates {@code out} with the captured kinematic frame at {@code serverTick}.
     *
     * @param actorSlotId enrolled actor slot identifier
     * @param serverTick  target server tick
     * @param out         caller-allocated cursor to populate
     * @return {@code true} if a matching frame was found
     */
    boolean readFrameAtTick(int actorSlotId, long serverTick, KinematicFrameCursor out);

    /**
     * Reads the outbound transaction watermark matching {@code transactionSeq}.
     *
     * @param actorSlotId    enrolled actor slot identifier
     * @param transactionSeq transaction sequence number
     * @param out            caller-allocated cursor to populate
     * @return {@code true} if found
     */
    boolean readTransactionWatermark(
        int actorSlotId, int transactionSeq, TransactionWatermarkCursor out);

    /**
     * Reads the latest acknowledged outbound transaction watermark for {@code actorSlotId}.
     *
     * @param actorSlotId enrolled actor slot identifier
     * @param out         caller-allocated cursor to populate
     * @return {@code true} if available
     */
    boolean readLatestAckedWatermark(int actorSlotId, TransactionWatermarkCursor out);

    /**
     * Iterates impulse and teleport records issued since {@code sinceTransactionSeq}.
     *
     * @param actorSlotId         enrolled actor slot identifier
     * @param sinceTransactionSeq minimum transaction sequence threshold
     * @param scratch             caller-allocated cursor reused per callback
     * @param visitor             visitor invoked for each matching record
     * @return number of records visited
     */
    int forEachImpulseOrTeleport(
        int actorSlotId,
        int sinceTransactionSeq,
        ImpulseTeleportCursor scratch,
        ImpulseTeleportVisitor visitor);

    /**
     * Queries a clamped, setback-fenced rewound hitbox at {@code targetNanoTime}.
     *
     * @param actorSlotId    enrolled actor slot identifier
     * @param targetNanoTime target timestamp in monotonic nanoseconds
     * @param maxRewindMs    maximum permitted rewind window in milliseconds
     * @param out            caller-allocated cursor to populate
     * @return {@code true} if a valid rewound hitbox was resolved
     */
    boolean queryRewoundHitbox(
        int actorSlotId, long targetNanoTime, int maxRewindMs, RewoundAabbCursor out);

    /**
     * Iterates recent local voxel deltas inside the inclusive block box since {@code sinceMutationSeq}.
     *
     * @param worldSlot        world slot identifier
     * @param minX             minimum block X coordinate (inclusive)
     * @param minY             minimum block Y coordinate (inclusive)
     * @param minZ             minimum block Z coordinate (inclusive)
     * @param maxX             maximum block X coordinate (inclusive)
     * @param maxY             maximum block Y coordinate (inclusive)
     * @param maxZ             maximum block Z coordinate (inclusive)
     * @param sinceMutationSeq minimum region mutation sequence
     * @param visitor          visitor invoked for each matching voxel delta
     * @return number of voxel deltas visited
     */
    int forEachRecentVoxelDelta(
        int worldSlot,
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        long sinceMutationSeq,
        VoxelDeltaVisitor visitor);

    /**
     * Reads the published base runtime block state ID at {@code (worldSlot, x, y, z)}.
     *
     * @param worldSlot world slot identifier
     * @param x         block X coordinate
     * @param y         block Y coordinate
     * @param z         block Z coordinate
     * @return published runtime block state ID, or {@code -1} if unavailable
     */
    int getPublishedBlockState(int worldSlot, int x, int y, int z);

    /**
     * Reads published runtime block state IDs for an inclusive block box into {@code outStateIds}.
     *
     * @param worldSlot   world slot identifier
     * @param minX        minimum block X coordinate (inclusive)
     * @param minY        minimum block Y coordinate (inclusive)
     * @param minZ        minimum block Z coordinate (inclusive)
     * @param maxX        maximum block X coordinate (inclusive)
     * @param maxY        maximum block Y coordinate (inclusive)
     * @param maxZ        maximum block Z coordinate (inclusive)
     * @param outStateIds destination array receiving packed state IDs
     * @return number of block states written
     */
    int readPublishedBlockBox(
        int worldSlot,
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        int[] outStateIds);

    /**
     * Registers a synchronous read-only region-thread frame observer.
     *
     * @param observer observer callback
     * @return {@code true} if registered
     */
    boolean registerSyncObserver(KinematicFrameObserver observer);

    /**
     * Unregisters a previously registered synchronous frame observer.
     *
     * @param observer observer callback
     * @return {@code true} if removed
     */
    boolean unregisterSyncObserver(KinematicFrameObserver observer);

    /**
     * Opens a lock-free off-tick SPMC stream subscription matching {@code filter}.
     *
     * @param consumerId unique consumer identifier
     * @param filter     actor stream filter
     * @return stream subscription handle, or {@code null} if unavailable or capacity exceeded
     */
    @Nullable KinematicStreamSubscription openAsyncStream(String consumerId, StreamFilter filter);

    /**
     * Registers a viewer-scoped effective collision block override resolver.
     *
     * @param resolver override resolver callback
     */
    void registerEffectiveCollisionResolver(EffectiveCollisionResolver resolver);

    /**
     * Unregisters a previously registered effective collision override resolver.
     *
     * @param resolver override resolver callback
     */
    void unregisterEffectiveCollisionResolver(EffectiveCollisionResolver resolver);

    /**
     * Read-only metadata summary of an archived kinematic clip ({@code LCTK-ICD-1.0}).
     *
     * @param clipId       clip UUID
     * @param pinned       whether the clip is pinned against auto-expiration
     * @param sizeBytes    file size in bytes
     * @param startWallMs  clip start wall-clock timestamp in epoch milliseconds
     * @param endWallMs    clip end wall-clock timestamp in epoch milliseconds
     * @param fidelityMode clip fidelity mode identifier
     * @param worldMode    clip world-linkage mode identifier
     * @param gopCount     number of encoded GOP slabs
     * @param actorCount   number of enrolled actors in the clip manifest
     */
    record ClipDataSummary(
        UUID clipId,
        boolean pinned,
        long sizeBytes,
        long startWallMs,
        long endWallMs,
        String fidelityMode,
        String worldMode,
        int gopCount,
        int actorCount
    ) {
        /**
         * Validates required fields on {@link ClipDataSummary}.
         *
         * @param clipId       clip UUID
         * @param pinned       whether the clip is pinned against auto-expiration
         * @param sizeBytes    file size in bytes
         * @param startWallMs  clip start wall-clock timestamp in epoch milliseconds
         * @param endWallMs    clip end wall-clock timestamp in epoch milliseconds
         * @param fidelityMode clip fidelity mode identifier
         * @param worldMode    clip world-linkage mode identifier
         * @param gopCount     number of encoded GOP slabs
         * @param actorCount   number of enrolled actors in the clip manifest
         */
        public ClipDataSummary {
            Objects.requireNonNull(clipId, "clipId");
            Objects.requireNonNull(fidelityMode, "fidelityMode");
            Objects.requireNonNull(worldMode, "worldMode");
        }
    }

    /**
     * Read-only descriptor referencing a persisted clip file for off-tick inspection by plugins.
     *
     * @param clipId   clip UUID
     * @param filePath filesystem path to the read-only {@code .lctk} clip archive
     * @param summary  clip metadata summary
     */
    record ClipDataHandle(
        UUID clipId,
        Path filePath,
        ClipDataSummary summary
    ) {
        /**
         * Validates required fields on {@link ClipDataHandle}.
         *
         * @param clipId   clip UUID
         * @param filePath filesystem path to the read-only {@code .lctk} clip archive
         * @param summary  clip metadata summary
         */
        public ClipDataHandle {
            Objects.requireNonNull(clipId, "clipId");
            Objects.requireNonNull(filePath, "filePath");
            Objects.requireNonNull(summary, "summary");
        }
    }

    /**
     * Requests off-tick archival of a kinematic clip matching {@code request}.
     *
     * @param request clip trigger request
     * @return future completing with the trigger result
     */
    CompletableFuture<ClipTriggerResult> requestClip(ClipTriggerRequest request);

    /**
     * Lists archived kinematic clips off-tick without blocking region tick threads.
     *
     * @return future completing with an immutable list of archived clip summaries
     */
    default CompletableFuture<List<ClipDataSummary>> listClipsAsync() {
        return CompletableFuture.completedFuture(List.of());
    }

    /**
     * Opens a read-only handle to an archived kinematic clip off-tick.
     *
     * @param clipId target clip UUID
     * @return future completing with the clip handle, or {@code null} if not found or disabled
     */
    default CompletableFuture<@Nullable ClipDataHandle> openClipDataAsync(final UUID clipId) {
        Objects.requireNonNull(clipId, "clipId");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Pins an archived kinematic clip off-tick (triggering verbatim world bake when supported).
     *
     * @param clipId target clip UUID
     * @return future completing with the updated summary, or {@code null} if not found or disabled
     */
    default CompletableFuture<@Nullable ClipDataSummary> pinClipAsync(final UUID clipId) {
        Objects.requireNonNull(clipId, "clipId");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Returns the inclusive lower bound of disjoint virtual entity IDs reserved for external
     * replay playback plugins.
     *
     * @return inclusive lower virtual entity ID bound ({@code 0x7000_0000})
     */
    default int reservedVirtualReplayEntityIdMin() {
        return 0x7000_0000;
    }

    /**
     * Returns the inclusive upper bound of disjoint virtual entity IDs reserved for external
     * replay playback plugins.
     *
     * @return inclusive upper virtual entity ID bound ({@code 0x7FFF_FFFE})
     */
    default int reservedVirtualReplayEntityIdMax() {
        return 0x7FFF_FFFE;
    }

    /** Global service holder populated by server bootstrap at startup. */
    final class Holder {
        private static volatile @Nullable KinematicTelemetryService instance;

        private Holder() { }
    }

    /**
     * Returns the registered {@link KinematicTelemetryService}, or {@code null} if none is registered.
     *
     * @return registered service instance, or {@code null}
     */
    static @Nullable KinematicTelemetryService get() {
        return Holder.instance;
    }

    /**
     * Registers or clears the global {@link KinematicTelemetryService} instance.
     *
     * @param service service instance, or {@code null} to clear
     */
    static void register(final @Nullable KinematicTelemetryService service) {
        Holder.instance = service;
    }
}
