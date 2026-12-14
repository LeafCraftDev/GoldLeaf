package io.papermc.paper.sharding;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Plugin-facing SPI for contributing format-aware per-player state and runtime companion entities
 * (vehicles, mounts, pets, leashed entities) across GoldLeaf shard handoffs
 * ({@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Contributors are registered via {@link ShardStateService#registerContributor} and invoked on
 * the player's owning Folia region thread immediately before emitting a {@code 0x15} inline
 * player-state snapshot ({@link #capturePlayerState}) and after the player spawns on the
 * destination shard ({@link #applyPlayerState}). Implementations must never perform synchronous
 * disk, database, or network I/O inside these callbacks ({@code S-005}); plugins backed by a
 * shared SQL or Redis database should emit a lightweight {@link PayloadFormat#CACHE_FENCE_TOKEN}
 * rather than copying bulk state.</p>
 */
public interface ShardStateContributor {

    /**
     * Maximum byte length accepted for a single contributor's inline payload ({@code S-004}).
     */
    int MAX_CONTRIBUTION_PAYLOAD_BYTES = 65_536;

    /**
     * Maximum byte length accepted for a single {@link CompanionEntityRecord#nbtPayload()} ({@code S-004}).
     */
    int MAX_COMPANION_NBT_BYTES = 16_384;

    /**
     * Maximum number of {@link CompanionEntityRecord} entries attached by one contributor per handoff.
     */
    int MAX_COMPANIONS_PER_CONTRIBUTION = 16;

    /**
     * Wire and semantic archetype describing how a contributor's payload should be interpreted.
     */
    enum PayloadFormat {
        /**
         * Compact cache-invalidation or monotonic epoch fence token for plugins backed by a shared
         * external database (SQL, Redis, MongoDB).
         */
        CACHE_FENCE_TOKEN,
        /**
         * Field-level delta or compact diff payload for per-UUID flat-file stores (YAML, JSON,
         * NBT userdata, advancements, statistics).
         */
        FIELD_DELTA,
        /**
         * Opaque binary snapshot for custom in-memory plugin state.
         */
        BINARY_SNAPSHOT,
        /**
         * Typed runtime companion entity, vehicle, mount, or pet handoff bundle.
         */
        COMPANION_ENTITIES
    }

    /**
     * Relationship between a player and a runtime companion entity carried across a shard seam.
     */
    enum CompanionRole {
        /**
         * A vehicle the player is currently riding (e.g., boat, minecart).
         */
        VEHICLE,
        /**
         * A ridden living mount (e.g., horse, camel, strider, custom plugin mount).
         */
        MOUNT,
        /**
         * A tamed or plugin-managed companion pet (e.g., wolf, cat, parrot, MCPets/MyPet).
         */
        PET,
        /**
         * An entity currently leashed by the player.
         */
        LEASHED,
        /**
         * Any other plugin-defined runtime entity linked to the player.
         */
        CUSTOM
    }

    /**
     * Immutable descriptor for a runtime entity, vehicle, mount, or pet accompanying a player
     * across a shard boundary.
     *
     * @param entityId      unique identifier of the companion entity
     * @param entityTypeKey namespaced entity type key (e.g. {@code "minecraft:horse"} or plugin key)
     * @param role          relationship role relative to the player
     * @param offsetX       X offset relative to the player's position at capture time
     * @param offsetY       Y offset relative to the player's position at capture time
     * @param offsetZ       Z offset relative to the player's position at capture time
     * @param nbtPayload    serialized entity state payload (defensively copied; {@code <= 16 KiB})
     */
    record CompanionEntityRecord(
        UUID entityId,
        String entityTypeKey,
        CompanionRole role,
        double offsetX,
        double offsetY,
        double offsetZ,
        byte[] nbtPayload
    ) {
        /**
         * Validates fields and defensively copies {@code nbtPayload}.
         *
         * @param entityId      unique identifier of the companion entity
         * @param entityTypeKey namespaced entity type key
         * @param role          relationship role relative to the player
         * @param offsetX       X offset relative to the player's position
         * @param offsetY       Y offset relative to the player's position
         * @param offsetZ       Z offset relative to the player's position
         * @param nbtPayload    serialized entity state payload
         * @throws IllegalArgumentException if {@code entityTypeKey} is blank, any offset is non-finite,
         *                                  or {@code nbtPayload} exceeds {@link #MAX_COMPANION_NBT_BYTES}
         */
        public CompanionEntityRecord {
            Objects.requireNonNull(entityId, "entityId");
            Objects.requireNonNull(entityTypeKey, "entityTypeKey");
            if (entityTypeKey.isBlank()) {
                throw new IllegalArgumentException("entityTypeKey must not be blank");
            }
            Objects.requireNonNull(role, "role");
            if (!Double.isFinite(offsetX) || !Double.isFinite(offsetY) || !Double.isFinite(offsetZ)) {
                throw new IllegalArgumentException("Companion offsets must be finite");
            }
            Objects.requireNonNull(nbtPayload, "nbtPayload");
            if (nbtPayload.length > MAX_COMPANION_NBT_BYTES) {
                throw new IllegalArgumentException(
                    "Companion nbtPayload exceeds " + MAX_COMPANION_NBT_BYTES + " bytes: " + nbtPayload.length
                );
            }
            nbtPayload = nbtPayload.clone();
        }

        /**
         * Returns a defensive copy of the serialized entity payload.
         *
         * @return cloned NBT payload bytes
         */
        @Override
        public byte[] nbtPayload() {
            return this.nbtPayload.clone();
        }

        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final CompanionEntityRecord that)) {
                return false;
            }
            return Double.compare(this.offsetX, that.offsetX) == 0
                && Double.compare(this.offsetY, that.offsetY) == 0
                && Double.compare(this.offsetZ, that.offsetZ) == 0
                && this.entityId.equals(that.entityId)
                && this.entityTypeKey.equals(that.entityTypeKey)
                && this.role == that.role
                && Arrays.equals(this.nbtPayload, that.nbtPayload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.entityId, this.entityTypeKey, this.role, this.offsetX, this.offsetY, this.offsetZ);
            return 31 * result + Arrays.hashCode(this.nbtPayload);
        }

        @Override
        public String toString() {
            return "CompanionEntityRecord[entityId=" + this.entityId
                + ", entityTypeKey=" + this.entityTypeKey
                + ", role=" + this.role
                + ", offsetX=" + this.offsetX
                + ", offsetY=" + this.offsetY
                + ", offsetZ=" + this.offsetZ
                + ", nbtPayload=" + Arrays.toString(this.nbtPayload) + "]";
        }
    }

    /**
     * Immutable payload returned by {@link #capturePlayerState} and delivered to
     * {@link #applyPlayerState}.
     *
     * @param format     payload archetype
     * @param version    monotonic schema or state version (e.g., DB epoch or revision counter)
     * @param payload    binary payload bytes (defensively copied; may be empty when only companions are attached)
     * @param companions immutable list of companion entities attached to this handoff
     */
    record StateContribution(
        PayloadFormat format,
        long version,
        byte[] payload,
        List<CompanionEntityRecord> companions
    ) {
        /**
         * Validates bounds and defensively copies mutable inputs.
         *
         * @param format     payload archetype
         * @param version    monotonic schema or state version
         * @param payload    binary payload bytes
         * @param companions companion entity descriptors
         * @throws IllegalArgumentException if {@code payload} exceeds {@link #MAX_CONTRIBUTION_PAYLOAD_BYTES}
         *                                  or {@code companions} exceeds {@link #MAX_COMPANIONS_PER_CONTRIBUTION}
         */
        public StateContribution {
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(payload, "payload");
            if (payload.length > MAX_CONTRIBUTION_PAYLOAD_BYTES) {
                throw new IllegalArgumentException(
                    "Contribution payload exceeds " + MAX_CONTRIBUTION_PAYLOAD_BYTES + " bytes: " + payload.length
                );
            }
            payload = payload.clone();
            Objects.requireNonNull(companions, "companions");
            if (companions.size() > MAX_COMPANIONS_PER_CONTRIBUTION) {
                throw new IllegalArgumentException(
                    "Companion count exceeds " + MAX_COMPANIONS_PER_CONTRIBUTION + ": " + companions.size()
                );
            }
            companions = List.copyOf(companions);
        }

        /**
         * Convenience factory for a payload-only contribution with no companion entities.
         *
         * @param format  payload archetype
         * @param version monotonic schema or state version
         * @param payload binary payload bytes
         * @return immutable {@link StateContribution}
         */
        public static StateContribution ofPayload(
            final PayloadFormat format,
            final long version,
            final byte[] payload
        ) {
            return new StateContribution(format, version, payload, List.of());
        }

        /**
         * Convenience factory for a companion-entity-only contribution.
         *
         * @param version    monotonic schema or state version
         * @param companions companion entity descriptors
         * @return immutable {@link StateContribution}
         */
        public static StateContribution ofCompanions(
            final long version,
            final List<CompanionEntityRecord> companions
        ) {
            return new StateContribution(PayloadFormat.COMPANION_ENTITIES, version, new byte[0], companions);
        }

        /**
         * Returns a defensive copy of the binary payload.
         *
         * @return cloned payload bytes
         */
        @Override
        public byte[] payload() {
            return this.payload.clone();
        }

        @Override
        public boolean equals(final @Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof final StateContribution that)) {
                return false;
            }
            return this.version == that.version
                && this.format == that.format
                && Arrays.equals(this.payload, that.payload)
                && this.companions.equals(that.companions);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.format, this.version, this.companions);
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "StateContribution[format=" + this.format
                + ", version=" + this.version
                + ", payload=" + Arrays.toString(this.payload)
                + ", companions=" + this.companions + "]";
        }
    }

    /**
     * Context passed to {@link #capturePlayerState} and {@link #applyPlayerState}.
     *
     * @param playerId      migrating player UUID
     * @param worldName     world or dimension identifier (e.g. {@code "minecraft:overworld"})
     * @param localShardId  identifier of the local shard executing the callback
     * @param remoteShardId identifier of the peer shard (destination on capture, origin on apply)
     */
    record PlayerStateContext(
        UUID playerId,
        String worldName,
        String localShardId,
        String remoteShardId
    ) {
        /**
         * Validates required context fields.
         *
         * @param playerId      migrating player UUID
         * @param worldName     world or dimension identifier
         * @param localShardId  identifier of the local shard executing the callback
         * @param remoteShardId identifier of the peer shard
         */
        public PlayerStateContext {
            Objects.requireNonNull(playerId, "playerId");
            Objects.requireNonNull(worldName, "worldName");
            Objects.requireNonNull(localShardId, "localShardId");
            Objects.requireNonNull(remoteShardId, "remoteShardId");
        }
    }

    /**
     * Stable namespaced identifier for this contributor (for example {@code "essentials:userdata"}
     * or {@code "luckperms:cache-fence"}).
     *
     * @return non-blank contributor identifier
     */
    String contributorId();

    /**
     * Owning plugin or subsystem identifier used for bulk teardown via
     * {@link ShardStateService#unregisterAllForOwner(String)} ({@code S-002}).
     *
     * @return non-blank owner identifier
     */
    String ownerId();

    /**
     * Captures the player's state on the origin shard's owning Folia region thread immediately
     * prior to emitting the {@code 0x15} handoff snapshot.
     *
     * @param context handoff context
     * @return contribution to attach to the handoff, or {@code null} if this contributor has no
     *         state to transfer for this player
     */
    default @Nullable StateContribution capturePlayerState(final PlayerStateContext context) {
        return null;
    }

    /**
     * Applies a previously captured contribution on the destination shard's owning Folia region
     * thread after the arriving player has been placed in the world.
     *
     * @param context      handoff context
     * @param contribution non-null contribution captured on the origin shard
     */
    default void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
    }
}
