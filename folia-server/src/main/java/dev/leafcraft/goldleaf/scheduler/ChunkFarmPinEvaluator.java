package dev.leafcraft.goldleaf.scheduler;

import dev.leafcraft.goldleaf.telemetry.ChunkExecutionMask;
import io.papermc.paper.spi.ChunkActivityCounters;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.ticks.TickContainerAccess;
import org.jspecify.annotations.Nullable;

/**
 * Evaluates whether a chunk inside a player's configured simulation radius should remain pinned at
 * {@code TICK_TICKET_LEVEL} when dynamic simulation distance shrinks ({@code goldleaf-ADR-038}).
 *
 * <p>Implements a 4-rule non-sticky mechanical contraption predicate without relying on sticky
 * chunk exemption flags or passive crop growth:
 * (1) live mechanical signal from scheduled block ticks, active mechanical/processing block
 * entities, or per-tick mechanical operation deltas;
 * (2) sustained multi-tick qualification across distinct sample ticks within a sliding window plus
 * a bounded post-qualification grace window;
 * (3) per-chunk lag-source cutoffs, emergency MSPT global yield, and bounded per-region pin cap;
 * (4) explicit lifecycle cleanup across unloads, expiry, and Folia region split/merge
 * ({@code S-002}). Single-region tick-thread owned ({@code F-001}..{@code F-003}), zero blocking
 * I/O ({@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-006, goldleaf-ADR-033
 * @trace S-001, S-002, S-004, S-005, F-001, F-002, F-003
 */
public final class ChunkFarmPinEvaluator {

    public static final int DEFAULT_MIN_SCHEDULED_BLOCK_TICKS = 2;
    public static final int DEFAULT_MIN_ACTIVE_BLOCK_ENTITIES = 2;
    public static final int DEFAULT_MIN_MECHANICAL_OPS_PER_TICK = 2;
    public static final int DEFAULT_MIN_ACTIVE_SAMPLES = 3;
    public static final long DEFAULT_QUALIFICATION_WINDOW_TICKS = 40L;
    public static final long DEFAULT_PIN_GRACE_TICKS = 100L;
    public static final int DEFAULT_MAX_SCHEDULED_TICKS_BEFORE_UNPIN = 128;
    public static final int DEFAULT_MAX_MECHANICAL_OPS_PER_TICK = 256;
    public static final double DEFAULT_EMERGENCY_OVERRIDE_MSPT_MS = 48.0D;
    public static final int DEFAULT_MAX_PINNED_CHUNKS = 64;

    private static final long UNSET_SENTINEL = Long.MIN_VALUE;
    private static final int INITIAL_MAP_CAPACITY = 32;
    private static final int MIN_CANDIDATE_CAP = 64;
    private static final int MIN_BASELINE_CAP = 128;

    /**
     * Immutable validated configuration snapshot for {@link ChunkFarmPinEvaluator}.
     */
    public record Config(
        boolean enabled,
        int minScheduledBlockTicks,
        int minActiveBlockEntities,
        int minMechanicalOpsPerTick,
        int minActiveSamples,
        long qualificationWindowTicks,
        long pinGraceTicks,
        int maxScheduledTicksBeforeUnpin,
        int maxMechanicalOpsPerTick,
        double emergencyOverrideMsptMs,
        int maxPinnedChunks
    ) {
        public Config {
            if (minScheduledBlockTicks < 1) {
                throw new IllegalArgumentException(
                    "minScheduledBlockTicks must be >= 1, got " + minScheduledBlockTicks
                );
            }
            if (minActiveBlockEntities < 1) {
                throw new IllegalArgumentException(
                    "minActiveBlockEntities must be >= 1, got " + minActiveBlockEntities
                );
            }
            if (minMechanicalOpsPerTick < 1) {
                throw new IllegalArgumentException(
                    "minMechanicalOpsPerTick must be >= 1, got " + minMechanicalOpsPerTick
                );
            }
            if (minActiveSamples < 1) {
                throw new IllegalArgumentException(
                    "minActiveSamples must be >= 1, got " + minActiveSamples
                );
            }
            if (qualificationWindowTicks < 1L) {
                throw new IllegalArgumentException(
                    "qualificationWindowTicks must be >= 1, got " + qualificationWindowTicks
                );
            }
            if (pinGraceTicks < 0L) {
                throw new IllegalArgumentException(
                    "pinGraceTicks must be >= 0, got " + pinGraceTicks
                );
            }
            if (maxScheduledTicksBeforeUnpin < minScheduledBlockTicks) {
                throw new IllegalArgumentException(
                    "maxScheduledTicksBeforeUnpin (" + maxScheduledTicksBeforeUnpin
                        + ") must be >= minScheduledBlockTicks (" + minScheduledBlockTicks + ")"
                );
            }
            if (maxMechanicalOpsPerTick < minMechanicalOpsPerTick) {
                throw new IllegalArgumentException(
                    "maxMechanicalOpsPerTick (" + maxMechanicalOpsPerTick
                        + ") must be >= minMechanicalOpsPerTick (" + minMechanicalOpsPerTick + ")"
                );
            }
            if (!Double.isFinite(emergencyOverrideMsptMs) || emergencyOverrideMsptMs <= 0.0D) {
                throw new IllegalArgumentException(
                    "emergencyOverrideMsptMs must be finite and > 0, got " + emergencyOverrideMsptMs
                );
            }
            if (maxPinnedChunks < 1) {
                throw new IllegalArgumentException(
                    "maxPinnedChunks must be >= 1, got " + maxPinnedChunks
                );
            }
        }

        /**
         * Returns the default contraption-pinning configuration ({@code enabled = true} when
         * dynamic simulation distance is active).
         */
        public static Config defaults() {
            return new Config(
                true,
                DEFAULT_MIN_SCHEDULED_BLOCK_TICKS,
                DEFAULT_MIN_ACTIVE_BLOCK_ENTITIES,
                DEFAULT_MIN_MECHANICAL_OPS_PER_TICK,
                DEFAULT_MIN_ACTIVE_SAMPLES,
                DEFAULT_QUALIFICATION_WINDOW_TICKS,
                DEFAULT_PIN_GRACE_TICKS,
                DEFAULT_MAX_SCHEDULED_TICKS_BEFORE_UNPIN,
                DEFAULT_MAX_MECHANICAL_OPS_PER_TICK,
                DEFAULT_EMERGENCY_OVERRIDE_MSPT_MS,
                DEFAULT_MAX_PINNED_CHUNKS
            );
        }
    }

    private final Supplier<Config> configSupplier;
    private final Long2LongOpenHashMap pinnedChunks;
    private final Long2ObjectOpenHashMap<QualificationWindow> candidates;
    private final Long2LongOpenHashMap lastObservedMechanicalTotals;
    private final Long2LongOpenHashMap lastObservedMechanicalTicks;
    private boolean emergencyYieldActive;

    public ChunkFarmPinEvaluator() {
        this(Config.defaults());
    }

    public ChunkFarmPinEvaluator(final Config config) {
        final Config nonNull = Objects.requireNonNull(config, "config");
        this.configSupplier = () -> nonNull;
        this.pinnedChunks = createLongMap();
        this.candidates = new Long2ObjectOpenHashMap<>(INITIAL_MAP_CAPACITY);
        this.lastObservedMechanicalTotals = createLongMap();
        this.lastObservedMechanicalTicks = createLongMap();
    }

    public ChunkFarmPinEvaluator(final Supplier<Config> configSupplier) {
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
        this.pinnedChunks = createLongMap();
        this.candidates = new Long2ObjectOpenHashMap<>(INITIAL_MAP_CAPACITY);
        this.lastObservedMechanicalTotals = createLongMap();
        this.lastObservedMechanicalTicks = createLongMap();
    }

    private static Long2LongOpenHashMap createLongMap() {
        final Long2LongOpenHashMap map = new Long2LongOpenHashMap(INITIAL_MAP_CAPACITY);
        map.defaultReturnValue(UNSET_SENTINEL);
        return map;
    }

    public Config currentConfig() {
        final Config cfg = this.configSupplier.get();
        return cfg != null ? cfg : Config.defaults();
    }

    /**
     * Counts non-removed mechanical/processing block entities ({@link HopperBlockEntity},
     * {@link AbstractFurnaceBlockEntity}, {@link BrewingStandBlockEntity},
     * {@link CrafterBlockEntity}, {@link SpawnerBlockEntity}) present in {@code chunk}.
     */
    public static int countActiveMechanicalBlockEntities(final @Nullable LevelChunk chunk) {
        if (chunk == null) {
            return 0;
        }
        final Map<BlockPos, BlockEntity> blockEntities = chunk.getBlockEntities();
        if (blockEntities == null || blockEntities.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (final BlockEntity blockEntity : blockEntities.values()) {
            if (isActiveMechanicalBlockEntity(blockEntity)) {
                count++;
            }
        }
        return count;
    }

    static boolean isActiveMechanicalBlockEntity(final @Nullable BlockEntity blockEntity) {
        if (blockEntity == null || blockEntity.isRemoved()) {
            return false;
        }
        return blockEntity instanceof HopperBlockEntity
            || blockEntity instanceof AbstractFurnaceBlockEntity
            || blockEntity instanceof BrewingStandBlockEntity
            || blockEntity instanceof CrafterBlockEntity
            || blockEntity instanceof SpawnerBlockEntity;
    }

    /**
     * Evaluates the 4-rule non-sticky mechanical contraption predicate for {@code chunkKey}.
     *
     * <p>Enforces lag-source cutoffs and emergency MSPT yield before admitting or retaining any
     * pin, requires sustained multi-tick qualification across distinct sample ticks, and holds
     * qualified pins through a bounded post-qualification grace window.</p>
     */
    public boolean shouldPinChunk(
        final long chunkKey,
        final long currentTick,
        final int pendingBlockTicks,
        final int activeMechanicalBlockEntities,
        final int mechanicalOpsDelta,
        final int executionMask,
        final double regionEwmaMspt
    ) {
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            if (!isEmpty()) {
                this.clear();
            }
            return false;
        }

        final boolean emergency = !Double.isFinite(regionEwmaMspt) || regionEwmaMspt >= cfg.emergencyOverrideMsptMs();
        this.emergencyYieldActive = emergency;

        // Rule 3a: Immediate per-chunk lag-source disqualification
        if (pendingBlockTicks > cfg.maxScheduledTicksBeforeUnpin()
            || mechanicalOpsDelta > cfg.maxMechanicalOpsPerTick()
            || executionMask != ChunkExecutionMask.NONE) {
            this.pinnedChunks.remove(chunkKey);
            this.candidates.remove(chunkKey);
            return false;
        }

        // Rule 3b: Emergency MSPT hard-override (global yield; suppresses isPinned while retaining pins for recovery)
        if (emergency) {
            return false;
        }

        final long safeTick = sanitizeTick(currentTick);

        // Rule 1: Live non-sticky mechanical signal (passive block entities require live tick/op activity)
        final boolean hasLiveMechanicalWork = pendingBlockTicks > 0 || mechanicalOpsDelta > 0;
        final boolean liveSignal = pendingBlockTicks >= cfg.minScheduledBlockTicks()
            || (activeMechanicalBlockEntities >= cfg.minActiveBlockEntities() && hasLiveMechanicalWork)
            || mechanicalOpsDelta >= cfg.minMechanicalOpsPerTick();

        // Rule 2: Existing pin grace window & refresh
        final long existingLastActive = this.pinnedChunks.get(chunkKey);
        if (existingLastActive != UNSET_SENTINEL) {
            if (isWithinWindow(existingLastActive, safeTick, cfg.pinGraceTicks())) {
                if (liveSignal) {
                    this.pinnedChunks.put(chunkKey, safeTick);
                }
                return true;
            }
            // Expired pin must be evicted and re-qualified from scratch
            this.pinnedChunks.remove(chunkKey);
        }

        if (!liveSignal) {
            final QualificationWindow existingCandidate = this.candidates.get(chunkKey);
            if (existingCandidate != null && existingCandidate.isExpired(safeTick, cfg.qualificationWindowTicks())) {
                this.candidates.remove(chunkKey);
            }
            return false;
        }

        // Rule 2: Sustained multi-tick qualification across distinct sample ticks
        if (cfg.minActiveSamples() > 1) {
            final QualificationWindow window = getOrCreateCandidate(chunkKey, safeTick, cfg);
            final int distinctSamples = window.recordSample(
                safeTick,
                cfg.qualificationWindowTicks(),
                cfg.minActiveSamples()
            );
            if (distinctSamples < cfg.minActiveSamples()) {
                return false;
            }
            this.candidates.remove(chunkKey);
        } else {
            this.candidates.remove(chunkKey);
        }

        // Rule 3c: Bounded per-region pin cap (prune expired pins before rejecting at cap)
        if (this.pinnedChunks.size() >= cfg.maxPinnedChunks()) {
            pruneExpired(safeTick);
            if (this.pinnedChunks.size() >= cfg.maxPinnedChunks()) {
                return false;
            }
        }
        this.pinnedChunks.put(chunkKey, safeTick);
        return true;
    }

    /**
     * Evaluates the 4-rule contraption predicate directly from a loaded {@link LevelChunk}.
     * Unloaded ({@code null}) chunks are immediately unpinned and return {@code false}
     * ({@code S-002}).
     */
    public boolean shouldPinChunk(
        final long chunkKey,
        final long currentTick,
        final @Nullable LevelChunk chunk,
        final double regionEwmaMspt
    ) {
        if (chunk == null) {
            unpin(chunkKey);
            return false;
        }
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            if (!isEmpty()) {
                this.clear();
            }
            return false;
        }

        final TickContainerAccess<Block> blockTicks = chunk.getBlockTicks();
        final int pendingBlockTicks = blockTicks.count();
        final int activeMechanicalBlockEntities = countActiveMechanicalBlockEntities(chunk);
        final int executionMask = chunk.paper$getExecutionMask();
        final int mechanicalOpsDelta = computeMechanicalOpsDelta(
            chunkKey,
            currentTick,
            chunk.paper$getActivityCountersIfPresent(),
            cfg
        );

        return shouldPinChunk(
            chunkKey,
            currentTick,
            pendingBlockTicks,
            activeMechanicalBlockEntities,
            mechanicalOpsDelta,
            executionMask,
            regionEwmaMspt
        );
    }

    /**
     * Computes a non-negative per-chunk mechanical operations delta
     * ({@code redstoneUpdates + hopperTransfers + pistonMoves}) relative to the last observed
     * cumulative total for {@code chunkKey}, resetting cleanly if counters drained or wrapped.
     */
    public int computeMechanicalOpsDelta(
        final long chunkKey,
        final long currentTick,
        final @Nullable ChunkActivityCounters counters
    ) {
        return computeMechanicalOpsDelta(chunkKey, currentTick, counters, currentConfig());
    }

    private int computeMechanicalOpsDelta(
        final long chunkKey,
        final long currentTick,
        final @Nullable ChunkActivityCounters counters,
        final Config cfg
    ) {
        if (counters == null) {
            this.lastObservedMechanicalTotals.remove(chunkKey);
            this.lastObservedMechanicalTicks.remove(chunkKey);
            return 0;
        }

        final long safeTick = sanitizeTick(currentTick);
        final long total = Math.max(0L, (long) counters.redstoneUpdates())
            + Math.max(0L, (long) counters.hopperTransfers())
            + Math.max(0L, (long) counters.pistonMoves());

        final long previous = this.lastObservedMechanicalTotals.get(chunkKey);
        final long rawDelta;
        if (previous == UNSET_SENTINEL) {
            // Seed unknown or post-eviction baselines conservatively without treating historical totals as a single-tick burst.
            rawDelta = 0L;
        } else if (total < previous) {
            // Known counter drain/reset: current total reflects live ops since the drain.
            rawDelta = total;
        } else {
            rawDelta = total - previous;
        }

        if (previous == UNSET_SENTINEL) {
            ensureBaselineCapacity(safeTick, cfg);
        }
        this.lastObservedMechanicalTotals.put(chunkKey, total);
        this.lastObservedMechanicalTicks.put(chunkKey, safeTick);

        return rawDelta >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(0L, rawDelta);
    }

    /**
     * Read-only check returning {@code true} if {@code chunkKey} is currently pinned and still
     * within its grace window at {@code currentTick}.
     */
    public boolean isPinned(final long chunkKey, final long currentTick) {
        final Config cfg = currentConfig();
        if (!cfg.enabled() || this.emergencyYieldActive) {
            return false;
        }
        final long lastActiveTick = this.pinnedChunks.get(chunkKey);
        if (lastActiveTick == UNSET_SENTINEL) {
            return false;
        }
        return isWithinWindow(lastActiveTick, sanitizeTick(currentTick), cfg.pinGraceTicks());
    }

    public boolean isEmergencyYieldActive() {
        return this.emergencyYieldActive;
    }

    /**
     * Prunes all expired chunk pins, stale qualification candidates, and stale mechanical counter
     * baselines at {@code currentTick} ({@code S-002}).
     *
     * @return number of expired chunk pins removed
     */
    public int pruneExpired(final long currentTick) {
        if (isEmpty()) {
            return 0;
        }
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            final int count = this.pinnedChunks.size();
            this.clear();
            return count;
        }
        final long safeTick = sanitizeTick(currentTick);
        final long graceTicks = cfg.pinGraceTicks();
        int removedPins = 0;
        final ObjectIterator<Long2LongMap.Entry> pinIt = this.pinnedChunks.long2LongEntrySet().fastIterator();
        while (pinIt.hasNext()) {
            final Long2LongMap.Entry entry = pinIt.next();
            if (!isWithinWindow(entry.getLongValue(), safeTick, graceTicks)) {
                pinIt.remove();
                removedPins++;
            }
        }
        pruneStaleCandidates(safeTick, cfg.qualificationWindowTicks());
        pruneStaleBaselines(safeTick, Math.max(cfg.pinGraceTicks(), cfg.qualificationWindowTicks()));
        return removedPins;
    }

    /**
     * Immediately removes all pin, candidate, and counter-baseline state for {@code chunkKey}
     * (for chunk unload or player disconnect, {@code S-002}).
     *
     * @return {@code true} if {@code chunkKey} was pinned
     */
    public boolean unpin(final long chunkKey) {
        this.candidates.remove(chunkKey);
        this.lastObservedMechanicalTotals.remove(chunkKey);
        this.lastObservedMechanicalTicks.remove(chunkKey);
        return this.pinnedChunks.remove(chunkKey) != UNSET_SENTINEL;
    }

    /**
     * Clears all tracked pins, candidates, and counter baselines and trims backing maps
     * ({@code S-002}).
     */
    public void clear() {
        this.pinnedChunks.clear();
        this.pinnedChunks.trim(INITIAL_MAP_CAPACITY);
        this.candidates.clear();
        this.candidates.trim(INITIAL_MAP_CAPACITY);
        this.lastObservedMechanicalTotals.clear();
        this.lastObservedMechanicalTotals.trim(INITIAL_MAP_CAPACITY);
        this.lastObservedMechanicalTicks.clear();
        this.lastObservedMechanicalTicks.trim(INITIAL_MAP_CAPACITY);
        this.emergencyYieldActive = false;
    }

    public int pinnedCount() {
        return this.pinnedChunks.size();
    }

    public int candidateCount() {
        return this.candidates.size();
    }

    /**
     * Creates a child evaluator inheriting active pins, qualification candidates, and mechanical
     * counter baselines across a Folia region split.
     */
    public ChunkFarmPinEvaluator copyForSplit() {
        final ChunkFarmPinEvaluator copy = new ChunkFarmPinEvaluator(this.configSupplier);
        copy.pinnedChunks.putAll(this.pinnedChunks);
        final ObjectIterator<Long2ObjectMap.Entry<QualificationWindow>> it =
            this.candidates.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            final Long2ObjectMap.Entry<QualificationWindow> entry = it.next();
            copy.candidates.put(entry.getLongKey(), entry.getValue().copy());
        }
        copy.lastObservedMechanicalTotals.putAll(this.lastObservedMechanicalTotals);
        copy.lastObservedMechanicalTicks.putAll(this.lastObservedMechanicalTicks);
        copy.emergencyYieldActive = this.emergencyYieldActive;
        return copy;
    }

    /**
     * Merges active pin timestamps, non-expired candidates, and fresher counter baselines from
     * {@code other} during a Folia region merge, enforcing {@link Config#maxPinnedChunks()}.
     */
    public void mergeFrom(final @Nullable ChunkFarmPinEvaluator other, final long currentTick) {
        if (other == null) {
            return;
        }
        this.emergencyYieldActive = this.emergencyYieldActive || other.emergencyYieldActive;
        if (other.isEmpty()) {
            return;
        }
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return;
        }
        final long safeTick = sanitizeTick(currentTick);
        final long graceTicks = cfg.pinGraceTicks();
        pruneExpired(safeTick);

        final ObjectIterator<Long2LongMap.Entry> pinIt = other.pinnedChunks.long2LongEntrySet().fastIterator();
        while (pinIt.hasNext()) {
            final Long2LongMap.Entry entry = pinIt.next();
            final long chunkKey = entry.getLongKey();
            final long otherTick = entry.getLongValue();
            if (!isWithinWindow(otherTick, safeTick, graceTicks)) {
                continue;
            }
            this.candidates.remove(chunkKey);
            final long existing = this.pinnedChunks.get(chunkKey);
            if (existing != UNSET_SENTINEL) {
                if (otherTick > existing) {
                    this.pinnedChunks.put(chunkKey, otherTick);
                }
            } else if (this.pinnedChunks.size() < cfg.maxPinnedChunks()) {
                this.pinnedChunks.put(chunkKey, otherTick);
            }
        }

        final int maxCandidates = maxCandidateEntries(cfg);
        final ObjectIterator<Long2ObjectMap.Entry<QualificationWindow>> candIt =
            other.candidates.long2ObjectEntrySet().fastIterator();
        while (candIt.hasNext()) {
            final Long2ObjectMap.Entry<QualificationWindow> entry = candIt.next();
            final long chunkKey = entry.getLongKey();
            if (this.pinnedChunks.containsKey(chunkKey)) {
                continue;
            }
            final QualificationWindow otherWin = entry.getValue();
            if (otherWin.isExpired(safeTick, cfg.qualificationWindowTicks())) {
                continue;
            }
            final QualificationWindow existingWin = this.candidates.get(chunkKey);
            if (existingWin != null) {
                if (otherWin.latestTick() > existingWin.latestTick()) {
                    this.candidates.put(chunkKey, otherWin.copy());
                }
            } else if (this.candidates.size() < maxCandidates) {
                this.candidates.put(chunkKey, otherWin.copy());
            }
        }

        final int maxBaselines = maxBaselineEntries(cfg);
        final ObjectIterator<Long2LongMap.Entry> baseIt =
            other.lastObservedMechanicalTotals.long2LongEntrySet().fastIterator();
        while (baseIt.hasNext()) {
            final Long2LongMap.Entry entry = baseIt.next();
            final long chunkKey = entry.getLongKey();
            final long otherSeenTick = other.lastObservedMechanicalTicks.get(chunkKey);
            if (otherSeenTick == UNSET_SENTINEL) {
                continue;
            }
            final long existingSeenTick = this.lastObservedMechanicalTicks.get(chunkKey);
            if (existingSeenTick != UNSET_SENTINEL) {
                if (otherSeenTick > existingSeenTick) {
                    this.lastObservedMechanicalTotals.put(chunkKey, entry.getLongValue());
                    this.lastObservedMechanicalTicks.put(chunkKey, otherSeenTick);
                }
            } else if (this.lastObservedMechanicalTotals.size() < maxBaselines) {
                this.lastObservedMechanicalTotals.put(chunkKey, entry.getLongValue());
                this.lastObservedMechanicalTicks.put(chunkKey, otherSeenTick);
            }
        }
    }

    /**
     * Merges state from {@code other} using the freshest observed tick across both evaluators.
     */
    public void mergeFrom(final @Nullable ChunkFarmPinEvaluator other) {
        if (other == null || other.isEmpty()) {
            return;
        }
        final long referenceTick = Math.max(maxTrackedTick(this), maxTrackedTick(other));
        if (referenceTick != UNSET_SENTINEL) {
            mergeFrom(other, referenceTick);
        }
    }

    private boolean isEmpty() {
        return this.pinnedChunks.isEmpty()
            && this.candidates.isEmpty()
            && this.lastObservedMechanicalTotals.isEmpty();
    }

    private QualificationWindow getOrCreateCandidate(
        final long chunkKey,
        final long safeTick,
        final Config cfg
    ) {
        QualificationWindow window = this.candidates.get(chunkKey);
        if (window != null) {
            return window;
        }
        final int maxCandidates = maxCandidateEntries(cfg);
        if (this.candidates.size() >= maxCandidates) {
            pruneStaleCandidates(safeTick, cfg.qualificationWindowTicks());
            if (this.candidates.size() >= maxCandidates) {
                evictOldestCandidate();
            }
        }
        window = new QualificationWindow(cfg.minActiveSamples());
        this.candidates.put(chunkKey, window);
        return window;
    }

    private void pruneStaleCandidates(final long safeTick, final long windowTicks) {
        if (this.candidates.isEmpty()) {
            return;
        }
        final ObjectIterator<Long2ObjectMap.Entry<QualificationWindow>> it =
            this.candidates.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            if (it.next().getValue().isExpired(safeTick, windowTicks)) {
                it.remove();
            }
        }
    }

    private void evictOldestCandidate() {
        long oldestKey = 0L;
        long oldestTick = Long.MAX_VALUE;
        boolean found = false;
        final ObjectIterator<Long2ObjectMap.Entry<QualificationWindow>> it =
            this.candidates.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            final Long2ObjectMap.Entry<QualificationWindow> entry = it.next();
            final long latest = entry.getValue().latestTick();
            if (!found || latest < oldestTick) {
                found = true;
                oldestTick = latest;
                oldestKey = entry.getLongKey();
            }
        }
        if (found) {
            this.candidates.remove(oldestKey);
        }
    }

    private void ensureBaselineCapacity(final long safeTick, final Config cfg) {
        final int maxBaselines = maxBaselineEntries(cfg);
        if (this.lastObservedMechanicalTotals.size() < maxBaselines) {
            return;
        }
        pruneStaleBaselines(safeTick, Math.max(cfg.pinGraceTicks(), cfg.qualificationWindowTicks()));
        if (this.lastObservedMechanicalTotals.size() < maxBaselines) {
            return;
        }
        // Evict oldest unprotected baseline (protecting pinned & candidate chunks; fallback to global oldest)
        long victimKey = 0L;
        long victimTick = Long.MAX_VALUE;
        boolean foundUnprotected = false;
        boolean foundAny = false;
        final ObjectIterator<Long2LongMap.Entry> it =
            this.lastObservedMechanicalTicks.long2LongEntrySet().fastIterator();
        while (it.hasNext()) {
            final Long2LongMap.Entry entry = it.next();
            final long key = entry.getLongKey();
            final long seenTick = entry.getLongValue();
            final boolean protectedKey = this.pinnedChunks.containsKey(key) || this.candidates.containsKey(key);
            if (!protectedKey) {
                if (!foundUnprotected || seenTick < victimTick) {
                    foundUnprotected = true;
                    foundAny = true;
                    victimTick = seenTick;
                    victimKey = key;
                }
            } else if (!foundUnprotected && (!foundAny || seenTick < victimTick)) {
                foundAny = true;
                victimTick = seenTick;
                victimKey = key;
            }
        }
        if (foundAny) {
            this.lastObservedMechanicalTotals.remove(victimKey);
            this.lastObservedMechanicalTicks.remove(victimKey);
        }
    }

    private void pruneStaleBaselines(final long safeTick, final long retentionTicks) {
        if (this.lastObservedMechanicalTicks.isEmpty()) {
            return;
        }
        final ObjectIterator<Long2LongMap.Entry> it =
            this.lastObservedMechanicalTicks.long2LongEntrySet().fastIterator();
        while (it.hasNext()) {
            final Long2LongMap.Entry entry = it.next();
            final long key = entry.getLongKey();
            if (this.pinnedChunks.containsKey(key) || this.candidates.containsKey(key)) {
                continue;
            }
            if (!isWithinWindow(entry.getLongValue(), safeTick, retentionTicks)) {
                it.remove();
                this.lastObservedMechanicalTotals.remove(key);
            }
        }
    }

    private static int maxCandidateEntries(final Config cfg) {
        return Math.max(MIN_CANDIDATE_CAP, cfg.maxPinnedChunks() * 4);
    }

    private static int maxBaselineEntries(final Config cfg) {
        return Math.max(MIN_BASELINE_CAP, cfg.maxPinnedChunks() * 8);
    }

    private static long maxTrackedTick(final ChunkFarmPinEvaluator evaluator) {
        long max = UNSET_SENTINEL;
        final ObjectIterator<Long2LongMap.Entry> pinIt = evaluator.pinnedChunks.long2LongEntrySet().fastIterator();
        while (pinIt.hasNext()) {
            final long tick = pinIt.next().getLongValue();
            if (tick > max) {
                max = tick;
            }
        }
        final ObjectIterator<Long2ObjectMap.Entry<QualificationWindow>> candIt =
            evaluator.candidates.long2ObjectEntrySet().fastIterator();
        while (candIt.hasNext()) {
            final long tick = candIt.next().getValue().latestTick();
            if (tick > max) {
                max = tick;
            }
        }
        final ObjectIterator<Long2LongMap.Entry> baseIt =
            evaluator.lastObservedMechanicalTicks.long2LongEntrySet().fastIterator();
        while (baseIt.hasNext()) {
            final long tick = baseIt.next().getLongValue();
            if (tick > max) {
                max = tick;
            }
        }
        return max;
    }

    private static boolean isWithinWindow(
        final long referenceTick,
        final long currentTick,
        final long windowTicks
    ) {
        if (currentTick < referenceTick) {
            return false;
        }
        final long elapsed = currentTick - referenceTick;
        return elapsed >= 0L && elapsed <= windowTicks;
    }

    private static long sanitizeTick(final long tick) {
        return tick == UNSET_SENTINEL ? UNSET_SENTINEL + 1L : tick;
    }

    /**
     * Compact fixed-size sliding window of distinct sample ticks for Rule 2 qualification.
     */
    private static final class QualificationWindow {

        private long[] sampleTicks;
        private int count;

        QualificationWindow(final int capacity) {
            this.sampleTicks = new long[Math.max(1, capacity)];
        }

        private QualificationWindow(final long[] sampleTicks, final int count) {
            this.sampleTicks = sampleTicks;
            this.count = count;
        }

        int recordSample(final long tick, final long windowTicks, final int targetSamples) {
            if (this.sampleTicks.length != targetSamples) {
                final long[] resized = new long[targetSamples];
                final int keep = Math.min(this.count, targetSamples);
                final int start = this.count - keep;
                if (keep > 0) {
                    System.arraycopy(this.sampleTicks, start, resized, 0, keep);
                }
                this.sampleTicks = resized;
                this.count = keep;
            }

            // Compact in-place, retaining only ticks within [tick - windowTicks, tick]
            int write = 0;
            boolean duplicate = false;
            for (int i = 0; i < this.count; i++) {
                final long recorded = this.sampleTicks[i];
                if (isWithinWindow(recorded, tick, windowTicks)) {
                    if (recorded == tick) {
                        duplicate = true;
                    }
                    this.sampleTicks[write++] = recorded;
                }
            }
            this.count = write;

            if (duplicate) {
                return this.count;
            }

            if (this.count == this.sampleTicks.length) {
                System.arraycopy(this.sampleTicks, 1, this.sampleTicks, 0, this.count - 1);
                this.count--;
            }
            this.sampleTicks[this.count++] = tick;
            return this.count;
        }

        boolean isExpired(final long currentTick, final long windowTicks) {
            return this.count == 0 || !isWithinWindow(this.sampleTicks[this.count - 1], currentTick, windowTicks);
        }

        long latestTick() {
            return this.count > 0 ? this.sampleTicks[this.count - 1] : UNSET_SENTINEL;
        }

        QualificationWindow copy() {
            return new QualificationWindow(Arrays.copyOf(this.sampleTicks, this.sampleTicks.length), this.count);
        }
    }
}
