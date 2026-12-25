package io.papermc.paper.spi;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate Engine-Managed Locality dispatch SPI ({@code goldleaf-ADR-044}
 * {@code COMPAT-01}, {@code COMPAT-03}, {@code COMPAT-09}).
 *
 * <p>Decouples internal tick-engine region ownership from Bukkit API ergonomics: same-region calls
 * execute inline ({@code ~0 ns}), while off-region cold branches route pure reads (Class 1) to the
 * lock-free status plane and fire-and-forget {@code void}/packet/command mutations (Class 3) to
 * sub-tick immediate inboxes or remote shard peers without blocking tick threads ({@code S-005}).</p>
 *
 * <p>Developer QA strict mode ({@code -Dgoldleaf.locality.strict=true}) restores stock Folia
 * {@code TickThread} exceptions and records audit telemetry.</p>
 */
public final class PaperCompatLocalitySpi {

    public static final String STRICT_LOCALITY_PROPERTY = "goldleaf.locality.strict";
    public static final String STRICT_COMPAT_PROPERTY = "goldleaf.compat.strict";

    public enum LocalityClass {
        CLASS_1_PURE_READ,
        CLASS_2_SAME_REGION_FAST_PATH,
        CLASS_3_AUTO_ROUTED_VOID,
        CLASS_4_TRANSACTIONAL_OR_NMS
    }

    public enum DispatchOutcome {
        EXECUTED_INLINE,
        ROUTED_LOCAL_SUB_TICK,
        FORWARDED_REMOTE_SHARD,
        DROPPED_RETIRED_OR_UNLOADING,
        REJECTED_STRICT_MODE,
        REJECTED_REPLICA_MUTATION,
        REJECTED_REMOTE_TIER4_BLOCKING,
        REJECTED_CLASS4_OWNERSHIP
    }

    public enum TaskAffinityLane {
        ENTITY,
        REGION,
        GLOBAL
    }

    public record TaskAffinity(TaskAffinityLane lane, @Nullable Object target) {
        public static final TaskAffinity GLOBAL_DEFAULT = new TaskAffinity(TaskAffinityLane.GLOBAL, null);

        public TaskAffinity {
            Objects.requireNonNull(lane, "lane");
        }
    }

    public interface Provider {
        default boolean isLocalityEnabled() {
            return !isStrictLocalityMode();
        }

        default DispatchOutcome dispatchPlayerMessage(
            final UUID targetPlayerId,
            final String plainOrSerializedMessage,
            final boolean isJsonComponent
        ) {
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }

        default DispatchOutcome dispatchPlayerGamemode(final UUID targetPlayerId, final int gameModeId) {
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }

        default DispatchOutcome dispatchPlayerHealth(final UUID targetPlayerId, final double health) {
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }

        default DispatchOutcome dispatchPlayerExp(final UUID targetPlayerId, final int amount) {
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }

        default DispatchOutcome dispatchPlayerKick(final UUID targetPlayerId, final String reason) {
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }

        default DispatchOutcome dispatchSingleBlockSet(
            final String worldName,
            final int blockX,
            final int blockY,
            final int blockZ,
            final String blockDataString,
            final boolean applyPhysics
        ) {
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }

        default DispatchOutcome dispatchEntityCommand(
            final @Nullable UUID senderEntityId,
            final @Nullable String worldName,
            final int blockX,
            final int blockY,
            final int blockZ,
            final String commandLine
        ) {
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }

        default boolean isResidentReplica(final UUID playerId) {
            return false;
        }

        default @Nullable String resolveRemoteAuthoritativeShard(final UUID playerId) {
            return null;
        }

        default CompletableFuture<Boolean> dispatchAsyncTaskOnAffinity(
            final Object plugin,
            final Runnable task,
            final long delayTicks,
            final long periodTicks
        ) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }

        default @Nullable TaskAffinity resolveTaskAffinity(final @Nullable Object taskTarget) {
            return TaskAffinity.GLOBAL_DEFAULT;
        }

        default void recordImplicitRead(final String apiName, final @Nullable String callerClass) {
        }

        default void recordAutoRoutedMutation(final String apiName, final @Nullable String callerClass) {
        }
    }

    public interface CrossRegionBlockPipe {
        @Nullable Object enqueueBlockEdit(
            Object serverLevel,
            int x,
            int y,
            int z,
            Object blockState,
            int flags
        );

        @Nullable Object readBlockState(Object serverLevel, int x, int y, int z);

        @Nullable Object getOrCreateDeferredChunk(Object serverLevel, int chunkX, int chunkZ);

        boolean hasActiveBatch(Object serverLevel, int chunkX, int chunkZ);

        void onChunkBlockChangedOffRegion(Object serverLevel, int x, int y, int z);

        void flushAllForShutdown();
    }

    private static volatile @Nullable Provider provider;
    private static volatile @Nullable CrossRegionBlockPipe crossRegionBlockPipe;

    private PaperCompatLocalitySpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static void registerCrossRegionBlockPipe(final @Nullable CrossRegionBlockPipe pipe) {
        crossRegionBlockPipe = pipe;
    }

    public static @Nullable CrossRegionBlockPipe getCrossRegionBlockPipe() {
        return crossRegionBlockPipe;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
        crossRegionBlockPipe = null;
    }

    public static boolean isStrictLocalityMode() {
        return Boolean.getBoolean(STRICT_LOCALITY_PROPERTY);
    }

    public static boolean isStrictCompatMode() {
        return Boolean.getBoolean(STRICT_COMPAT_PROPERTY);
    }

    public static boolean isEngineManagedLocalityActive() {
        if (isStrictLocalityMode()) {
            return false;
        }
        final Provider p = provider;
        return p != null && p.isLocalityEnabled();
    }

    public static boolean isResidentReplica(final UUID playerId) {
        final Provider p = provider;
        return p != null && playerId != null && p.isResidentReplica(playerId);
    }

    public static @Nullable String resolveRemoteAuthoritativeShard(final UUID playerId) {
        final Provider p = provider;
        return (p != null && playerId != null) ? p.resolveRemoteAuthoritativeShard(playerId) : null;
    }

    public static DispatchOutcome dispatchPlayerMessage(
        final UUID targetPlayerId,
        final String message,
        final boolean isJsonComponent
    ) {
        Objects.requireNonNull(targetPlayerId, "targetPlayerId");
        Objects.requireNonNull(message, "message");
        if (isStrictLocalityMode()) {
            recordImplicitMutationAudit("Player#sendMessage");
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }
        final Provider p = provider;
        return p != null
            ? p.dispatchPlayerMessage(targetPlayerId, message, isJsonComponent)
            : DispatchOutcome.REJECTED_STRICT_MODE;
    }

    public static DispatchOutcome dispatchPlayerGamemode(final UUID targetPlayerId, final int gameModeId) {
        Objects.requireNonNull(targetPlayerId, "targetPlayerId");
        if (isStrictLocalityMode()) {
            recordImplicitMutationAudit("Player#setGameMode");
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }
        final Provider p = provider;
        return p != null
            ? p.dispatchPlayerGamemode(targetPlayerId, gameModeId)
            : DispatchOutcome.REJECTED_STRICT_MODE;
    }

    public static DispatchOutcome dispatchPlayerHealth(final UUID targetPlayerId, final double health) {
        Objects.requireNonNull(targetPlayerId, "targetPlayerId");
        if (isStrictLocalityMode()) {
            recordImplicitMutationAudit("LivingEntity#setHealth");
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }
        final Provider p = provider;
        return p != null
            ? p.dispatchPlayerHealth(targetPlayerId, health)
            : DispatchOutcome.REJECTED_STRICT_MODE;
    }

    public static DispatchOutcome dispatchPlayerExp(final UUID targetPlayerId, final int amount) {
        Objects.requireNonNull(targetPlayerId, "targetPlayerId");
        if (isStrictLocalityMode()) {
            recordImplicitMutationAudit("Player#giveExp");
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }
        final Provider p = provider;
        return p != null
            ? p.dispatchPlayerExp(targetPlayerId, amount)
            : DispatchOutcome.REJECTED_STRICT_MODE;
    }

    public static DispatchOutcome dispatchPlayerKick(final UUID targetPlayerId, final String reason) {
        Objects.requireNonNull(targetPlayerId, "targetPlayerId");
        Objects.requireNonNull(reason, "reason");
        if (isStrictLocalityMode()) {
            recordImplicitMutationAudit("Player#kick");
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }
        final Provider p = provider;
        return p != null
            ? p.dispatchPlayerKick(targetPlayerId, reason)
            : DispatchOutcome.REJECTED_STRICT_MODE;
    }

    public static DispatchOutcome dispatchSingleBlockSet(
        final String worldName,
        final int blockX,
        final int blockY,
        final int blockZ,
        final String blockDataString,
        final boolean applyPhysics
    ) {
        Objects.requireNonNull(worldName, "worldName");
        Objects.requireNonNull(blockDataString, "blockDataString");
        if (isStrictLocalityMode()) {
            recordImplicitMutationAudit("Block#setType");
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }
        final Provider p = provider;
        return p != null
            ? p.dispatchSingleBlockSet(worldName, blockX, blockY, blockZ, blockDataString, applyPhysics)
            : DispatchOutcome.REJECTED_STRICT_MODE;
    }

    public static DispatchOutcome dispatchEntityCommand(
        final @Nullable UUID senderEntityId,
        final @Nullable String worldName,
        final int blockX,
        final int blockY,
        final int blockZ,
        final String commandLine
    ) {
        Objects.requireNonNull(commandLine, "commandLine");
        if (isStrictLocalityMode()) {
            recordImplicitMutationAudit("Server#dispatchCommand");
            return DispatchOutcome.REJECTED_STRICT_MODE;
        }
        final Provider p = provider;
        return p != null
            ? p.dispatchEntityCommand(senderEntityId, worldName, blockX, blockY, blockZ, commandLine)
            : DispatchOutcome.REJECTED_STRICT_MODE;
    }

    public static TaskAffinity resolveTaskAffinity(final @Nullable Object taskTarget) {
        if (taskTarget == null || isStrictLocalityMode()) {
            return TaskAffinity.GLOBAL_DEFAULT;
        }
        final Provider p = provider;
        if (p == null || !p.isLocalityEnabled()) {
            return TaskAffinity.GLOBAL_DEFAULT;
        }
        final TaskAffinity resolved = p.resolveTaskAffinity(taskTarget);
        return resolved != null ? resolved : TaskAffinity.GLOBAL_DEFAULT;
    }

    public static void recordImplicitReadAudit(final String apiName) {
        final Provider p = provider;
        if (p != null) {
            p.recordImplicitRead(apiName, null);
        }
    }

    public static void recordImplicitMutationAudit(final String apiName) {
        final Provider p = provider;
        if (p != null) {
            p.recordAutoRoutedMutation(apiName, null);
        }
    }

    public static @Nullable Object enqueueCrossRegionBlockEdit(
        final Object serverLevel,
        final int x,
        final int y,
        final int z,
        final Object blockState,
        final int flags
    ) {
        if (!isEngineManagedLocalityActive()) {
            return null;
        }
        final CrossRegionBlockPipe pipe = crossRegionBlockPipe;
        if (pipe == null) {
            return null;
        }
        return pipe.enqueueBlockEdit(serverLevel, x, y, z, blockState, flags);
    }

    public static @Nullable Object readCrossRegionBlockState(
        final Object serverLevel,
        final int x,
        final int y,
        final int z
    ) {
        if (!isEngineManagedLocalityActive()) {
            return null;
        }
        final CrossRegionBlockPipe pipe = crossRegionBlockPipe;
        if (pipe == null) {
            return null;
        }
        return pipe.readBlockState(serverLevel, x, y, z);
    }

    public static @Nullable Object getOrCreateDeferredChunk(
        final Object serverLevel,
        final int chunkX,
        final int chunkZ
    ) {
        if (!isEngineManagedLocalityActive()) {
            return null;
        }
        final CrossRegionBlockPipe pipe = crossRegionBlockPipe;
        if (pipe == null) {
            return null;
        }
        return pipe.getOrCreateDeferredChunk(serverLevel, chunkX, chunkZ);
    }

    public static boolean hasActiveCrossRegionBatch(
        final Object serverLevel,
        final int chunkX,
        final int chunkZ
    ) {
        final CrossRegionBlockPipe pipe = crossRegionBlockPipe;
        return pipe != null && pipe.hasActiveBatch(serverLevel, chunkX, chunkZ);
    }

    public static void onCrossRegionBlockChanged(
        final Object serverLevel,
        final int x,
        final int y,
        final int z
    ) {
        if (!isEngineManagedLocalityActive()) {
            return;
        }
        final CrossRegionBlockPipe pipe = crossRegionBlockPipe;
        if (pipe != null) {
            pipe.onChunkBlockChangedOffRegion(serverLevel, x, y, z);
        }
    }

    public static void flushCrossRegionBlockPipeForShutdown() {
        final CrossRegionBlockPipe pipe = crossRegionBlockPipe;
        if (pipe != null) {
            pipe.flushAllForShutdown();
        }
    }
}
