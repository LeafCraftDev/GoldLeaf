package dev.leafcraft.goldleaf.sharding;

import io.papermc.paper.sharding.ShardStateContributor;
import io.papermc.paper.sharding.ShardStateService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 implementation of the public {@link ShardStateService} SPI ({@code goldleaf-ADR-034},
 * {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Manages plugin-registered {@link ShardStateContributor} instances, serializes per-player
 * contributions and runtime companion entities (vehicles, mounts, pets, leashed entities) into the
 * reserved {@value #NBT_ROOT_KEY} section of {@code 0x15} player handoff snapshots, and replicates
 * last-writer-wins Shared Server State across peers over LSHD frame {@code 0x1B}.</p>
 */
public final class GoldLeafShardStateService implements ShardStateService {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafShardStateService.class);

    /** Reserved top-level key inside {@code ServerPlayer} {@code 0x15} snapshots. */
    public static final String NBT_ROOT_KEY = "GoldLeafShardContributions";
    private static final String NBT_ORIGIN_SHARD = "OriginShard";
    private static final String NBT_ENTRIES = "Entries";
    private static final String NBT_CONTRIBUTOR_ID = "Id";
    private static final String NBT_FORMAT = "Format";
    private static final String NBT_VERSION = "Version";
    private static final String NBT_PAYLOAD = "Payload";
    private static final String NBT_COMPANIONS = "Companions";
    private static final String NBT_ENTITY_UUID_MOST = "UuidMost";
    private static final String NBT_ENTITY_UUID_LEAST = "UuidLeast";
    private static final String NBT_ENTITY_TYPE = "Type";
    private static final String NBT_COMPANION_ROLE = "Role";
    private static final String NBT_OFFSET_X = "OffX";
    private static final String NBT_OFFSET_Y = "OffY";
    private static final String NBT_OFFSET_Z = "OffZ";
    private static final String NBT_ENTITY_NBT = "Nbt";

    private static final GoldLeafShardStateService GLOBAL = new GoldLeafShardStateService(System::currentTimeMillis);
    private static final ThreadLocal<@Nullable ServerPlayer> ACTIVE_HANDOFF_PLAYER = new ThreadLocal<>();

    private record RegisteredContributor(String contributorId, String ownerId, ShardStateContributor contributor) {
    }

    private record SharedStateKey(String namespace, String key) {
    }

    private record SubscribedListener(String ownerId, String namespace, SharedStateListener listener) {
    }

    private final LongSupplier clockMs;
    private final ConcurrentHashMap<String, RegisteredContributor> contributors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SharedStateKey, SharedStateEntry> sharedStateStore = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SubscribedListener>> sharedStateListeners =
        new ConcurrentHashMap<>();
    private volatile @Nullable GoldLeafShardEngine activeEngine;

    private final LongAdder contributionsCaptured = new LongAdder();
    private final LongAdder contributionsApplied = new LongAdder();
    private final LongAdder contributorErrorsIsolated = new LongAdder();
    private final LongAdder sharedStatePublished = new LongAdder();
    private final LongAdder sharedStateInboundApplied = new LongAdder();

    public GoldLeafShardStateService(final LongSupplier clockMs) {
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    public static GoldLeafShardStateService global() {
        return GLOBAL;
    }

    /**
     * Returns the {@link ServerPlayer} currently executing {@link #capturePlayerContributions} or
     * {@link #applyPlayerContributions} on the current Folia region thread, or {@code null}
     * outside a live handoff callback.
     */
    static @Nullable ServerPlayer currentHandoffPlayer() {
        return ACTIVE_HANDOFF_PLAYER.get();
    }

    /**
     * Attaches (or detaches when {@code null}) the active {@link GoldLeafShardEngine} for {@code 0x1B}
     * shared-state sync and shard identity resolution.
     */
    public void attachEngine(final @Nullable GoldLeafShardEngine engine) {
        final GoldLeafShardEngine previous = this.activeEngine;
        if (previous != null && previous != engine) {
            previous.setSharedStateListener(null);
        }
        this.activeEngine = engine;
        if (engine != null) {
            engine.setSharedStateListener(this::onInboundSharedStateSync);
        }
    }

    @Override
    public boolean isShardingActive() {
        return this.activeEngine != null;
    }

    @Override
    public String localShardId() {
        final GoldLeafShardEngine engine = this.activeEngine;
        return engine != null ? engine.localNodeId() : "local";
    }

    @Override
    public RegistrationHandle registerContributor(final ShardStateContributor contributor) {
        Objects.requireNonNull(contributor, "contributor");
        final String contributorId = Objects.requireNonNull(contributor.contributorId(), "contributorId").trim();
        final String ownerId = Objects.requireNonNull(contributor.ownerId(), "ownerId").trim();
        if (contributorId.isEmpty()) {
            throw new IllegalArgumentException("contributorId must not be blank");
        }
        if (ownerId.isEmpty()) {
            throw new IllegalArgumentException("ownerId must not be blank");
        }
        final RegisteredContributor entry = new RegisteredContributor(contributorId, ownerId, contributor);
        this.contributors.put(contributorId, entry);
        final AtomicBoolean active = new AtomicBoolean(true);
        return new RegistrationHandle() {
            @Override
            public boolean isActive() {
                return active.get() && GoldLeafShardStateService.this.contributors.get(contributorId) == entry;
            }

            @Override
            public void close() {
                if (active.compareAndSet(true, false)) {
                    GoldLeafShardStateService.this.contributors.remove(contributorId, entry);
                }
            }
        };
    }

    @Override
    public int unregisterAllForOwner(final String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return 0;
        }
        final String targetOwner = ownerId.trim();
        int removed = 0;
        for (final var entry : this.contributors.entrySet()) {
            if (entry.getValue().ownerId().equals(targetOwner)
                && this.contributors.remove(entry.getKey(), entry.getValue())) {
                removed++;
            }
        }
        for (final var entry : this.sharedStateListeners.entrySet()) {
            final CopyOnWriteArrayList<SubscribedListener> list = entry.getValue();
            final int[] removedFromList = {0};
            list.removeIf(sub -> {
                if (sub.ownerId().equals(targetOwner)) {
                    removedFromList[0]++;
                    return true;
                }
                return false;
            });
            removed += removedFromList[0];
            if (list.isEmpty()) {
                this.sharedStateListeners.remove(entry.getKey(), list);
            }
        }
        return removed;
    }

    @Override
    public Set<String> registeredContributorIds() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(this.contributors.keySet()));
    }

    @Override
    public boolean publishSharedState(
        final String namespace,
        final String key,
        final ShardStateContributor.PayloadFormat format,
        final long version,
        final byte[] payload
    ) {
        final SharedStateEntry candidate = new SharedStateEntry(
            namespace,
            key,
            format,
            version,
            this.clockMs.getAsLong(),
            localShardId(),
            payload
        );
        final boolean accepted = applySharedStateIfNewer(candidate);
        if (!accepted) {
            return false;
        }
        this.sharedStatePublished.increment();
        notifySharedStateListeners(candidate);
        final GoldLeafShardEngine engine = this.activeEngine;
        if (engine != null) {
            engine.broadcastSharedStateSync(
                candidate.namespace(),
                candidate.key(),
                candidate.format().ordinal(),
                candidate.version(),
                candidate.timestampMs(),
                candidate.payload()
            );
        }
        return true;
    }

    @Override
    public @Nullable SharedStateEntry getSharedState(final String namespace, final String key) {
        if (namespace == null || namespace.isBlank() || key == null || key.isBlank()) {
            return null;
        }
        return this.sharedStateStore.get(new SharedStateKey(namespace, key));
    }

    @Override
    public RegistrationHandle subscribeSharedState(
        final String ownerId,
        final String namespace,
        final SharedStateListener listener
    ) {
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(listener, "listener");
        final String trimmedOwner = ownerId.trim();
        final String trimmedNamespace = namespace.trim();
        if (trimmedOwner.isEmpty()) {
            throw new IllegalArgumentException("ownerId must not be blank");
        }
        if (trimmedNamespace.isEmpty()) {
            throw new IllegalArgumentException("namespace must not be blank");
        }
        final SubscribedListener sub = new SubscribedListener(trimmedOwner, trimmedNamespace, listener);
        final CopyOnWriteArrayList<SubscribedListener> list = this.sharedStateListeners.computeIfAbsent(
            trimmedNamespace,
            ignored -> new CopyOnWriteArrayList<>()
        );
        list.add(sub);
        final AtomicBoolean active = new AtomicBoolean(true);
        return new RegistrationHandle() {
            @Override
            public boolean isActive() {
                return active.get() && list.contains(sub);
            }

            @Override
            public void close() {
                if (active.compareAndSet(true, false)) {
                    list.remove(sub);
                    if (list.isEmpty()) {
                        GoldLeafShardStateService.this.sharedStateListeners.remove(trimmedNamespace, list);
                    }
                }
            }
        };
    }

    /**
     * Captures all registered {@link ShardStateContributor} payloads for a migrating
     * {@link ServerPlayer} into {@code snapshotTag} under {@value #NBT_ROOT_KEY}.
     */
    public int capturePlayerContributions(
        final ServerPlayer player,
        final String targetShardId,
        final CompoundTag snapshotTag
    ) {
        Objects.requireNonNull(player, "player");
        final String worldName = GoldLeafShardLeaseTable.resolveWorldId(player.level());
        final ServerPlayer previous = ACTIVE_HANDOFF_PLAYER.get();
        ACTIVE_HANDOFF_PLAYER.set(player);
        try {
            return capturePlayerContributions(player.getUUID(), worldName, targetShardId, snapshotTag);
        } finally {
            if (previous != null) {
                ACTIVE_HANDOFF_PLAYER.set(previous);
            } else {
                ACTIVE_HANDOFF_PLAYER.remove();
            }
        }
    }

    /**
     * Captures all registered {@link ShardStateContributor} payloads for {@code playerId} into
     * {@code snapshotTag} under {@value #NBT_ROOT_KEY}.
     *
     * @return number of non-null contributions serialized
     */
    public int capturePlayerContributions(
        final UUID playerId,
        final String worldName,
        final String targetShardId,
        final CompoundTag snapshotTag
    ) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(worldName, "worldName");
        Objects.requireNonNull(targetShardId, "targetShardId");
        Objects.requireNonNull(snapshotTag, "snapshotTag");
        if (this.contributors.isEmpty()) {
            return 0;
        }
        final String localShard = localShardId();
        final ShardStateContributor.PlayerStateContext context = new ShardStateContributor.PlayerStateContext(
            playerId,
            worldName,
            localShard,
            targetShardId
        );
        final ListTag entriesTag = new ListTag();
        int capturedCount = 0;
        for (final RegisteredContributor reg : this.contributors.values()) {
            try {
                final ShardStateContributor.StateContribution contribution = reg.contributor().capturePlayerState(context);
                if (contribution == null) {
                    continue;
                }
                entriesTag.add(encodeContributionTag(reg.contributorId(), contribution));
                capturedCount++;
                this.contributionsCaptured.increment();
            } catch (final RuntimeException ex) {
                this.contributorErrorsIsolated.increment();
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] ShardStateContributor '{}' (owner='{}') failed during capturePlayerState for {}: {}",
                    reg.contributorId(),
                    reg.ownerId(),
                    playerId,
                    ex.getMessage(),
                    ex
                );
            }
        }
        if (capturedCount > 0) {
            final CompoundTag root = new CompoundTag();
            root.putString(NBT_ORIGIN_SHARD, localShard);
            root.put(NBT_ENTRIES, entriesTag);
            snapshotTag.put(NBT_ROOT_KEY, root);
        }
        return capturedCount;
    }

    /**
     * Extracts and applies any {@value #NBT_ROOT_KEY} contributions carried inside an arriving
     * {@link ServerPlayer}'s {@code 0x15} snapshot.
     */
    public int applyPlayerContributions(
        final ServerPlayer player,
        final @Nullable CompoundTag inboundSnapshotTag
    ) {
        if (inboundSnapshotTag == null) {
            return 0;
        }
        Objects.requireNonNull(player, "player");
        final String worldName = GoldLeafShardLeaseTable.resolveWorldId(player.level());
        final ServerPlayer previous = ACTIVE_HANDOFF_PLAYER.get();
        ACTIVE_HANDOFF_PLAYER.set(player);
        try {
            return applyPlayerContributions(player.getUUID(), worldName, inboundSnapshotTag);
        } finally {
            if (previous != null) {
                ACTIVE_HANDOFF_PLAYER.set(previous);
            } else {
                ACTIVE_HANDOFF_PLAYER.remove();
            }
        }
    }

    /**
     * Extracts and applies any {@value #NBT_ROOT_KEY} contributions carried inside
     * {@code inboundSnapshotTag} for {@code playerId}.
     *
     * @return number of contributions delivered to registered contributors
     */
    public int applyPlayerContributions(
        final UUID playerId,
        final String worldName,
        final @Nullable CompoundTag inboundSnapshotTag
    ) {
        if (inboundSnapshotTag == null || !inboundSnapshotTag.contains(NBT_ROOT_KEY)) {
            return 0;
        }
        final CompoundTag root = inboundSnapshotTag.getCompound(NBT_ROOT_KEY).orElse(null);
        if (root == null) {
            return 0;
        }
        final String originShard = root.getString(NBT_ORIGIN_SHARD).orElse("unknown");
        final ListTag entriesTag = root.getList(NBT_ENTRIES).orElse(null);
        if (entriesTag == null || entriesTag.isEmpty()) {
            return 0;
        }
        final ShardStateContributor.PlayerStateContext context = new ShardStateContributor.PlayerStateContext(
            playerId,
            worldName,
            localShardId(),
            originShard
        );
        int appliedCount = 0;
        for (int i = 0; i < entriesTag.size(); i++) {
            final CompoundTag entryTag = entriesTag.getCompound(i).orElse(null);
            if (entryTag == null) {
                continue;
            }
            final String contributorId = entryTag.getString(NBT_CONTRIBUTOR_ID).orElse("");
            if (contributorId.isEmpty()) {
                continue;
            }
            final RegisteredContributor reg = this.contributors.get(contributorId);
            if (reg == null) {
                continue;
            }
            try {
                final ShardStateContributor.StateContribution contribution = decodeContributionTag(entryTag);
                reg.contributor().applyPlayerState(context, contribution);
                appliedCount++;
                this.contributionsApplied.increment();
            } catch (final RuntimeException ex) {
                this.contributorErrorsIsolated.increment();
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] ShardStateContributor '{}' (owner='{}') failed during applyPlayerState for {}: {}",
                    reg.contributorId(),
                    reg.ownerId(),
                    playerId,
                    ex.getMessage(),
                    ex
                );
            }
        }
        return appliedCount;
    }

    /**
     * Clears all registered contributors, listeners, and shared-state entries (for tests/shutdown).
     */
    public void clearAll() {
        this.contributors.clear();
        this.sharedStateStore.clear();
        this.sharedStateListeners.clear();
    }

    public long contributionsCaptured() {
        return this.contributionsCaptured.sum();
    }

    public long contributionsApplied() {
        return this.contributionsApplied.sum();
    }

    public long contributorErrorsIsolated() {
        return this.contributorErrorsIsolated.sum();
    }

    public long sharedStatePublished() {
        return this.sharedStatePublished.sum();
    }

    public long sharedStateInboundApplied() {
        return this.sharedStateInboundApplied.sum();
    }

    private void onInboundSharedStateSync(final GoldLeafShardPeerTransport.SharedStateSync sync) {
        final ShardStateContributor.PayloadFormat[] formats = ShardStateContributor.PayloadFormat.values();
        if (sync.formatOrdinal() < 0 || sync.formatOrdinal() >= formats.length) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Ignoring inbound 0x1B shared state sync for {}:{} with unknown format ordinal {}",
                sync.namespace(),
                sync.key(),
                sync.formatOrdinal()
            );
            return;
        }
        final SharedStateEntry entry;
        try {
            entry = new SharedStateEntry(
                sync.namespace(),
                sync.key(),
                formats[sync.formatOrdinal()],
                sync.version(),
                sync.timestampMs(),
                sync.originShardId(),
                sync.payload()
            );
        } catch (final IllegalArgumentException ex) {
            LOGGER.warn(
                "[GoldLeaf-Shard S-004] Rejected invalid inbound 0x1B shared state sync for {}:{}: {}",
                sync.namespace(),
                sync.key(),
                ex.getMessage()
            );
            return;
        }
        if (applySharedStateIfNewer(entry)) {
            this.sharedStateInboundApplied.increment();
            notifySharedStateListeners(entry);
        }
    }

    private boolean applySharedStateIfNewer(final SharedStateEntry candidate) {
        final SharedStateKey key = new SharedStateKey(candidate.namespace(), candidate.key());
        final boolean[] updated = {false};
        this.sharedStateStore.compute(key, (ignored, existing) -> {
            if (existing == null || isNewer(candidate, existing)) {
                updated[0] = true;
                return candidate;
            }
            return existing;
        });
        return updated[0];
    }

    private static boolean isNewer(final SharedStateEntry candidate, final SharedStateEntry existing) {
        if (candidate.version() != existing.version()) {
            return candidate.version() > existing.version();
        }
        if (candidate.timestampMs() != existing.timestampMs()) {
            return candidate.timestampMs() > existing.timestampMs();
        }
        return candidate.originShardId().compareTo(existing.originShardId()) > 0;
    }

    private void notifySharedStateListeners(final SharedStateEntry entry) {
        final CopyOnWriteArrayList<SubscribedListener> listeners = this.sharedStateListeners.get(entry.namespace());
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (final SubscribedListener sub : listeners) {
            try {
                sub.listener().onSharedStateUpdated(entry);
            } catch (final RuntimeException ex) {
                this.contributorErrorsIsolated.increment();
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] SharedStateListener (owner='{}', namespace='{}') failed on key '{}': {}",
                    sub.ownerId(),
                    sub.namespace(),
                    entry.key(),
                    ex.getMessage(),
                    ex
                );
            }
        }
    }

    private static CompoundTag encodeContributionTag(
        final String contributorId,
        final ShardStateContributor.StateContribution contribution
    ) {
        final CompoundTag tag = new CompoundTag();
        tag.putString(NBT_CONTRIBUTOR_ID, contributorId);
        tag.putInt(NBT_FORMAT, contribution.format().ordinal());
        tag.putLong(NBT_VERSION, contribution.version());
        final byte[] payload = contribution.payload();
        if (payload.length > 0) {
            tag.putByteArray(NBT_PAYLOAD, payload);
        }
        final List<ShardStateContributor.CompanionEntityRecord> companions = contribution.companions();
        if (!companions.isEmpty()) {
            final ListTag companionsTag = new ListTag();
            for (final ShardStateContributor.CompanionEntityRecord rec : companions) {
                final CompoundTag comp = new CompoundTag();
                comp.putLong(NBT_ENTITY_UUID_MOST, rec.entityId().getMostSignificantBits());
                comp.putLong(NBT_ENTITY_UUID_LEAST, rec.entityId().getLeastSignificantBits());
                comp.putString(NBT_ENTITY_TYPE, rec.entityTypeKey());
                comp.putInt(NBT_COMPANION_ROLE, rec.role().ordinal());
                comp.putDouble(NBT_OFFSET_X, rec.offsetX());
                comp.putDouble(NBT_OFFSET_Y, rec.offsetY());
                comp.putDouble(NBT_OFFSET_Z, rec.offsetZ());
                final byte[] nbtBytes = rec.nbtPayload();
                if (nbtBytes.length > 0) {
                    comp.putByteArray(NBT_ENTITY_NBT, nbtBytes);
                }
                companionsTag.add(comp);
            }
            tag.put(NBT_COMPANIONS, companionsTag);
        }
        return tag;
    }

    private static ShardStateContributor.StateContribution decodeContributionTag(final CompoundTag tag) {
        final ShardStateContributor.PayloadFormat[] formats = ShardStateContributor.PayloadFormat.values();
        final int formatOrdinal = tag.getInt(NBT_FORMAT).orElse(0);
        if (formatOrdinal < 0 || formatOrdinal >= formats.length) {
            throw new IllegalArgumentException("Unknown PayloadFormat ordinal: " + formatOrdinal);
        }
        final long version = tag.getLong(NBT_VERSION).orElse(0L);
        final byte[] payload = tag.getByteArray(NBT_PAYLOAD).orElse(new byte[0]);
        final List<ShardStateContributor.CompanionEntityRecord> companions = new ArrayList<>();
        final ListTag companionsTag = tag.getList(NBT_COMPANIONS).orElse(null);
        if (companionsTag != null && !companionsTag.isEmpty()) {
            final ShardStateContributor.CompanionRole[] roles = ShardStateContributor.CompanionRole.values();
            for (int i = 0; i < companionsTag.size(); i++) {
                final CompoundTag comp = companionsTag.getCompound(i).orElse(null);
                if (comp == null) {
                    continue;
                }
                final UUID entityId = new UUID(
                    comp.getLong(NBT_ENTITY_UUID_MOST).orElse(0L),
                    comp.getLong(NBT_ENTITY_UUID_LEAST).orElse(0L)
                );
                final String entityType = comp.getString(NBT_ENTITY_TYPE).orElse("");
                final int roleOrdinal = comp.getInt(NBT_COMPANION_ROLE).orElse(0);
                if (roleOrdinal < 0 || roleOrdinal >= roles.length) {
                    throw new IllegalArgumentException("Unknown CompanionRole ordinal: " + roleOrdinal);
                }
                final double offX = comp.getDouble(NBT_OFFSET_X).orElse(0.0D);
                final double offY = comp.getDouble(NBT_OFFSET_Y).orElse(0.0D);
                final double offZ = comp.getDouble(NBT_OFFSET_Z).orElse(0.0D);
                final byte[] nbtBytes = comp.getByteArray(NBT_ENTITY_NBT).orElse(new byte[0]);
                companions.add(new ShardStateContributor.CompanionEntityRecord(
                    entityId,
                    entityType,
                    roles[roleOrdinal],
                    offX,
                    offY,
                    offZ,
                    nbtBytes
                ));
            }
        }
        return new ShardStateContributor.StateContribution(formats[formatOrdinal], version, payload, companions);
    }
}
