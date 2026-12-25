package io.papermc.paper.history;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * Public plugin-facing service for GoldLeaf's native 4D spatiotemporal snapshots
 * ({@code goldleaf-ADR-054}) and zero-Zstd Causal Action DAG attributed audit engine
 * ({@code goldleaf-ADR-055}).
 *
 * <p>Scanning, protection, anti-grief, and restoration plugins (including CoreProtect-style tools)
 * may discover this service via {@link #get()} to read block/container/actor
 * history off-tick ({@code S-005}), log custom plugin mutations directly into the per-region
 * primitive audit ring without an SQL database or {@code InventoryMoveItemEvent}, and dispatch
 * conflict-aware selective rollbacks or point-in-time rewinds.</p>
 *
 * <p>When both {@code history.snapshots.enabled} and {@code history.actions.enabled} are
 * {@code false}, mutation hooks execute a single volatile check ({@code ~0 ns}, zero allocation).</p>
 */
public interface WorldHistoryService {

    /**
     * Bitmask flag requesting Layer 0 voxel block-state reads in a {@link TemporalWorldView}.
     */
    int LAYER_VOXEL = 1 << 0;

    /**
     * Bitmask flag requesting Layer 1 block-entity / container NBT reads in a {@link TemporalWorldView}.
     */
    int LAYER_BLOCK_ENTITY = 1 << 1;

    /**
     * Bitmask flag requesting Layer 2 entity NBT reads in a {@link TemporalWorldView}.
     */
    int LAYER_ENTITY = 1 << 2;

    /**
     * Bitmask flag requesting Layer 3 playerdata NBT reads in a {@link TemporalWorldView}.
     */
    int LAYER_PLAYERDATA = 1 << 3;

    /**
     * Bitmask requesting all historical layers ({@link #LAYER_VOXEL} through {@link #LAYER_PLAYERDATA}).
     */
    int LAYER_ALL = LAYER_VOXEL | LAYER_BLOCK_ENTITY | LAYER_ENTITY | LAYER_PLAYERDATA;

    /**
     * Canonical action categories recorded by the causal action audit plane.
     */
    enum ActionType {
        /**
         * Block broken or removed (player break, explosion, decay).
         */
        BLOCK_BREAK(0),
        /**
         * Block placed by an actor.
         */
        BLOCK_PLACE(1),
        /**
         * Block state changed or bulk-edited.
         */
        BLOCK_CHANGE(2),
        /**
         * Item(s) added to a container.
         */
        CONTAINER_ADD(3),
        /**
         * Item(s) removed from a container.
         */
        CONTAINER_REMOVE(4),
        /**
         * Sign text edited.
         */
        SIGN_EDIT(5),
        /**
         * Player chat message recorded.
         */
        CHAT(6),
        /**
         * Command execution recorded.
         */
        COMMAND(7),
        /**
         * Living entity killed by a player or synthetic source ({@code AUDIT-04}).
         */
        ENTITY_KILL(8),
        /**
         * Hanging entity (item frame, painting, armor stand) placed ({@code AUDIT-04}).
         */
        HANGING_PLACE(9),
        /**
         * Hanging entity (item frame, painting, armor stand) broken ({@code AUDIT-04}).
         */
        HANGING_BREAK(10);

        private final int code;

        ActionType(final int code) {
            this.code = code;
        }

        /**
         * Returns the canonical integer wire code for this action type.
         *
         * @return canonical action code ({@code 0..10})
         */
        public int code() {
            return this.code;
        }

        /**
         * Resolves an {@link ActionType} from its canonical integer code.
         *
         * @param code canonical action code
         * @return matching {@link ActionType}, defaulting to {@link #BLOCK_CHANGE} for unknown codes
         */
        public static ActionType fromCode(final int code) {
            for (final ActionType type : values()) {
                if (type.code == code) {
                    return type;
                }
            }
            return BLOCK_CHANGE;
        }
    }

    /**
     * Immutable attributed action record returned by off-tick inspection and lookup queries.
     *
     * @param worldId        canonical world identifier (e.g. {@code "minecraft:overworld"})
     * @param tick           server game tick when the action occurred
     * @param x              world block X coordinate
     * @param y              world block Y coordinate
     * @param z              world block Z coordinate
     * @param actorId        numeric actor identifier within the archive
     * @param actorName      resolved actor display name (player name or synthetic source such as {@code "#tnt"})
     * @param actionType     canonical action category
     * @param oldStateSpec   canonical block-state, item, or entity-type spec prior to mutation (empty string if unused)
     * @param newStateSpec   canonical block-state, item, or entity-type spec after mutation (empty string if unused)
     * @param amount         item count delta for container actions, or {@code 0}
     * @param rootCauseId    shared causal root identifier grouping burst mutations (e.g. explosion or bulk fill), or {@code 0}
     * @param metadata       optional UTF-8 metadata payload (chat message, redacted command line, sign text), empty string when absent
     */
    record ActionRecord(
        String worldId,
        long tick,
        int x,
        int y,
        int z,
        int actorId,
        String actorName,
        ActionType actionType,
        String oldStateSpec,
        String newStateSpec,
        int amount,
        long rootCauseId,
        String metadata
    ) {
        /**
         * Validates non-null record components.
         *
         * @param worldId      canonical world identifier
         * @param tick         server game tick
         * @param x            block X
         * @param y            block Y
         * @param z            block Z
         * @param actorId      numeric actor ID
         * @param actorName    resolved actor display name
         * @param actionType   canonical action category
         * @param oldStateSpec prior state spec
         * @param newStateSpec updated state spec
         * @param amount       item count delta
         * @param rootCauseId  causal root identifier
         * @param metadata     optional UTF-8 text metadata (empty string when absent)
         */
        public ActionRecord {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(actorName, "actorName");
            Objects.requireNonNull(actionType, "actionType");
            Objects.requireNonNull(oldStateSpec, "oldStateSpec");
            Objects.requireNonNull(newStateSpec, "newStateSpec");
            metadata = metadata != null ? metadata : "";
        }

        /**
         * Backward-compatible 12-argument constructor defaulting {@code metadata} to {@code ""}.
         *
         * @param worldId      canonical world identifier
         * @param tick         server game tick
         * @param x            block X
         * @param y            block Y
         * @param z            block Z
         * @param actorId      numeric actor ID
         * @param actorName    resolved actor display name
         * @param actionType   canonical action category
         * @param oldStateSpec prior state spec
         * @param newStateSpec updated state spec
         * @param amount       item count delta
         * @param rootCauseId  causal root identifier
         */
        public ActionRecord(
            final String worldId,
            final long tick,
            final int x,
            final int y,
            final int z,
            final int actorId,
            final String actorName,
            final ActionType actionType,
            final String oldStateSpec,
            final String newStateSpec,
            final int amount,
            final long rootCauseId
        ) {
            this(
                worldId,
                tick,
                x,
                y,
                z,
                actorId,
                actorName,
                actionType,
                oldStateSpec,
                newStateSpec,
                amount,
                rootCauseId,
                ""
            );
        }
    }

    /**
     * Summary metadata for a retained 4D point-in-time snapshot epoch.
     *
     * @param epochId        monotonic epoch identifier
     * @param tier           retention tier ({@code "HOT"}, {@code "WARM"}, {@code "COLD"}, or {@code "UNDO"})
     * @param wallTimeMillis UTC commit timestamp in epoch milliseconds
     * @param entryCount     number of indexed chunk/layer entries in this epoch
     */
    record SnapshotInfo(
        long epochId,
        String tier,
        long wallTimeMillis,
        int entryCount
    ) {
        /**
         * Validates non-null tier.
         *
         * @param epochId        epoch identifier
         * @param tier           retention tier label
         * @param wallTimeMillis commit timestamp in epoch milliseconds
         * @param entryCount     indexed entry count
         */
        public SnapshotInfo {
            Objects.requireNonNull(tier, "tier");
        }
    }

    /**
     * Structured outcome of an asynchronous selective rollback, causal undo, surgical rewind, or undo operation.
     *
     * @param statusCode             wire status code ({@code 0x00} on success)
     * @param undoId                 auto-committed pre-operation undo checkpoint UUID, or {@code null} if not created
     * @param appliedBlocks          total blocks mutated across local and remote partitions
     * @param skippedConflictBlocks  blocks preserved due to later-actor edits under {@code preserve-newer}
     * @param skippedClaimBlocks     blocks denied by protection claim verification ({@code S-003})
     * @param quarantinedContainers  containers quarantined under container anti-dupe policy
     * @param message                human-readable outcome diagnostic
     */
    record RestoreOutcome(
        int statusCode,
        @Nullable UUID undoId,
        int appliedBlocks,
        int skippedConflictBlocks,
        int skippedClaimBlocks,
        int quarantinedContainers,
        String message
    ) {
        /**
         * Validates non-null diagnostic message.
         *
         * @param statusCode            status code
         * @param undoId                undo checkpoint UUID
         * @param appliedBlocks         blocks applied
         * @param skippedConflictBlocks blocks skipped due to conflict
         * @param skippedClaimBlocks    blocks skipped due to claims
         * @param quarantinedContainers containers quarantined
         * @param message               diagnostic message
         */
        public RestoreOutcome {
            Objects.requireNonNull(message, "message");
        }

        /**
         * Returns {@code true} if the operation completed with {@code statusCode == 0}.
         *
         * @return {@code true} on success
         */
        public boolean isSuccess() {
            return this.statusCode == 0;
        }
    }

    /**
     * Combined operational status snapshot for both the 4D snapshot plane and the causal action audit plane.
     *
     * @param snapshotsEnabled  whether 4D PITR snapshots are active
     * @param actionsEnabled    whether causal action audit is active
     * @param linkedToSnapshots whether action encoding uses ADR-054 snapshot state elision
     * @param coreProtectCompat whether the opt-in {@code CoreProtectAPI} compatibility view is enabled
     * @param snapshotMode      snapshot hosting mode ({@code "standalone"}, {@code "storage-daemon"}, or {@code "disabled"})
     * @param actionMode        action hosting mode ({@code "standalone"}, {@code "storage-daemon"}, or {@code "disabled"})
     * @param snapshotEpochs    retained snapshot epoch count
     * @param actionSegments    retained action segment count
     * @param ringDropsTotal    cumulative tick-thread ring overflow drops across all regions
     */
    record ServiceStatus(
        boolean snapshotsEnabled,
        boolean actionsEnabled,
        boolean linkedToSnapshots,
        boolean coreProtectCompat,
        String snapshotMode,
        String actionMode,
        int snapshotEpochs,
        int actionSegments,
        long ringDropsTotal
    ) {
        /**
         * Validates non-null mode labels.
         *
         * @param snapshotsEnabled  snapshots active flag
         * @param actionsEnabled    actions active flag
         * @param linkedToSnapshots state-elision link flag
         * @param coreProtectCompat CoreProtectAPI compat flag
         * @param snapshotMode      snapshot mode label
         * @param actionMode        action mode label
         * @param snapshotEpochs    epoch count
         * @param actionSegments    segment count
         * @param ringDropsTotal    total ring drops
         */
        public ServiceStatus {
            Objects.requireNonNull(snapshotMode, "snapshotMode");
            Objects.requireNonNull(actionMode, "actionMode");
        }
    }

    /**
     * Opt-in {@code CoreProtectAPI}-compatible view backed directly by GoldLeaf's {@code LCAU-1.0}
     * action engine (zero SQLite/MySQL dependency; {@code goldleaf-ADR-055} {@code AUDIT-08}).
     *
     * <p>Covers standard Java logging, block/radius lookup, and existence checks using canonical
     * Bukkit/Minecraft block-state strings (e.g. {@code "minecraft:stone"}). Raw SQL queries
     * against legacy {@code co_*} tables are outside scope.</p>
     */
    interface CoreProtectCompatView {

        /**
         * Returns the emulated {@code CoreProtectAPI} compatibility version ({@code 10}).
         *
         * @return API compatibility version integer
         */
        int apiVersion();

        /**
         * Returns whether this compatibility view is enabled and backed by an active audit engine.
         *
         * @return {@code true} if active
         */
        boolean isEnabled();

        /**
         * Alias matching {@code CoreProtectAPI#testAPI()}.
         *
         * @return {@code true} if active
         */
        boolean testApi();

        /**
         * Logs a block placement into the owning region's zero-alloc primitive ring.
         *
         * @param actorName     actor name (player name or {@code "#source"})
         * @param worldName     Bukkit world name or canonical dimension identifier
         * @param x             block X
         * @param y             block Y
         * @param z             block Z
         * @param oldStateSpec  prior block-state spec (or {@code null} for {@code minecraft:air})
         * @param newStateSpec  placed block-state spec
         * @return {@code true} if accepted into the audit ring
         */
        boolean logPlacement(
            String actorName,
            String worldName,
            int x,
            int y,
            int z,
            @Nullable String oldStateSpec,
            String newStateSpec
        );

        /**
         * Logs a block removal into the owning region's zero-alloc primitive ring.
         *
         * @param actorName     actor name
         * @param worldName     Bukkit world name or canonical dimension identifier
         * @param x             block X
         * @param y             block Y
         * @param z             block Z
         * @param oldStateSpec  removed block-state spec
         * @param newStateSpec  replacement block-state spec (or {@code null} for {@code minecraft:air})
         * @return {@code true} if accepted into the audit ring
         */
        boolean logRemoval(
            String actorName,
            String worldName,
            int x,
            int y,
            int z,
            String oldStateSpec,
            @Nullable String newStateSpec
        );

        /**
         * Logs a container item transaction without requiring {@code InventoryMoveItemEvent}.
         *
         * @param actorName   actor name
         * @param worldName   Bukkit world name or canonical dimension identifier
         * @param x           container block X
         * @param y           container block Y
         * @param z           container block Z
         * @param itemSpec    canonical item identifier (e.g. {@code "minecraft:diamond"})
         * @param signedDelta positive for add, negative for remove
         * @return {@code true} if accepted into the audit ring
         */
        boolean logContainerTransaction(
            String actorName,
            String worldName,
            int x,
            int y,
            int z,
            String itemSpec,
            int signedDelta
        );

        /**
         * Queries block history at {@code (worldName, x, y, z)} off-tick and returns rows in
         * {@code CoreProtectAPI} string-array format
         * ({@code [tick, actor, x, y, z, newSpec, oldSpec, action, worldId, rootCauseId]}, where
         * for container actions {@code newSpec} holds the item delta amount and {@code oldSpec}
         * holds the decoded item spec).
         *
         * @param worldName Bukkit world name or canonical dimension identifier
         * @param x         block X
         * @param y         block Y
         * @param z         block Z
         * @param minTick   inclusive minimum game tick
         * @param maxTick   inclusive maximum game tick
         * @return future completing off-tick with matching compatibility rows
         */
        CompletableFuture<List<String[]>> blockLookupAsync(
            String worldName,
            int x,
            int y,
            int z,
            long minTick,
            long maxTick
        );

        /**
         * Queries radius history around {@code (cx, cy, cz)} off-tick with an optional actor filter.
         *
         * @param worldName Bukkit world name or canonical dimension identifier
         * @param cx        center X
         * @param cy        center Y
         * @param cz        center Z
         * @param radius    radius in blocks
         * @param actorName optional actor filter, or {@code null} for all actors
         * @param minTick   inclusive minimum game tick
         * @param maxTick   inclusive maximum game tick
         * @return future completing off-tick with matching compatibility rows
         */
        CompletableFuture<List<String[]>> performLookupAsync(
            String worldName,
            int cx,
            int cy,
            int cz,
            int radius,
            @Nullable String actorName,
            long minTick,
            long maxTick
        );

        /**
         * Checks off-tick whether {@code actorName} placed a block at {@code (worldName, x, y, z)}.
         *
         * @param actorName actor name
         * @param worldName Bukkit world name or canonical dimension identifier
         * @param x         block X
         * @param y         block Y
         * @param z         block Z
         * @param minTick   inclusive minimum game tick
         * @param maxTick   inclusive maximum game tick
         * @return future completing off-tick with {@code true} if a matching placement exists
         */
        CompletableFuture<Boolean> hasPlacedAsync(
            String actorName,
            String worldName,
            int x,
            int y,
            int z,
            long minTick,
            long maxTick
        );

        /**
         * Checks off-tick whether {@code actorName} removed a block at {@code (worldName, x, y, z)}.
         *
         * @param actorName actor name
         * @param worldName Bukkit world name or canonical dimension identifier
         * @param x         block X
         * @param y         block Y
         * @param z         block Z
         * @param minTick   inclusive minimum game tick
         * @param maxTick   inclusive maximum game tick
         * @return future completing off-tick with {@code true} if a matching removal exists
         */
        CompletableFuture<Boolean> hasRemovedAsync(
            String actorName,
            String worldName,
            int x,
            int y,
            int z,
            long minTick,
            long maxTick
        );
    }

    /**
     * Returns whether 4D PITR snapshots ({@code history.snapshots.enabled}) are currently active.
     *
     * @return {@code true} if snapshots are active
     */
    boolean isSnapshotsEnabled();

    /**
     * Returns whether causal action audit ({@code history.actions.enabled}) is currently active.
     *
     * @return {@code true} if action audit is active
     */
    boolean isActionsEnabled();

    /**
     * Returns whether the opt-in {@code CoreProtectAPI} compatibility bridge is active.
     *
     * @return {@code true} if enabled and action audit is active
     */
    boolean isCoreProtectCompatEnabled();

    /**
     * Returns the {@link CoreProtectCompatView} adapter backed by this service.
     *
     * @return compatibility view (methods return {@code false}/empty when disabled)
     */
    CoreProtectCompatView coreProtectCompat();

    /**
     * Returns the current combined operational status for snapshots and action history.
     *
     * @return current {@link ServiceStatus}
     */
    ServiceStatus status();

    /**
     * Allocates a monotonic causal root identifier to link related mutations (for example a
     * schematic paste, explosion, or bulk edit) for single-command {@code cause:<id>} undo.
     *
     * @return positive monotonic causal root ID
     */
    long allocateRootCauseId();

    /**
     * Records a block placement directly into the owning region's primitive audit ring.
     *
     * @param worldName    Bukkit world name or canonical dimension identifier
     * @param actorUuid    optional actor UUID, or {@code null} for synthetic actors
     * @param actorName    actor display name
     * @param x            block X
     * @param y            block Y
     * @param z            block Z
     * @param oldStateSpec prior block-state spec (or {@code null} for air)
     * @param newStateSpec placed block-state spec
     * @param rootCauseId  causal root ID from {@link #allocateRootCauseId()}, or {@code 0}
     * @return {@code true} if accepted into the audit ring
     */
    boolean recordBlockPlace(
        String worldName,
        @Nullable UUID actorUuid,
        String actorName,
        int x,
        int y,
        int z,
        @Nullable String oldStateSpec,
        String newStateSpec,
        long rootCauseId
    );

    /**
     * Records a block break directly into the owning region's primitive audit ring.
     *
     * @param worldName    Bukkit world name or canonical dimension identifier
     * @param actorUuid    optional actor UUID, or {@code null} for synthetic actors
     * @param actorName    actor display name
     * @param x            block X
     * @param y            block Y
     * @param z            block Z
     * @param oldStateSpec broken block-state spec
     * @param newStateSpec replacement block-state spec (or {@code null} for air)
     * @param rootCauseId  causal root ID from {@link #allocateRootCauseId()}, or {@code 0}
     * @return {@code true} if accepted into the audit ring
     */
    boolean recordBlockBreak(
        String worldName,
        @Nullable UUID actorUuid,
        String actorName,
        int x,
        int y,
        int z,
        String oldStateSpec,
        @Nullable String newStateSpec,
        long rootCauseId
    );

    /**
     * Records a container add/remove transaction directly into the primitive audit ring.
     *
     * @param worldName   Bukkit world name or canonical dimension identifier
     * @param actorUuid   optional actor UUID, or {@code null} for synthetic actors (e.g. {@code "#hopper"})
     * @param actorName   actor display name
     * @param x           container block X
     * @param y           container block Y
     * @param z           container block Z
     * @param itemSpec    canonical item identifier
     * @param signedDelta positive for item add, negative for item remove
     * @param rootCauseId causal root ID, or {@code 0}
     * @return {@code true} if accepted into the audit ring
     */
    boolean recordContainerTransaction(
        String worldName,
        @Nullable UUID actorUuid,
        String actorName,
        int x,
        int y,
        int z,
        String itemSpec,
        int signedDelta,
        long rootCauseId
    );

    /**
     * Records a sign text edit with UTF-8 sign text metadata into the owning region's audit ring.
     *
     * @param worldName          Bukkit world name or canonical dimension identifier
     * @param actorUuid          optional actor UUID, or {@code null} for synthetic actors
     * @param actorName          actor display name
     * @param x                  sign block X
     * @param y                  sign block Y
     * @param z                  sign block Z
     * @param signBlockStateSpec canonical sign block-state spec
     * @param signText           UTF-8 sign text payload
     * @param rootCauseId        causal root ID, or {@code 0}
     * @return {@code true} if accepted into the audit ring
     */
    default boolean recordSignEdit(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String signBlockStateSpec,
        final String signText,
        final long rootCauseId
    ) {
        return false;
    }

    /**
     * Records a player chat message with UTF-8 payload into the owning region's audit ring.
     *
     * @param worldName Bukkit world name or canonical dimension identifier
     * @param actorUuid optional actor UUID
     * @param actorName actor display name
     * @param x         actor block X
     * @param y         actor block Y
     * @param z         actor block Z
     * @param message   UTF-8 chat text
     * @return {@code true} if accepted into the audit ring
     */
    default boolean recordChat(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String message
    ) {
        return false;
    }

    /**
     * Records an executed command line (subject to {@code history.actions.redact-commands} prefix
     * redaction prior to ring insertion) into the owning region's audit ring.
     *
     * @param worldName   Bukkit world name or canonical dimension identifier
     * @param actorUuid   optional actor UUID
     * @param actorName   actor display name
     * @param x           actor block X
     * @param y           actor block Y
     * @param z           actor block Z
     * @param commandLine UTF-8 command line
     * @return {@code true} if accepted into the audit ring
     */
    default boolean recordCommand(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String commandLine
    ) {
        return false;
    }

    /**
     * Records a living-entity kill event into the owning region's audit ring ({@code AUDIT-04}).
     *
     * @param worldName      Bukkit world name or canonical dimension identifier
     * @param actorUuid      optional killer UUID, or {@code null} for synthetic sources
     * @param actorName      killer display name
     * @param x              entity block X
     * @param y              entity block Y
     * @param z              entity block Z
     * @param entityTypeSpec canonical entity type identifier (e.g. {@code "minecraft:villager"})
     * @param rootCauseId    causal root ID, or {@code 0}
     * @return {@code true} if accepted into the audit ring
     */
    default boolean recordEntityKill(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String entityTypeSpec,
        final long rootCauseId
    ) {
        return false;
    }

    /**
     * Records a hanging-entity placement (item frame, painting, armor stand) into the audit ring
     * ({@code AUDIT-04}).
     *
     * @param worldName      Bukkit world name or canonical dimension identifier
     * @param actorUuid      optional actor UUID
     * @param actorName      actor display name
     * @param x              entity block X
     * @param y              entity block Y
     * @param z              entity block Z
     * @param entityTypeSpec canonical entity type identifier (e.g. {@code "minecraft:item_frame"})
     * @param rootCauseId    causal root ID, or {@code 0}
     * @return {@code true} if accepted into the audit ring
     */
    default boolean recordHangingPlace(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String entityTypeSpec,
        final long rootCauseId
    ) {
        return false;
    }

    /**
     * Records a hanging-entity removal/break (item frame, painting, armor stand) into the audit
     * ring ({@code AUDIT-04}).
     *
     * @param worldName      Bukkit world name or canonical dimension identifier
     * @param actorUuid      optional actor UUID
     * @param actorName      actor display name
     * @param x              entity block X
     * @param y              entity block Y
     * @param z              entity block Z
     * @param entityTypeSpec canonical entity type identifier (e.g. {@code "minecraft:painting"})
     * @param rootCauseId    causal root ID, or {@code 0}
     * @return {@code true} if accepted into the audit ring
     */
    default boolean recordHangingBreak(
        final String worldName,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int x,
        final int y,
        final int z,
        final String entityTypeSpec,
        final long rootCauseId
    ) {
        return false;
    }

    /**
     * Inspects attributed action history at a single block coordinate off-tick ({@code S-005}).
     *
     * @param worldName Bukkit world name or canonical dimension identifier
     * @param x         block X
     * @param y         block Y
     * @param z         block Z
     * @param minTick   inclusive minimum game tick
     * @param maxTick   inclusive maximum game tick
     * @return future completing off-tick with matching {@link ActionRecord} list
     */
    CompletableFuture<List<ActionRecord>> inspectBlockAsync(
        String worldName,
        int x,
        int y,
        int z,
        long minTick,
        long maxTick
    );

    /**
     * Queries attributed action history within a cubic radius off-tick ({@code S-005}).
     *
     * @param worldName Bukkit world name or canonical dimension identifier
     * @param cx        center X
     * @param cy        center Y
     * @param cz        center Z
     * @param radius    radius in blocks
     * @param actorName optional actor filter, or {@code null}
     * @param minTick   inclusive minimum game tick
     * @param maxTick   inclusive maximum game tick
     * @return future completing off-tick with matching {@link ActionRecord} list
     */
    CompletableFuture<List<ActionRecord>> lookupRadiusAsync(
        String worldName,
        int cx,
        int cy,
        int cz,
        int radius,
        @Nullable String actorName,
        long minTick,
        long maxTick
    );

    /**
     * Queries attributed action history for a specific actor across all regions off-tick ({@code S-005}).
     *
     * @param actorName actor display name
     * @param minTick   inclusive minimum game tick
     * @param maxTick   inclusive maximum game tick
     * @return future completing off-tick with matching {@link ActionRecord} list
     */
    CompletableFuture<List<ActionRecord>> lookupActorAsync(
        String actorName,
        long minTick,
        long maxTick
    );

    /**
     * Queries the most recent attributed action records in reverse chronological order within an
     * optional bounding box and actor filter off-tick ({@code O(k)} hot-tail read, {@code S-005}).
     *
     * @param worldName Bukkit world name or canonical dimension identifier
     * @param minX      inclusive minimum X
     * @param minY      inclusive minimum Y
     * @param minZ      inclusive minimum Z
     * @param maxX      inclusive maximum X
     * @param maxY      inclusive maximum Y
     * @param maxZ      inclusive maximum Z
     * @param actorName optional actor display-name filter, or {@code null}
     * @param minTick   inclusive minimum game tick
     * @param maxTick   inclusive maximum game tick
     * @param limit     maximum number of records to return (must be {@code >= 1})
     * @return future completing off-tick with up to {@code limit} recent {@link ActionRecord} entries
     */
    default CompletableFuture<List<ActionRecord>> lookupRecentAsync(
        final String worldName,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final @Nullable String actorName,
        final long minTick,
        final long maxTick,
        final int limit
    ) {
        return CompletableFuture.completedFuture(List.of());
    }

    /**
     * Lists retained 4D point-in-time snapshot epochs off-tick ({@code S-005}).
     *
     * @return future completing off-tick with retained {@link SnapshotInfo} entries
     */
    CompletableFuture<List<SnapshotInfo>> listSnapshotsAsync();

    /**
     * Flushes staged 4D snapshot data into an immediate committed epoch checkpoint off-tick ({@code S-005}).
     *
     * @return future completing off-tick with the committed epoch ID (or {@code -1L} if snapshots are inactive or empty)
     */
    CompletableFuture<Long> createCheckpointAsync();

    /**
     * Plans and executes a conflict-aware selective player rollback inside a bounding box off-tick
     * ({@code S-003}, {@code S-005}).
     *
     * @param worldName       Bukkit world name or canonical dimension identifier
     * @param targetActorName actor whose actions should be reverted
     * @param minX            minimum X (inclusive)
     * @param minY            minimum Y (inclusive)
     * @param minZ            minimum Z (inclusive)
     * @param maxX            maximum X (inclusive)
     * @param maxY            maximum Y (inclusive)
     * @param maxZ            maximum Z (inclusive)
     * @param minTick         inclusive minimum game tick
     * @param maxTick         inclusive maximum game tick
     * @param conflictPolicy  conflict policy ({@code "preserve-newer"} or {@code "overwrite-with-audit"})
     * @param containerPolicy container anti-dupe policy ({@code "quarantine-diff"}, {@code "skip-containers"}, {@code "paired-playerdata"}, or {@code "force-with-audit"})
     * @param requesterUuid   initiating operator/plugin UUID
     * @param requesterName   initiating operator/plugin name
     * @return future completing with {@link RestoreOutcome}
     */
    CompletableFuture<RestoreOutcome> rollbackPlayerAsync(
        String worldName,
        String targetActorName,
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        long minTick,
        long maxTick,
        String conflictPolicy,
        String containerPolicy,
        UUID requesterUuid,
        String requesterName
    );

    /**
     * Plans and executes a conflict-aware causal-root rollback ({@code cause:<rootCauseId>}) off-tick.
     *
     * @param worldName       Bukkit world name or canonical dimension identifier
     * @param rootCauseId     causal root identifier to undo
     * @param conflictPolicy  conflict policy ({@code "preserve-newer"} or {@code "overwrite-with-audit"})
     * @param containerPolicy container anti-dupe policy string
     * @param requesterUuid   initiating operator/plugin UUID
     * @param requesterName   initiating operator/plugin name
     * @return future completing with {@link RestoreOutcome}
     */
    CompletableFuture<RestoreOutcome> rollbackCauseAsync(
        String worldName,
        long rootCauseId,
        String conflictPolicy,
        String containerPolicy,
        UUID requesterUuid,
        String requesterName
    );

    /**
     * Plans and executes a surgical 4D point-in-time rewind of a bounding box to {@code targetEpochId}
     * off-tick ({@code goldleaf-ADR-054}).
     *
     * @param worldName       Bukkit world name or canonical dimension identifier
     * @param targetEpochId   target snapshot epoch ID from {@link #listSnapshotsAsync()}
     * @param minX            minimum X (inclusive)
     * @param minY            minimum Y (inclusive)
     * @param minZ            minimum Z (inclusive)
     * @param maxX            maximum X (inclusive)
     * @param maxY            maximum Y (inclusive)
     * @param maxZ            maximum Z (inclusive)
     * @param containerPolicy container anti-dupe policy string
     * @param requesterUuid   initiating operator/plugin UUID
     * @param requesterName   initiating operator/plugin name
     * @return future completing with {@link RestoreOutcome}
     */
    CompletableFuture<RestoreOutcome> rewindBoxAsync(
        String worldName,
        long targetEpochId,
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        String containerPolicy,
        UUID requesterUuid,
        String requesterName
    );

    /**
     * Reverses a prior {@link #rewindBoxAsync} or {@link #rollbackPlayerAsync} operation using its
     * auto-committed pre-operation undo checkpoint UUID.
     *
     * @param undoId        pre-operation undo checkpoint UUID
     * @param requesterUuid initiating operator/plugin UUID
     * @param requesterName initiating operator/plugin name
     * @return future completing with {@link RestoreOutcome}
     */
    CompletableFuture<RestoreOutcome> undoAsync(
        UUID undoId,
        UUID requesterUuid,
        String requesterName
    );

    /**
     * Coordinate system used to address a historical point in time across Folia's independent clocks.
     */
    enum CoordinateKind {
        /**
         * UTC wall-clock milliseconds since the Unix epoch.
         */
        WALL_TIME_MILLIS,
        /**
         * Explicit snapshot epoch identifier from {@link #listSnapshotsAsync()}.
         */
        EPOCH_ID,
        /**
         * Region/world server game tick.
         */
        SERVER_TICK
    }

    /**
     * Explicit temporal coordinate identifying a historical point in time.
     *
     * @param kind  coordinate system for {@code value}
     * @param value numeric timestamp, epoch ID, or server tick
     */
    record TemporalQuery(CoordinateKind kind, long value) {
        /**
         * Validates non-null coordinate kind.
         *
         * @param kind  coordinate system
         * @param value coordinate value
         */
        public TemporalQuery {
            Objects.requireNonNull(kind, "kind");
        }

        /**
         * Creates a query pinned to UTC wall-clock milliseconds (inclusive upper bound).
         *
         * @param wallTimeMillis UTC epoch milliseconds
         * @return temporal query
         */
        public static TemporalQuery atWallTimeMillis(final long wallTimeMillis) {
            return new TemporalQuery(CoordinateKind.WALL_TIME_MILLIS, wallTimeMillis);
        }

        /**
         * Creates a query pinned to an exact snapshot epoch ID.
         *
         * @param epochId snapshot epoch identifier
         * @return temporal query
         */
        public static TemporalQuery atEpochId(final long epochId) {
            return new TemporalQuery(CoordinateKind.EPOCH_ID, epochId);
        }

        /**
         * Creates a query pinned to a world/region server game tick.
         *
         * @param serverTick target game tick
         * @return temporal query
         */
        public static TemporalQuery atServerTick(final long serverTick) {
            return new TemporalQuery(CoordinateKind.SERVER_TICK, serverTick);
        }
    }

    /**
     * Fidelity grade reported with every temporal read result or {@link TemporalWorldView} ({@code S-004}).
     */
    enum ResolutionQuality {
        /**
         * Reconstructed at exact tick fidelity from live/RAM rings or snapshot plus sub-epoch action replay.
         */
        EXACT_TICK,
        /**
         * Resolved from the nearest committed 4D snapshot epoch at or before the target time without sub-epoch tick replay.
         */
        EPOCH_APPROXIMATED,
        /**
         * Resolved solely from in-RAM time-series rings or staged memory without touching cold disk archives.
         */
        RAM_RING_ONLY,
        /**
         * Target point in time could not be resolved (disabled, out of retention, or cold miss on a tick thread).
         */
        UNAVAILABLE
    }

    /**
     * Resolution policy requested when opening a scoped {@link TemporalWorldView}.
     */
    enum ResolutionPolicy {
        /**
         * Reconstruct exact tick state using snapshot plus {@code goldleaf-ADR-055} sub-epoch action replay when available,
         * falling back to epoch resolution otherwise.
         */
        EXACT_IF_AVAILABLE,
        /**
         * Resolve directly from the nearest {@code goldleaf-ADR-054} snapshot epoch without action-log replay.
         */
        EPOCH_ONLY,
        /**
         * Read only from RAM-resident rings and staged memory; never touch cold disk archives.
         */
        RAM_ONLY
    }

    /**
     * Explicit outcome status for synchronous locality-routed temporal getters ({@code goldleaf-ADR-044}, {@code S-004}, {@code S-005}).
     */
    enum TemporalReadOutcome {
        /**
         * Requested historical value was resolved.
         */
        HIT,
        /**
         * No historical record exists for the requested target and coordinate.
         */
        NOT_FOUND,
        /**
         * Target fell outside RAM-resident rings while invoked on a tick thread; failed closed to prevent blocking I/O ({@code S-005}).
         */
        REJECTED_COLD_ON_TICK_THREAD,
        /**
         * Rejected because strict locality QA mode ({@code -Dgoldleaf.locality.strict=true}) is active on a tick thread.
         */
        REJECTED_STRICT_MODE,
        /**
         * Underlying history/status subsystem is disabled.
         */
        DISABLED
    }

    /**
     * Provenance metadata describing how a {@link TemporalWorldView} was resolved ({@code S-004}).
     *
     * @param quality                achieved temporal fidelity grade
     * @param resolvedEpochId        pinned snapshot epoch ID, or {@code -1L} if RAM-only / unavailable
     * @param resolvedWallTimeMillis resolved UTC wall-clock milliseconds, or {@code 0L} if unknown
     * @param resolvedTick           resolved server game tick, or {@code -1L} if not tick-bound
     * @param worldId                canonical world identifier
     * @param partialOrDegraded      whether the view could only partially satisfy the requested policy or layers
     * @param diagnostic             optional human-readable diagnostic explaining degraded or unavailable state
     */
    record ViewProvenance(
        ResolutionQuality quality,
        long resolvedEpochId,
        long resolvedWallTimeMillis,
        long resolvedTick,
        String worldId,
        boolean partialOrDegraded,
        @Nullable String diagnostic
    ) {
        /**
         * Validates non-null provenance fields.
         *
         * @param quality                resolution quality
         * @param resolvedEpochId        resolved epoch ID
         * @param resolvedWallTimeMillis resolved UTC wall time
         * @param resolvedTick           resolved server tick
         * @param worldId                canonical world ID
         * @param partialOrDegraded      degraded indicator
         * @param diagnostic             optional diagnostic message
         */
        public ViewProvenance {
            Objects.requireNonNull(quality, "quality");
            Objects.requireNonNull(worldId, "worldId");
        }
    }

    /**
     * Result of a synchronous locality-routed historical block-state lookup ({@code goldleaf-ADR-044}, {@code S-004}, {@code S-005}).
     *
     * @param outcome                dispatch outcome
     * @param quality                achieved resolution fidelity
     * @param blockStateSpec         canonical block-state specification when {@code outcome == HIT}, otherwise {@code null}
     * @param resolvedEpochId        resolved snapshot epoch ID, or {@code -1L} if resolved from RAM/live rings
     * @param resolvedTick           resolved server tick, or {@code -1L} if epoch-only
     * @param resolvedWallTimeMillis resolved UTC wall-clock milliseconds, or {@code 0L} if unknown
     * @param diagnostic             optional diagnostic detail for non-hit or degraded outcomes
     */
    record TemporalBlockResult(
        TemporalReadOutcome outcome,
        ResolutionQuality quality,
        @Nullable String blockStateSpec,
        long resolvedEpochId,
        long resolvedTick,
        long resolvedWallTimeMillis,
        @Nullable String diagnostic
    ) {
        /**
         * Validates non-null outcome and quality.
         *
         * @param outcome                dispatch outcome
         * @param quality                resolution quality
         * @param blockStateSpec         optional block state spec
         * @param resolvedEpochId        resolved epoch ID
         * @param resolvedTick           resolved tick
         * @param resolvedWallTimeMillis resolved wall time
         * @param diagnostic             optional diagnostic
         */
        public TemporalBlockResult {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(quality, "quality");
        }
    }

    /**
     * Immutable historical entity/player status snapshot captured from GoldLeaf's lock-free Global Status Plane
     * ({@code goldleaf-ADR-044}).
     *
     * @param entityId                entity or player UUID
     * @param name                    display or entity name
     * @param worldName               world name
     * @param x                       X coordinate
     * @param y                       Y coordinate
     * @param z                       Z coordinate
     * @param yaw                     yaw angle in degrees
     * @param pitch                   pitch angle in degrees
     * @param health                  current health
     * @param maxHealth               maximum health
     * @param foodLevel               food level
     * @param gameModeId              ordinal game-mode ID
     * @param expLevel                experience level
     * @param alive                   whether the entity was alive
     * @param player                  whether the entity was a player
     * @param remoteReplica           whether this snapshot originated from a remote shard replica
     * @param authoritativeShardId    authoritative shard identifier, or {@code null} for local
     * @param publishedTick           region/server tick when captured
     * @param publishedWallTimeMillis UTC wall-clock milliseconds when captured
     */
    record TemporalEntityStatus(
        UUID entityId,
        String name,
        String worldName,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        double health,
        double maxHealth,
        int foodLevel,
        int gameModeId,
        int expLevel,
        boolean alive,
        boolean player,
        boolean remoteReplica,
        @Nullable String authoritativeShardId,
        long publishedTick,
        long publishedWallTimeMillis
    ) {
        /**
         * Validates non-null entity identity fields.
         *
         * @param entityId                entity UUID
         * @param name                    entity name
         * @param worldName               world name
         * @param x                       X coordinate
         * @param y                       Y coordinate
         * @param z                       Z coordinate
         * @param yaw                     yaw
         * @param pitch                   pitch
         * @param health                  health
         * @param maxHealth               max health
         * @param foodLevel               food level
         * @param gameModeId              game mode ID
         * @param expLevel                exp level
         * @param alive                   alive flag
         * @param player                  player flag
         * @param remoteReplica           remote replica flag
         * @param authoritativeShardId    authoritative shard ID
         * @param publishedTick           published tick
         * @param publishedWallTimeMillis published wall time
         */
        public TemporalEntityStatus {
            Objects.requireNonNull(entityId, "entityId");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(worldName, "worldName");
        }
    }

    /**
     * Result of a synchronous locality-routed historical entity/player status lookup.
     *
     * @param outcome    dispatch outcome
     * @param quality    achieved resolution fidelity
     * @param status     entity status snapshot when {@code outcome == HIT}, otherwise {@code null}
     * @param diagnostic optional diagnostic detail
     */
    record TemporalEntityResult(
        TemporalReadOutcome outcome,
        ResolutionQuality quality,
        @Nullable TemporalEntityStatus status,
        @Nullable String diagnostic
    ) {
        /**
         * Validates non-null outcome and quality.
         *
         * @param outcome    dispatch outcome
         * @param quality    resolution quality
         * @param status     optional entity status
         * @param diagnostic optional diagnostic
         */
        public TemporalEntityResult {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(quality, "quality");
        }
    }

    /**
     * Immutable historical server metrics snapshot captured from GoldLeaf's Global Status Plane.
     *
     * @param tps1m                   1-minute moving TPS
     * @param tps5m                   5-minute moving TPS
     * @param tps15m                  15-minute moving TPS
     * @param averageTickTimeMs       average region tick duration in milliseconds
     * @param activeRegionCount       active region count
     * @param publishedEpochNanos     monotonic {@link System#nanoTime()} timestamp
     * @param publishedWallTimeMillis UTC wall-clock milliseconds when published
     */
    record TemporalMetricsSnapshot(
        double tps1m,
        double tps5m,
        double tps15m,
        double averageTickTimeMs,
        int activeRegionCount,
        long publishedEpochNanos,
        long publishedWallTimeMillis
    ) {
    }

    /**
     * Result of a synchronous locality-routed historical server metrics lookup.
     *
     * @param outcome    dispatch outcome
     * @param quality    achieved resolution fidelity
     * @param metrics    metrics snapshot when {@code outcome == HIT}, otherwise {@code null}
     * @param diagnostic optional diagnostic detail
     */
    record TemporalMetricsResult(
        TemporalReadOutcome outcome,
        ResolutionQuality quality,
        @Nullable TemporalMetricsSnapshot metrics,
        @Nullable String diagnostic
    ) {
        /**
         * Validates non-null outcome and quality.
         *
         * @param outcome    dispatch outcome
         * @param quality    resolution quality
         * @param metrics    optional metrics snapshot
         * @param diagnostic optional diagnostic
         */
        public TemporalMetricsResult {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(quality, "quality");
        }
    }

    /**
     * Time-pinned, read-only historical world view backed by an epoch pin and streaming chunk access
     * ({@code goldleaf-ADR-054}, {@code goldleaf-ADR-055}, {@code S-002}, {@code S-005}).
     *
     * <p>Callers should always manage instances with try-with-resources so the underlying epoch pin
     * is deterministically released on {@link #close()}.</p>
     */
    interface TemporalWorldView extends AutoCloseable {

        /**
         * Returns the provenance metadata describing how this view was resolved.
         *
         * @return view provenance
         */
        ViewProvenance provenance();

        /**
         * Returns whether this view has been closed.
         *
         * @return {@code true} if closed
         */
        boolean isClosed();

        /**
         * Reads the canonical block-state specification at {@code (x, y, z)} within the pinned point in time.
         *
         * @param x block X coordinate
         * @param y block Y coordinate
         * @param z block Z coordinate
         * @return canonical block-state spec (e.g. {@code "minecraft:stone"}), or {@code null} if chunk is absent
         * @throws IllegalStateException if this view is closed or a disk-backed checkout is invoked on a tick thread ({@code S-005})
         */
        @Nullable String getBlockState(int x, int y, int z);

        /**
         * Computes the highest non-air block Y coordinate at column {@code (x, z)} within the pinned point in time.
         *
         * @param x block X coordinate
         * @param z block Z coordinate
         * @return highest non-air Y coordinate, or {@link Integer#MIN_VALUE} if the chunk is absent or all air
         * @throws IllegalStateException if this view is closed or a disk-backed checkout is invoked on a tick thread ({@code S-005})
         */
        int getHighestBlockY(int x, int z);

        /**
         * Reads Layer 1 container / block-entity uncompressed NBT payloads for chunk {@code (chunkX, chunkZ)},
         * keyed by {@code "x,y,z"}.
         *
         * @param chunkX chunk X coordinate
         * @param chunkZ chunk Z coordinate
         * @return immutable map of block-entity NBT payloads (empty if absent or layer not requested)
         * @throws IllegalStateException if this view is closed or a disk-backed checkout is invoked on a tick thread ({@code S-005})
         */
        Map<String, byte[]> getContainerNbtInChunk(int chunkX, int chunkZ);

        /**
         * Reads a single Layer 1 container / block-entity uncompressed NBT payload at {@code (x, y, z)}.
         *
         * @param x block X coordinate
         * @param y block Y coordinate
         * @param z block Z coordinate
         * @return defensive copy of uncompressed NBT bytes, or {@code null} if absent or layer not requested
         * @throws IllegalStateException if this view is closed or a disk-backed checkout is invoked on a tick thread ({@code S-005})
         */
        byte @Nullable [] getContainerNbt(int x, int y, int z);

        /**
         * Reads Layer 2 entity uncompressed NBT payloads for chunk {@code (chunkX, chunkZ)}.
         *
         * @param chunkX chunk X coordinate
         * @param chunkZ chunk Z coordinate
         * @return immutable map of entity NBT payloads (empty if absent or layer not requested)
         * @throws IllegalStateException if this view is closed or a disk-backed checkout is invoked on a tick thread ({@code S-005})
         */
        Map<String, byte[]> getEntityNbtInChunk(int chunkX, int chunkZ);

        /**
         * Reads Layer 3 playerdata uncompressed NBT payload for {@code playerId}.
         *
         * @param playerId player UUID
         * @return defensive copy of uncompressed playerdata NBT bytes, or {@code null} if absent or layer not requested
         * @throws IllegalStateException if this view is closed or a disk-backed checkout is invoked on a tick thread ({@code S-005})
         */
        byte @Nullable [] getPlayerDataNbt(UUID playerId);

        /**
         * Reads entity/player status at or before the view's target time from the in-RAM Global Status Plane ring,
         * if available.
         *
         * @param entityId entity or player UUID
         * @return historical entity status snapshot, or {@code null} if unavailable
         * @throws IllegalStateException if this view is closed
         */
        @Nullable TemporalEntityStatus getEntityStatus(UUID entityId);

        /**
         * Deterministically and idempotently releases any epoch pin and view-local buffers ({@code S-002}).
         */
        @Override
        void close();
    }

    /**
     * Opens a scoped, time-pinned {@link TemporalWorldView} off-tick ({@code goldleaf-ADR-054},
     * {@code goldleaf-ADR-055}, {@code S-002}, {@code S-005}).
     *
     * @param worldName Bukkit world name or canonical dimension identifier
     * @param query     explicit temporal coordinate
     * @param layerMask bitmask of {@link #LAYER_VOXEL}, {@link #LAYER_BLOCK_ENTITY}, {@link #LAYER_ENTITY}, {@link #LAYER_PLAYERDATA}
     * @param policy    resolution fidelity policy
     * @return future completing off-tick with an open {@link TemporalWorldView}
     */
    default CompletableFuture<TemporalWorldView> openWorldViewAsync(
        final String worldName,
        final TemporalQuery query,
        final int layerMask,
        final ResolutionPolicy policy
    ) {
        Objects.requireNonNull(worldName, "worldName");
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(policy, "policy");
        final ViewProvenance unavailable = new ViewProvenance(
            ResolutionQuality.UNAVAILABLE,
            -1L,
            0L,
            -1L,
            worldName,
            true,
            "TemporalWorldView is not supported by this WorldHistoryService implementation"
        );
        return CompletableFuture.completedFuture(new TemporalWorldView() {
            private volatile boolean closed;

            @Override
            public ViewProvenance provenance() {
                return unavailable;
            }

            @Override
            public boolean isClosed() {
                return this.closed;
            }

            @Override
            public @Nullable String getBlockState(final int x, final int y, final int z) {
                if (this.closed) {
                    throw new IllegalStateException("TemporalWorldView is closed");
                }
                return null;
            }

            @Override
            public int getHighestBlockY(final int x, final int z) {
                if (this.closed) {
                    throw new IllegalStateException("TemporalWorldView is closed");
                }
                return Integer.MIN_VALUE;
            }

            @Override
            public Map<String, byte[]> getContainerNbtInChunk(final int chunkX, final int chunkZ) {
                if (this.closed) {
                    throw new IllegalStateException("TemporalWorldView is closed");
                }
                return Map.of();
            }

            @Override
            public byte @Nullable [] getContainerNbt(final int x, final int y, final int z) {
                if (this.closed) {
                    throw new IllegalStateException("TemporalWorldView is closed");
                }
                return null;
            }

            @Override
            public Map<String, byte[]> getEntityNbtInChunk(final int chunkX, final int chunkZ) {
                if (this.closed) {
                    throw new IllegalStateException("TemporalWorldView is closed");
                }
                return Map.of();
            }

            @Override
            public byte @Nullable [] getPlayerDataNbt(final UUID playerId) {
                if (this.closed) {
                    throw new IllegalStateException("TemporalWorldView is closed");
                }
                return null;
            }

            @Override
            public @Nullable TemporalEntityStatus getEntityStatus(final UUID entityId) {
                if (this.closed) {
                    throw new IllegalStateException("TemporalWorldView is closed");
                }
                return null;
            }

            @Override
            public void close() {
                this.closed = true;
            }
        });
    }

    /**
     * Convenience overload opening a {@link TemporalWorldView} with {@link #LAYER_VOXEL} and
     * {@link #LAYER_BLOCK_ENTITY} under {@link ResolutionPolicy#EXACT_IF_AVAILABLE}.
     *
     * @param worldName Bukkit world name or canonical dimension identifier
     * @param query     explicit temporal coordinate
     * @return future completing off-tick with an open {@link TemporalWorldView}
     */
    default CompletableFuture<TemporalWorldView> openWorldViewAsync(
        final String worldName,
        final TemporalQuery query
    ) {
        return this.openWorldViewAsync(
            worldName,
            query,
            LAYER_VOXEL | LAYER_BLOCK_ENTITY,
            ResolutionPolicy.EXACT_IF_AVAILABLE
        );
    }

    /**
     * Synchronous locality-routed historical block-state lookup ({@code goldleaf-ADR-044} Class 1,
     * {@code S-004}, {@code S-005}).
     *
     * <p>Serves RAM-resident history lock-free from any thread. If the target falls outside RAM-resident
     * rings/staged state, fails closed with {@link TemporalReadOutcome#REJECTED_COLD_ON_TICK_THREAD} on
     * tick threads ({@code S-005}) and resolves cold archives synchronously on off-tick threads.</p>
     *
     * @param worldName Bukkit world name or canonical dimension identifier
     * @param x         block X coordinate
     * @param y         block Y coordinate
     * @param z         block Z coordinate
     * @param query     explicit temporal coordinate
     * @return explicit temporal block result
     */
    default TemporalBlockResult getBlockStateAt(
        final String worldName,
        final int x,
        final int y,
        final int z,
        final TemporalQuery query
    ) {
        Objects.requireNonNull(worldName, "worldName");
        Objects.requireNonNull(query, "query");
        return new TemporalBlockResult(
            TemporalReadOutcome.DISABLED,
            ResolutionQuality.UNAVAILABLE,
            null,
            -1L,
            -1L,
            0L,
            "Temporal block reads are not supported by this WorldHistoryService implementation"
        );
    }

    /**
     * Synchronous locality-routed historical entity/player status lookup backed by GoldLeaf's
     * lock-free Global Status Plane time-series ring ({@code goldleaf-ADR-044}, {@code S-005}).
     *
     * @param entityId entity or player UUID
     * @param query    explicit temporal coordinate ({@link CoordinateKind#SERVER_TICK} or {@link CoordinateKind#WALL_TIME_MILLIS})
     * @return explicit temporal entity status result
     */
    default TemporalEntityResult getEntityStatusAt(final UUID entityId, final TemporalQuery query) {
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(query, "query");
        return new TemporalEntityResult(
            TemporalReadOutcome.DISABLED,
            ResolutionQuality.UNAVAILABLE,
            null,
            "Temporal entity status reads are not supported by this WorldHistoryService implementation"
        );
    }

    /**
     * Synchronous locality-routed historical server metrics lookup backed by GoldLeaf's
     * lock-free Global Status Plane metrics ring ({@code goldleaf-ADR-044}, {@code S-005}).
     *
     * @param query explicit temporal coordinate ({@link CoordinateKind#WALL_TIME_MILLIS})
     * @return explicit temporal server metrics result
     */
    default TemporalMetricsResult getServerMetricsAt(final TemporalQuery query) {
        Objects.requireNonNull(query, "query");
        return new TemporalMetricsResult(
            TemporalReadOutcome.DISABLED,
            ResolutionQuality.UNAVAILABLE,
            null,
            "Temporal metrics reads are not supported by this WorldHistoryService implementation"
        );
    }

    /**
     * Protection/claim plugin callback evaluated before modifying each block during a live rewind,
     * rollback, or undo ({@code S-003}).
     */
    @FunctionalInterface
    interface ClaimHook {
        /**
         * Returns whether {@code actorUuid} may modify the block at {@code (worldId, x, y, z)}.
         *
         * @param actorUuid initiating operator or plugin UUID, or {@code null} for console/system
         * @param worldId   canonical world identifier (e.g. {@code "minecraft:overworld"})
         * @param x         block X
         * @param y         block Y
         * @param z         block Z
         * @return {@code true} if modification is permitted, {@code false} to skip the block
         */
        boolean canModifyBlock(@Nullable UUID actorUuid, String worldId, int x, int y, int z);
    }

    /**
     * Registers a named claim-verification hook honored by live rewind, rollback, and undo
     * operations ({@code S-003}).
     *
     * @param hookId unique hook identifier (e.g. plugin name)
     * @param hook   claim verifier callback
     */
    default void registerClaimHook(final String hookId, final ClaimHook hook) {
        Objects.requireNonNull(hookId, "hookId");
        Objects.requireNonNull(hook, "hook");
    }

    /**
     * Unregisters a previously registered claim-verification hook.
     *
     * @param hookId hook identifier passed to {@link #registerClaimHook(String, ClaimHook)}
     */
    default void unregisterClaimHook(final String hookId) {
        Objects.requireNonNull(hookId, "hookId");
    }

    /**
     * Global service holder populated by the server bootstrap at startup.
     */
    final class Holder {
        private static volatile @Nullable WorldHistoryService instance;

        private Holder() {
        }
    }

    /**
     * Returns the registered global {@link WorldHistoryService} instance, if available.
     *
     * @return active {@link WorldHistoryService}, or {@code null} if not registered
     */
    static @Nullable WorldHistoryService get() {
        return Holder.instance;
    }

    /**
     * Registers or clears the global {@link WorldHistoryService} instance.
     *
     * @param service service implementation to register, or {@code null} to clear
     */
    static void register(final @Nullable WorldHistoryService service) {
        Holder.instance = service;
    }
}
