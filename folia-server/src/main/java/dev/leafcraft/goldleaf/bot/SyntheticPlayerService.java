package dev.leafcraft.goldleaf.bot;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 1 opt-in, region-safe synthetic player / bot SPI ({@code goldleaf-ADR-015}).
 *
 * <p>Guarantees:
 * <ul>
 *   <li><strong>Default-off fail-closed ({@code S-004}):</strong> Rejects spawn requests with
 *       {@link IllegalStateException} when {@code goldleaf.yml bots.enabled} is {@code false}.</li>
 *   <li><strong>Deterministic non-colliding UUIDs:</strong> Derived from the dedicated
 *       {@code GoldLeaf:SyntheticPlayer:} namespace.</li>
 *   <li><strong>Hard quotas:</strong> Enforces {@code bots.max-total} and
 *       {@code bots.max-per-player} atomically.</li>
 *   <li><strong>Region-owned dispatch ({@code F-001}..{@code F-003}):</strong> All spawns,
 *       teleports, actions, controllers, and despawns execute through {@link RegionDispatcher}.</li>
 *   <li><strong>Zero resource leaks ({@code S-002}):</strong> {@link #despawn(UUID)},
 *       {@link #onOwnerQuit(UUID)}, and {@link #shutdownAll()} release all active handles,
 *       controllers, and chunk-loader/ticket hooks idempotently.</li>
 * </ul>
 * </p>
 */
public final class SyntheticPlayerService {

    private static final Logger LOGGER = LoggerFactory.getLogger(SyntheticPlayerService.class);
    private static final String UUID_NAMESPACE_PREFIX = "GoldLeaf:SyntheticPlayer:";
    private static final SyntheticPlayerService GLOBAL = new SyntheticPlayerService();

    /**
     * Region-thread scheduling seam so spawns, teleports, and despawns execute on the target
     * chunk's owning Folia region thread ({@code F-001}..{@code F-003}, {@code S-005}).
     */
    @FunctionalInterface
    public interface RegionDispatcher {
        void executeOnRegion(String worldName, int chunkX, int chunkZ, Runnable task);
    }

    /**
     * Optional callback for synthetic player chat / trade-bus messages without flooding global
     * server chat at high bot densities.
     */
    @FunctionalInterface
    public interface ChatListener {
        void onBotChat(SyntheticPlayerHandle handle, String message);
    }

    /**
     * Optional lifecycle hook for attaching/detaching NMS {@code ServerPlayer} and
     * {@code RegionizedPlayerChunkLoader} handles on the owning region thread ({@code S-002}).
     */
    public interface LifecycleBridge {
        void onAttach(SyntheticPlayerHandle handle);

        void onTeleport(SyntheticPlayerHandle handle, SyntheticPlayerHandle.PositionSnapshot target);

        void onDetach(SyntheticPlayerHandle handle);

        default void onAction(final SyntheticPlayerHandle handle, final SyntheticPlayerAction action) {
        }

        default void onRepeatingActionChanged(
            final SyntheticPlayerHandle handle,
            final SyntheticPlayerAction.Kind kind,
            final @Nullable SyntheticPlayerAction action
        ) {
        }

        default void onStopAllRepeatingActions(final SyntheticPlayerHandle handle) {
        }

        default void onControllerChanged(
            final SyntheticPlayerHandle handle,
            final @Nullable SyntheticPlayerController controller
        ) {
        }
    }

    private final ConcurrentHashMap<UUID, SyntheticPlayerHandle> activeByUuid = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UUID> activeNameToUuid = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, AtomicInteger> ownerCounts = new ConcurrentHashMap<>();
    private volatile RegionDispatcher regionDispatcher = (world, chunkX, chunkZ, task) -> task.run();
    private volatile @Nullable LifecycleBridge lifecycleBridge;
    private volatile @Nullable ChatListener chatListener;

    public static SyntheticPlayerService global() {
        return GLOBAL;
    }

    public static UUID deterministicUuid(final String botName) {
        Objects.requireNonNull(botName, "botName");
        final String normalized = botName.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("botName must not be blank");
        }
        return UUID.nameUUIDFromBytes((UUID_NAMESPACE_PREFIX + normalized).getBytes(StandardCharsets.UTF_8));
    }

    public void setRegionDispatcher(final RegionDispatcher dispatcher) {
        this.regionDispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    }

    public void setLifecycleBridge(final @Nullable LifecycleBridge bridge) {
        this.lifecycleBridge = bridge;
    }

    public @Nullable LifecycleBridge lifecycleBridge() {
        return this.lifecycleBridge;
    }

    public void setChatListener(final @Nullable ChatListener listener) {
        this.chatListener = listener;
    }

    public @Nullable ChatListener chatListener() {
        return this.chatListener;
    }

    public int activeCount() {
        return this.activeByUuid.size();
    }

    public boolean isSyntheticPlayer(final @Nullable UUID uuid) {
        return uuid != null && this.activeByUuid.containsKey(uuid);
    }

    public Collection<SyntheticPlayerHandle> activeHandles() {
        return Collections.unmodifiableCollection(this.activeByUuid.values());
    }

    public @Nullable SyntheticPlayerHandle get(final @Nullable UUID syntheticUuid) {
        return syntheticUuid == null ? null : this.activeByUuid.get(syntheticUuid);
    }

    /**
     * Spawns a region-owned synthetic player after enforcing config opt-in and global/per-owner
     * quotas.
     */
    public CompletableFuture<SyntheticPlayerHandle> spawn(
        final String name,
        final UUID ownerUuid,
        final SyntheticPlayerHandle.PositionSnapshot spawnPosition,
        final boolean requestChunkLoading
    ) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(ownerUuid, "ownerUuid");
        Objects.requireNonNull(spawnPosition, "spawnPosition");

        final GoldLeafConfig.Bots cfg = GoldLeafConfig.get().bots;
        if (!cfg.enabled) {
            throw new IllegalStateException(
                "GoldLeaf synthetic players are disabled (set goldleaf.yml bots.enabled: true to opt in)"
            );
        }

        final String normalizedName = name.trim();
        if (normalizedName.isEmpty() || normalizedName.length() > 16) {
            throw new IllegalArgumentException("Synthetic player name must be 1..16 chars, got '" + name + "'");
        }

        final UUID botUuid = deterministicUuid(normalizedName);
        final String nameKey = normalizedName.toLowerCase(java.util.Locale.ROOT);
        final boolean chunkLoading = requestChunkLoading && cfg.allowChunkLoading;

        final SyntheticPlayerHandle handle = new SyntheticPlayerHandle(
            botUuid,
            normalizedName,
            ownerUuid,
            chunkLoading,
            spawnPosition
        );

        synchronized (this) {
            if (this.activeByUuid.size() >= cfg.maxTotal) {
                throw new IllegalStateException(
                    "Global synthetic player limit reached (" + cfg.maxTotal + ")"
                );
            }
            if (this.activeByUuid.containsKey(botUuid) || this.activeNameToUuid.containsKey(nameKey)) {
                throw new IllegalStateException(
                    "Synthetic player '" + normalizedName + "' is already active"
                );
            }
            final AtomicInteger ownerCounter = this.ownerCounts.computeIfAbsent(ownerUuid, ignored -> new AtomicInteger());
            if (ownerCounter.get() >= cfg.maxPerPlayer) {
                throw new IllegalStateException(
                    "Per-player synthetic player limit reached (" + cfg.maxPerPlayer + ") for owner " + ownerUuid
                );
            }
            ownerCounter.incrementAndGet();
            this.activeByUuid.put(botUuid, handle);
            this.activeNameToUuid.put(nameKey, botUuid);
        }

        final CompletableFuture<SyntheticPlayerHandle> future = new CompletableFuture<>();
        final int chunkX = (int) Math.floor(spawnPosition.x()) >> 4;
        final int chunkZ = (int) Math.floor(spawnPosition.z()) >> 4;
        try {
            this.regionDispatcher.executeOnRegion(spawnPosition.worldName(), chunkX, chunkZ, () -> {
                try {
                    final LifecycleBridge bridge = this.lifecycleBridge;
                    if (bridge != null) {
                        bridge.onAttach(handle);
                    }
                    future.complete(handle);
                } catch (final Throwable t) {
                    LOGGER.warn("Failed to attach synthetic player '{}' on owning region thread", normalizedName, t);
                    cleanupHandle(handle);
                    future.completeExceptionally(t);
                }
            });
        } catch (final Throwable t) {
            LOGGER.warn("Failed to schedule synthetic player '{}' spawn onto region thread", normalizedName, t);
            cleanupHandle(handle);
            future.completeExceptionally(t);
        }
        return future;
    }

    /**
     * Installs or removes a region-owned per-tick {@link SyntheticPlayerController} on the bot's
     * owning region thread ({@code F-001}..{@code F-003}, {@code S-002}).
     */
    public CompletableFuture<Void> setController(
        final UUID syntheticUuid,
        final @Nullable SyntheticPlayerController controller
    ) {
        Objects.requireNonNull(syntheticUuid, "syntheticUuid");
        final SyntheticPlayerHandle handle = this.activeByUuid.get(syntheticUuid);
        if (handle == null || !handle.isActive()) {
            throw new IllegalStateException("Synthetic player not active: " + syntheticUuid);
        }
        final SyntheticPlayerHandle.PositionSnapshot pos = handle.positionSnapshot();
        final CompletableFuture<Void> future = new CompletableFuture<>();
        try {
            this.regionDispatcher.executeOnRegion(
                pos.worldName(),
                (int) Math.floor(pos.x()) >> 4,
                (int) Math.floor(pos.z()) >> 4,
                () -> {
                    try {
                        if (!handle.isActive()) {
                            future.completeExceptionally(
                                new IllegalStateException("Synthetic player despawned before controller attach")
                            );
                            return;
                        }
                        final SyntheticPlayerController prev = handle.swapController(controller);
                        if (prev != null && prev != controller) {
                            safeDetachController(prev, handle);
                        }
                        final LifecycleBridge bridge = this.lifecycleBridge;
                        if (bridge != null) {
                            bridge.onControllerChanged(handle, controller);
                        }
                        future.complete(null);
                    } catch (final Throwable t) {
                        if (t instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("Failed updating controller for synthetic player '{}'", handle.name(), t);
                        future.completeExceptionally(t);
                    }
                }
            );
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("Failed scheduling controller update for synthetic player '{}'", handle.name(), t);
            future.completeExceptionally(t);
        }
        return future;
    }

    /**
     * Executes one region-thread controller tick directly (for headless unit tests and direct
     * region bridges) without allocating futures or cross-thread tasks.
     */
    public int tickControllerOnRegionThread(
        final @Nullable UUID syntheticUuid,
        final SyntheticPlayerObservation observation
    ) {
        Objects.requireNonNull(observation, "observation");
        if (syntheticUuid == null) {
            return 0;
        }
        final SyntheticPlayerHandle handle = this.activeByUuid.get(syntheticUuid);
        if (handle == null || !handle.isActive()) {
            return 0;
        }
        final SyntheticPlayerController controller = handle.controller();
        if (controller == null) {
            return 0;
        }
        final LifecycleBridge bridge = this.lifecycleBridge;
        final int[] count = new int[1];
        try {
            controller.onRegionTick(handle, observation, action -> {
                if (!handle.isActive() || action == null) {
                    return false;
                }
                handle.applyActionDirectly(action);
                if (bridge != null) {
                    bridge.onAction(handle, action);
                }
                count[0]++;
                return true;
            });
            handle.recordControllerTick();
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            handle.recordActionFailure();
            LOGGER.warn("[GoldLeaf-Bot S-004] Controller tick error for synthetic player '{}'", handle.name(), t);
        }
        return count[0];
    }

    /**
     * Enqueues a composable action primitive onto the synthetic player's owning region thread.
     */
    public CompletableFuture<Integer> dispatchAction(
        final UUID syntheticUuid,
        final SyntheticPlayerAction action
    ) {
        Objects.requireNonNull(syntheticUuid, "syntheticUuid");
        Objects.requireNonNull(action, "action");
        final SyntheticPlayerHandle handle = this.activeByUuid.get(syntheticUuid);
        if (handle == null || !handle.isActive()) {
            throw new IllegalStateException("Synthetic player not active: " + syntheticUuid);
        }
        final SyntheticPlayerHandle.PositionSnapshot pos = handle.positionSnapshot();
        final CompletableFuture<Integer> future = new CompletableFuture<>();
        try {
            this.regionDispatcher.executeOnRegion(
                pos.worldName(),
                (int) Math.floor(pos.x()) >> 4,
                (int) Math.floor(pos.z()) >> 4,
                () -> {
                    try {
                        handle.enqueueAction(action);
                        final int drained = handle.drainActionsOnRegionThread();
                        final LifecycleBridge bridge = this.lifecycleBridge;
                        if (bridge != null && drained > 0 && handle.isActive()) {
                            bridge.onAction(handle, action);
                        }
                        if (handle.isActive()) {
                            if (action.isRepeating()) {
                                handle.setRepeatingAction(action);
                                if (bridge != null) {
                                    bridge.onRepeatingActionChanged(handle, action.kind(), action);
                                }
                            } else if (action.isRepeatableKind() && handle.clearRepeatingAction(action.kind())) {
                                if (bridge != null) {
                                    bridge.onRepeatingActionChanged(handle, action.kind(), null);
                                }
                            }
                        }
                        future.complete(drained);
                    } catch (final Throwable t) {
                        if (t instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("Error executing action for synthetic player '{}'", handle.name(), t);
                        future.completeExceptionally(t);
                    }
                }
            );
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("Failed to schedule action for synthetic player '{}' onto region thread", handle.name(), t);
            future.completeExceptionally(t);
        }
        return future;
    }

    /**
     * Cancels one repeating action kind (or all repeating actions when {@code kind == null}) on the
     * synthetic player's owning region thread ({@code F-001}..{@code F-003}, {@code S-002}).
     */
    public CompletableFuture<Integer> stopAction(
        final UUID syntheticUuid,
        final SyntheticPlayerAction.@Nullable Kind kind
    ) {
        Objects.requireNonNull(syntheticUuid, "syntheticUuid");
        final SyntheticPlayerHandle handle = this.activeByUuid.get(syntheticUuid);
        if (handle == null || !handle.isActive()) {
            throw new IllegalStateException("Synthetic player not active: " + syntheticUuid);
        }
        final SyntheticPlayerHandle.PositionSnapshot pos = handle.positionSnapshot();
        final CompletableFuture<Integer> future = new CompletableFuture<>();
        try {
            this.regionDispatcher.executeOnRegion(
                pos.worldName(),
                (int) Math.floor(pos.x()) >> 4,
                (int) Math.floor(pos.z()) >> 4,
                () -> {
                    try {
                        final int stopped;
                        final LifecycleBridge bridge = this.lifecycleBridge;
                        if (kind == null) {
                            stopped = handle.clearAllRepeatingActions();
                            if (bridge != null) {
                                bridge.onStopAllRepeatingActions(handle);
                            }
                        } else {
                            stopped = handle.clearRepeatingAction(kind) ? 1 : 0;
                            if (bridge != null) {
                                bridge.onRepeatingActionChanged(handle, kind, null);
                            }
                        }
                        future.complete(stopped);
                    } catch (final Throwable t) {
                        if (t instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("Failed to stop repeating action for synthetic player '{}'", handle.name(), t);
                        future.completeExceptionally(t);
                    }
                }
            );
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("Failed to schedule stopAction for synthetic player '{}' onto region thread", handle.name(), t);
            future.completeExceptionally(t);
        }
        return future;
    }

    /**
     * Advances repeating actions for {@code syntheticUuid} by one tick on the caller's region
     * thread and forwards fired actions to the active {@link LifecycleBridge}.
     */
    public int tickRepeatingActionsOnRegionThread(final UUID syntheticUuid) {
        if (syntheticUuid == null) {
            return 0;
        }
        final SyntheticPlayerHandle handle = this.activeByUuid.get(syntheticUuid);
        if (handle == null || !handle.isActive()) {
            return 0;
        }
        final List<SyntheticPlayerAction> fired = handle.tickRepeatingActionsOnRegionThread();
        final LifecycleBridge bridge = this.lifecycleBridge;
        if (bridge != null && !fired.isEmpty() && handle.isActive()) {
            for (final SyntheticPlayerAction action : fired) {
                bridge.onAction(handle, action);
            }
        }
        return fired.size();
    }

    /**
     * Teleports a synthetic player across region or dimension boundaries via the target region's
     * dispatcher ({@code F-001}..{@code F-003}).
     */
    public CompletableFuture<SyntheticPlayerHandle.PositionSnapshot> teleport(
        final UUID syntheticUuid,
        final SyntheticPlayerHandle.PositionSnapshot target
    ) {
        Objects.requireNonNull(syntheticUuid, "syntheticUuid");
        Objects.requireNonNull(target, "target");
        final SyntheticPlayerHandle handle = this.activeByUuid.get(syntheticUuid);
        if (handle == null || !handle.isActive()) {
            throw new IllegalStateException("Synthetic player not active: " + syntheticUuid);
        }
        final CompletableFuture<SyntheticPlayerHandle.PositionSnapshot> future = new CompletableFuture<>();
        try {
            this.regionDispatcher.executeOnRegion(
                target.worldName(),
                (int) Math.floor(target.x()) >> 4,
                (int) Math.floor(target.z()) >> 4,
                () -> {
                    try {
                        if (!handle.isActive()) {
                            future.completeExceptionally(
                                new IllegalStateException("Synthetic player despawned before teleport completed")
                            );
                            return;
                        }
                        final LifecycleBridge bridge = this.lifecycleBridge;
                        if (bridge != null) {
                            bridge.onTeleport(handle, target);
                        }
                        handle.updatePosition(target);
                        future.complete(target);
                    } catch (final Throwable t) {
                        if (t instanceof Error err) {
                            throw err;
                        }
                        LOGGER.warn("Failed to teleport synthetic player '{}'", handle.name(), t);
                        future.completeExceptionally(t);
                    }
                }
            );
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("Failed to schedule teleport for synthetic player '{}' onto region thread", handle.name(), t);
            future.completeExceptionally(t);
        }
        return future;
    }

    /**
     * Idempotently despawns a synthetic player and releases all controllers and chunk-loader /
     * ticket hooks ({@code S-002}).
     */
    public boolean despawn(final UUID syntheticUuid) {
        if (syntheticUuid == null) {
            return false;
        }
        final SyntheticPlayerHandle handle = this.activeByUuid.get(syntheticUuid);
        if (handle == null) {
            return false;
        }
        return cleanupHandle(handle);
    }

    /**
     * Despawns all synthetic players owned by a disconnecting player ({@code S-002}).
     */
    public int onOwnerQuit(final UUID ownerUuid) {
        if (ownerUuid == null) {
            return 0;
        }
        final List<SyntheticPlayerHandle> owned = new ArrayList<>();
        for (final SyntheticPlayerHandle handle : this.activeByUuid.values()) {
            if (ownerUuid.equals(handle.ownerUuid())) {
                owned.add(handle);
            }
        }
        int removed = 0;
        for (final SyntheticPlayerHandle handle : owned) {
            if (cleanupHandle(handle)) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * Despawns all active synthetic players during server shutdown ({@code S-002}).
     */
    public int shutdownAll() {
        final List<SyntheticPlayerHandle> snapshot = new ArrayList<>(this.activeByUuid.values());
        int removed = 0;
        for (final SyntheticPlayerHandle handle : snapshot) {
            if (cleanupHandle(handle)) {
                removed++;
            }
        }
        this.ownerCounts.clear();
        return removed;
    }

    private boolean cleanupHandle(final SyntheticPlayerHandle handle) {
        if (!handle.markDespawned()) {
            return false;
        }
        final SyntheticPlayerController detachedController = handle.swapController(null);
        if (detachedController != null) {
            safeDetachController(detachedController, handle);
        }
        synchronized (this) {
            this.activeByUuid.remove(handle.uuid(), handle);
            this.activeNameToUuid.remove(handle.name().toLowerCase(java.util.Locale.ROOT), handle.uuid());
            final AtomicInteger counter = this.ownerCounts.get(handle.ownerUuid());
            if (counter != null && counter.decrementAndGet() <= 0) {
                this.ownerCounts.remove(handle.ownerUuid(), counter);
            }
        }
        final LifecycleBridge bridge = this.lifecycleBridge;
        if (bridge != null) {
            final SyntheticPlayerHandle.PositionSnapshot pos = handle.positionSnapshot();
            try {
                this.regionDispatcher.executeOnRegion(
                    pos.worldName(),
                    (int) Math.floor(pos.x()) >> 4,
                    (int) Math.floor(pos.z()) >> 4,
                    () -> {
                        try {
                            bridge.onControllerChanged(handle, null);
                            bridge.onDetach(handle);
                        } catch (final Throwable t) {
                            LOGGER.warn("Error detaching synthetic player '{}' on region thread", handle.name(), t);
                        }
                    }
                );
            } catch (final Throwable t) {
                LOGGER.warn("Error scheduling detach for synthetic player '{}'", handle.name(), t);
            }
        }
        return true;
    }

    private static void safeDetachController(
        final SyntheticPlayerController controller,
        final SyntheticPlayerHandle handle
    ) {
        try {
            controller.onDetach(handle);
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("[GoldLeaf-Bot S-004] Error in controller onDetach for '{}'", handle.name(), t);
        }
    }
}
