package dev.leafcraft.goldleaf.audit;

import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opt-in Java {@code CoreProtectAPI} compatibility bridge backed by {@link GoldLeafAuditService}
 * ({@code LCAU-1.0}, zero SQLite/MySQL dependency; {@code goldleaf-ADR-055}, {@code AUDIT-08}).
 *
 * <p>Defaults to disabled ({@code history.actions.coreprotect-api-compat = false}). Covers standard
 * Java API lookup, placement/removal/container logging, and existence checks; direct JDBC queries
 * against legacy {@code co_*} SQL tables remain outside scope.</p>
 *
 * @governedBy goldleaf-ADR-055
 * @trace REQ-GL-STOR-011, S-004, S-005
 */
public final class GoldLeafCoreProtectApiBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafCoreProtectApiBridge.class);
    public static final int API_VERSION = 10;

    private final GoldLeafAuditService auditService;
    private volatile boolean enabled;

    public interface StateSpecCodec {
        int encodeBlockState(@Nullable String stateSpec);

        String decodeBlockState(int stateId);

        int encodeItem(@Nullable String itemSpec);

        String decodeItem(int itemId);
    }

    private static final StateSpecCodec NUMERIC_CODEC = new StateSpecCodec() {
        @Override
        public int encodeBlockState(final @Nullable String stateSpec) {
            return parseNumericOrHash(stateSpec);
        }

        @Override
        public String decodeBlockState(final int stateId) {
            return Integer.toString(stateId);
        }

        @Override
        public int encodeItem(final @Nullable String itemSpec) {
            return parseNumericOrHash(itemSpec);
        }

        @Override
        public String decodeItem(final int itemId) {
            return Integer.toString(itemId);
        }
    };

    private volatile StateSpecCodec stateCodec = NUMERIC_CODEC;
    private volatile BooleanSupplier tickThreadDetector = TickThread::isTickThread;

    public GoldLeafCoreProtectApiBridge(final GoldLeafAuditService auditService, final boolean enabled) {
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.enabled = enabled;
    }

    public void setStateSpecCodec(final @Nullable StateSpecCodec codec) {
        this.stateCodec = codec != null ? codec : NUMERIC_CODEC;
    }

    /** Overrides the tick-thread detector (used by Gate 1 tests verifying {@code AUDIT-08}/{@code S-005}). */
    public void setTickThreadDetectorForTest(final @Nullable BooleanSupplier detector) {
        this.tickThreadDetector = detector != null ? detector : TickThread::isTickThread;
    }

    private void requireOffTick(final String operation) {
        if (this.tickThreadDetector.getAsBoolean()) {
            throw new IllegalStateException(
                "GoldLeafCoreProtectApiBridge." + operation
                    + " performs archive lookup and must be called off-tick (AUDIT-08, S-005)"
            );
        }
    }

    public static GoldLeafCoreProtectApiBridge fromConfig(
        final GoldLeafAuditService auditService,
        final @Nullable GoldLeafConfig config
    ) {
        final boolean compatOn = config != null
            && config.history != null
            && config.history.actions != null
            && config.history.actions.enabled
            && config.history.actions.coreProtectApiCompat;
        return new GoldLeafCoreProtectApiBridge(auditService, compatOn);
    }

    public boolean isEnabled() {
        return this.enabled && this.auditService.isActive();
    }

    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
    }

    public int apiVersion() {
        return API_VERSION;
    }

    public boolean testApi() {
        return isEnabled();
    }

    /** Logs a block placement via the zero-alloc per-region primitive ring. */
    public boolean logPlacement(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final int oldState,
        final int newState,
        final long tick
    ) {
        if (!isEnabled()) {
            return false;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(null, actorName);
        return this.auditService.recordActionOnRegionThread(
            worldId, tick, x, y, z, actorId, LcauArchiveFormat.ACTION_BLOCK_PLACE, oldState, newState, 0, 0L
        );
    }

    /** Logs a block removal via the zero-alloc per-region primitive ring. */
    public boolean logRemoval(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final int oldState,
        final int newState,
        final long tick
    ) {
        if (!isEnabled()) {
            return false;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(null, actorName);
        return this.auditService.recordActionOnRegionThread(
            worldId, tick, x, y, z, actorId, LcauArchiveFormat.ACTION_BLOCK_BREAK, oldState, newState, 0, 0L
        );
    }

    /** Logs a container item transaction without disabling {@code hopper.disable-move-event}. */
    public boolean logContainerTransaction(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final int itemId,
        final int signedDelta,
        final long tick
    ) {
        if (!isEnabled()) {
            return false;
        }
        final int actorId = this.auditService.resolveOrRegisterActor(null, actorName);
        final int action = signedDelta >= 0
            ? LcauArchiveFormat.ACTION_CONTAINER_ADD
            : LcauArchiveFormat.ACTION_CONTAINER_REMOVE;
        return this.auditService.recordActionOnRegionThread(
            worldId, tick, x, y, z, actorId, action, itemId, 0, Math.abs(signedDelta), 0L
        );
    }

    /** Queries block history at {@code (worldId, x, y, z)} in {@code [minTick, maxTick]} off-tick. */
    public List<String[]> blockLookup(
        final String worldId,
        final int x,
        final int y,
        final int z,
        final long minTick,
        final long maxTick
    ) throws IOException {
        requireOffTick("blockLookup");
        if (!isEnabled()) {
            return List.of();
        }
        final List<AuditEvent> events = this.auditService.inspectBlockOffTick(
            worldId, x, y, z, minTick, maxTick, false
        ).events();
        return formatCompatRows(events);
    }

    /** Queries radius history around {@code (cx, cy, cz)} with optional actor filter off-tick. */
    public List<String[]> performLookup(
        final String worldId,
        final int cx,
        final int cy,
        final int cz,
        final int radius,
        final @Nullable String actorName,
        final long minTick,
        final long maxTick
    ) throws IOException {
        requireOffTick("performLookup");
        if (!isEnabled()) {
            return List.of();
        }
        final Integer actorId = actorName != null ? this.auditService.findActorIdByName(actorName) : null;
        if (actorName != null && actorId == null) {
            return List.of();
        }
        final List<AuditEvent> events = this.auditService.lookupRadiusOffTick(
            worldId, cx, cy, cz, radius, actorId, minTick, maxTick
        ).events();
        return formatCompatRows(events);
    }

    public boolean hasPlaced(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final long minTick,
        final long maxTick
    ) throws IOException {
        return hasAction(actorName, worldId, x, y, z, LcauArchiveFormat.ACTION_BLOCK_PLACE, minTick, maxTick);
    }

    public boolean hasRemoved(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final long minTick,
        final long maxTick
    ) throws IOException {
        return hasAction(actorName, worldId, x, y, z, LcauArchiveFormat.ACTION_BLOCK_BREAK, minTick, maxTick);
    }

    private boolean hasAction(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final int expectedAction,
        final long minTick,
        final long maxTick
    ) throws IOException {
        requireOffTick(expectedAction == LcauArchiveFormat.ACTION_BLOCK_PLACE ? "hasPlaced" : "hasRemoved");
        if (!isEnabled()) {
            return false;
        }
        final Integer actorId = this.auditService.findActorIdByName(actorName);
        if (actorId == null) {
            return false;
        }
        try {
            final List<AuditEvent> events = this.auditService.inspectBlockOffTick(
                worldId, x, y, z, minTick, maxTick, false
            ).events();
            for (final AuditEvent e : events) {
                if (e.actorId() == actorId && e.action() == expectedAction) {
                    return true;
                }
            }
            return false;
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Audit S-004] CoreProtectAPI bridge lookup failed", ex);
            throw ex;
        }
    }

    /** Logs a block placement using canonical block-state specs (e.g. {@code "minecraft:stone"}). */
    public boolean logPlacementSpec(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final @Nullable String oldStateSpec,
        final String newStateSpec,
        final long tick
    ) {
        final StateSpecCodec codec = this.stateCodec;
        return logPlacement(
            actorName,
            worldId,
            x,
            y,
            z,
            codec.encodeBlockState(oldStateSpec),
            codec.encodeBlockState(newStateSpec),
            tick
        );
    }

    /** Logs a block removal using canonical block-state specs. */
    public boolean logRemovalSpec(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final String oldStateSpec,
        final @Nullable String newStateSpec,
        final long tick
    ) {
        final StateSpecCodec codec = this.stateCodec;
        return logRemoval(
            actorName,
            worldId,
            x,
            y,
            z,
            codec.encodeBlockState(oldStateSpec),
            codec.encodeBlockState(newStateSpec),
            tick
        );
    }

    /** Logs a container item transaction using a canonical item spec (e.g. {@code "minecraft:diamond"}). */
    public boolean logContainerTransactionSpec(
        final String actorName,
        final String worldId,
        final int x,
        final int y,
        final int z,
        final String itemSpec,
        final int signedDelta,
        final long tick
    ) {
        return logContainerTransaction(
            actorName,
            worldId,
            x,
            y,
            z,
            this.stateCodec.encodeItem(itemSpec),
            signedDelta,
            tick
        );
    }

    private List<String[]> formatCompatRows(final List<AuditEvent> events) {
        final StateSpecCodec codec = this.stateCodec;
        final List<String[]> rows = new ArrayList<>(events.size());
        for (final AuditEvent e : events) {
            final boolean isContainer = e.action() == LcauArchiveFormat.ACTION_CONTAINER_ADD
                || e.action() == LcauArchiveFormat.ACTION_CONTAINER_REMOVE;
            final boolean isTextAction = e.action() == LcauArchiveFormat.ACTION_CHAT
                || e.action() == LcauArchiveFormat.ACTION_COMMAND;
            final String newSpec;
            final String oldSpec;
            if (isContainer) {
                newSpec = Integer.toString(e.amount());
                oldSpec = codec.decodeItem(e.oldState());
            } else if (isTextAction) {
                newSpec = (e.metaBytes() != null && e.metaBytes().length > 0)
                    ? new String(e.metaBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    : "";
                oldSpec = "";
            } else if (e.action() == LcauArchiveFormat.ACTION_SIGN_EDIT && e.metaBytes() != null && e.metaBytes().length > 0) {
                newSpec = new String(e.metaBytes(), StandardCharsets.UTF_8);
                oldSpec = codec.decodeBlockState(e.oldState());
            } else if (e.action() == LcauArchiveFormat.ACTION_ENTITY_KILL
                || e.action() == LcauArchiveFormat.ACTION_HANGING_BREAK) {
                oldSpec = (e.metaBytes() != null && e.metaBytes().length > 0)
                    ? new String(e.metaBytes(), StandardCharsets.UTF_8)
                    : Integer.toString(e.oldState());
                newSpec = "";
            } else if (e.action() == LcauArchiveFormat.ACTION_HANGING_PLACE) {
                oldSpec = "";
                newSpec = (e.metaBytes() != null && e.metaBytes().length > 0)
                    ? new String(e.metaBytes(), StandardCharsets.UTF_8)
                    : Integer.toString(e.newState());
            } else {
                newSpec = codec.decodeBlockState(e.newState());
                oldSpec = codec.decodeBlockState(e.oldState());
            }
            rows.add(new String[]{
                Long.toString(e.tick()),
                this.auditService.resolveActorName(e.actorId()),
                Integer.toString(e.x()),
                Integer.toString(e.y()),
                Integer.toString(e.z()),
                newSpec,
                oldSpec,
                Integer.toString(e.action()),
                e.worldId(),
                Long.toString(e.rootCauseId())
            });
        }
        return rows;
    }

    private static int parseNumericOrHash(final @Nullable String spec) {
        if (spec == null || spec.isBlank() || "minecraft:air".equalsIgnoreCase(spec.trim())) {
            return 0;
        }
        final String trimmed = spec.trim();
        if (trimmed.length() <= 9) {
            int acc = 0;
            boolean allDigits = true;
            for (int i = 0; i < trimmed.length(); i++) {
                final char c = trimmed.charAt(i);
                if (c < '0' || c > '9') {
                    allDigits = false;
                    break;
                }
                acc = acc * 10 + (c - '0');
            }
            if (allDigits) {
                return acc;
            }
        }
        return trimmed.hashCode() & 0x7FFF_FFFF;
    }
}
