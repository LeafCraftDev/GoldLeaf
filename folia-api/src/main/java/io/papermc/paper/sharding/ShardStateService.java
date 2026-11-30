package io.papermc.paper.sharding;

import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Public plugin-facing service for registering {@link ShardStateContributor} instances and
 * replicating Shared Server State (scoreboards, teams, bossbars, claim caches, custom plugin
 * registries) across GoldLeaf shards ({@code goldleaf-ADR-034}, {@code S-002}, {@code S-004},
 * {@code S-005}).
 *
 * <p>Plugins may discover this service via {@link #get()}. When sharding is disabled in
 * {@code goldleaf.yml}, {@link #isShardingActive()} returns {@code false}, contributor
 * registration still succeeds cleanly, and {@link #publishSharedState} updates the local store
 * without network I/O.</p>
 */
public interface ShardStateService {

    /**
     * Maximum byte length permitted for a single replicated {@link SharedStateEntry#payload()} ({@code S-004}).
     */
    int MAX_SHARED_STATE_PAYLOAD_BYTES = 32_768;

    /**
     * Scoped handle returned by contributor and listener registrations for clean teardown ({@code S-002}).
     */
    interface RegistrationHandle extends AutoCloseable {
        /**
         * Returns whether this registration is still active.
         *
         * @return {@code true} if active, {@code false} once closed or unregistered
         */
        boolean isActive();

        /**
         * Unregisters this contributor or listener idempotently.
         */
        @Override
        void close();
    }

    /**
     * Immutable replicated shared-server state record ordered by last-writer-wins
     * {@code (version, timestampMs, originShardId)}.
     *
     * @param namespace     logical namespace (e.g. {@code "claims:lands"}, {@code "mc:teams"})
     * @param key           entry key within {@code namespace}
     * @param format        payload format archetype
     * @param version       monotonic version counter supplied by the publisher
     * @param timestampMs   epoch millisecond timestamp recorded when published
     * @param originShardId shard identifier that originated this update
     * @param payload       defensively copied binary payload ({@code <= 32 KiB})
     */
    record SharedStateEntry(
        String namespace,
        String key,
        ShardStateContributor.PayloadFormat format,
        long version,
        long timestampMs,
        String originShardId,
        byte[] payload
    ) {
        /**
         * Validates fields and defensively copies {@code payload}.
         *
         * @param namespace     logical namespace
         * @param key           entry key within {@code namespace}
         * @param format        payload format archetype
         * @param version       monotonic version counter
         * @param timestampMs   epoch millisecond timestamp
         * @param originShardId shard identifier that originated this update
         * @param payload       binary payload bytes
         * @throws IllegalArgumentException if {@code namespace} or {@code key} is blank,
         *                                  or {@code payload} exceeds {@link #MAX_SHARED_STATE_PAYLOAD_BYTES}
         */
        public SharedStateEntry {
            Objects.requireNonNull(namespace, "namespace");
            if (namespace.isBlank()) {
                throw new IllegalArgumentException("namespace must not be blank");
            }
            Objects.requireNonNull(key, "key");
            if (key.isBlank()) {
                throw new IllegalArgumentException("key must not be blank");
            }
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(originShardId, "originShardId");
            Objects.requireNonNull(payload, "payload");
            if (payload.length > MAX_SHARED_STATE_PAYLOAD_BYTES) {
                throw new IllegalArgumentException(
                    "Shared state payload exceeds " + MAX_SHARED_STATE_PAYLOAD_BYTES + " bytes: " + payload.length
                );
            }
            payload = payload.clone();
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
            if (!(o instanceof final SharedStateEntry that)) {
                return false;
            }
            return this.version == that.version
                && this.timestampMs == that.timestampMs
                && this.namespace.equals(that.namespace)
                && this.key.equals(that.key)
                && this.format == that.format
                && this.originShardId.equals(that.originShardId)
                && Arrays.equals(this.payload, that.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.namespace, this.key, this.format, this.version, this.timestampMs, this.originShardId);
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "SharedStateEntry[namespace=" + this.namespace
                + ", key=" + this.key
                + ", format=" + this.format
                + ", version=" + this.version
                + ", timestampMs=" + this.timestampMs
                + ", originShardId=" + this.originShardId
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    /**
     * Listener invoked when a replicated shared-server state entry is accepted into the local
     * store from a remote shard (or local publish).
     */
    @FunctionalInterface
    interface SharedStateListener {
        /**
         * Invoked when an entry in a subscribed namespace is updated.
         *
         * <p>Listeners must not perform blocking I/O ({@code S-005}) and should marshal world or
         * entity mutations onto the appropriate Folia region/global scheduler.</p>
         *
         * @param entry accepted shared-state entry
         */
        void onSharedStateUpdated(SharedStateEntry entry);
    }

    /**
     * Returns whether multi-node GoldLeaf sharding is currently active on this server.
     *
     * @return {@code true} if an active sharding engine is attached
     */
    boolean isShardingActive();

    /**
     * Returns the local shard identifier, or {@code "local"} when sharding is disabled.
     *
     * @return local shard node identifier
     */
    String localShardId();

    /**
     * Registers a {@link ShardStateContributor} for cross-shard player handoffs.
     *
     * @param contributor contributor implementation
     * @return scoped handle that unregisters this contributor on {@link RegistrationHandle#close()}
     * @throws IllegalArgumentException if {@code contributorId()} or {@code ownerId()} is blank
     */
    RegistrationHandle registerContributor(ShardStateContributor contributor);

    /**
     * Unregisters all contributors and shared-state subscriptions owned by {@code ownerId}
     * (e.g., on plugin disable, {@code S-002}).
     *
     * @param ownerId owning plugin or subsystem identifier
     * @return total number of contributors and subscriptions removed
     */
    int unregisterAllForOwner(String ownerId);

    /**
     * Returns an immutable snapshot of all currently registered contributor identifiers.
     *
     * @return immutable set of contributor IDs
     */
    Set<String> registeredContributorIds();

    /**
     * Publishes a shared-server state update to the local LWW store and broadcasts it to peer
     * shards via LSHD frame {@code 0x1B} when sharding is active.
     *
     * @param namespace logical namespace (non-blank)
     * @param key       entry key within {@code namespace} (non-blank)
     * @param format    payload format archetype
     * @param version   monotonic version number
     * @param payload   binary payload ({@code <= 32 KiB})
     * @return {@code true} if the entry won LWW resolution and updated the local store
     */
    boolean publishSharedState(
        String namespace,
        String key,
        ShardStateContributor.PayloadFormat format,
        long version,
        byte[] payload
    );

    /**
     * Looks up the latest accepted shared-server state entry for {@code (namespace, key)}.
     *
     * @param namespace logical namespace
     * @param key       entry key
     * @return latest {@link SharedStateEntry}, or {@code null} if absent
     */
    @Nullable SharedStateEntry getSharedState(String namespace, String key);

    /**
     * Subscribes to accepted shared-server state updates for {@code namespace}.
     *
     * @param ownerId   owning plugin or subsystem identifier (used for {@link #unregisterAllForOwner})
     * @param namespace logical namespace to subscribe to (non-blank)
     * @param listener  callback invoked on accepted updates
     * @return scoped handle that unsubscribes on {@link RegistrationHandle#close()}
     */
    RegistrationHandle subscribeSharedState(String ownerId, String namespace, SharedStateListener listener);

    /**
     * Global service holder populated by the server bootstrap at startup.
     */
    final class Holder {
        private static volatile @Nullable ShardStateService instance;

        private Holder() {
        }
    }

    /**
     * Returns the registered global {@link ShardStateService} instance, if available.
     *
     * @return active {@link ShardStateService}, or {@code null} if not registered
     */
    static @Nullable ShardStateService get() {
        return Holder.instance;
    }

    /**
     * Registers or clears the global {@link ShardStateService} instance.
     *
     * @param service service implementation to register, or {@code null} to clear
     */
    static void register(final @Nullable ShardStateService service) {
        Holder.instance = service;
    }
}
