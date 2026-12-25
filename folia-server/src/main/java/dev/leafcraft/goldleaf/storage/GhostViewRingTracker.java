package dev.leafcraft.goldleaf.storage;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * Per-player tracker managing outer-ring chunks whose {@code PLAYER_TICKET} has been released
 * post-send ({@code CHUNK_TICKET_STAGE_GHOST}) while the client retains rendered geometry until the
 * chunk exits {@code broadcastMap} / {@code sendViewDistance} ({@code goldleaf-ADR-038}).
 *
 * <p>Owned exclusively by a single player's {@code PlayerChunkLoaderData} and mutated/read only on
 * that player's owning Folia region tick thread ({@code F-001}..{@code F-003}), with zero blocking
 * I/O ({@code S-005}). Cross-region mutations are observed safely through an optional
 * {@link GhostChunkInvalidationRegistry} without touching this tracker's primitive
 * {@link Long2LongOpenHashMap} from another region thread. Guarantees single
 * {@code ClientboundForgetLevelChunkPacket} emission on broadcast-view exit and leak-free cleanup
 * on disconnect, dimension change, or halo transfer ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-036, goldleaf-ADR-020
 * @trace S-001, S-002, S-004, S-005, F-001, F-002, F-003
 */
public final class GhostViewRingTracker {

    public static final int DEFAULT_EVICT_MARGIN_BEYOND_SIM = 2;
    public static final int DEFAULT_RECALL_HYSTERESIS = 1;
    public static final int DEFAULT_MAX_EVICTIONS_PER_TICK = 32;
    public static final int MAX_PRESSURE_EVICTIONS_PER_TICK = 256;
    public static final double HIGH_PRESSURE_HEAP_RATIO = 0.80D;
    public static final double CRITICAL_PRESSURE_HEAP_RATIO = 0.88D;
    public static final double DEFAULT_TRIGGER_HEAP_RATIO = 0.60D;

    /** Forward cone cosine threshold ({@code cos(60 deg) = 0.5}) for fast-movement early recall. */
    public static final double FORWARD_CONE_COS_THRESHOLD = 0.5D;

    /** Sentinel returned when a chunk is absent from the ghost set or its digest was invalidated. */
    public static final long INVALIDATED_OR_ABSENT = Long.MIN_VALUE;

    /** Internal map sentinel for a ghosted chunk whose digest was invalidated while still on client. */
    public static final long INVALIDATED_SENTINEL = Long.MIN_VALUE + 1L;

    /** Sentinel eviction sequence stamped on direct-streamed chunks never evicted from server RAM ({@code PAGER-04}). */
    public static final long NEVER_EVICTED = -1L;

    /** Bounded FIFO shadow ring capacity beyond {@code visualRadius} with O(1) index ({@code PAGER-04}). */
    public static final int SHADOW_RING_CAPACITY = 2048;
    private static final int SHADOW_RING_MASK = SHADOW_RING_CAPACITY - 1;
    private static final int SHADOW_INDEX_CAPACITY = SHADOW_RING_CAPACITY * 2;
    private static final int SHADOW_INDEX_MASK = SHADOW_INDEX_CAPACITY - 1;
    private static final int SHADOW_INDEX_REHASH_THRESHOLD = (SHADOW_INDEX_CAPACITY * 3) / 4;
    private static final int SHADOW_SLOT_EMPTY = -1;
    private static final int SHADOW_SLOT_TOMBSTONE = -2;

    private static final double REFAULT_EWMA_ALPHA = 0.25D;
    private static final double SCAN_DECAY_FACTOR = 0.90D;
    private static final double REFAULT_EXPAND_THRESHOLD = 0.18D;
    private static final double SCAN_CONTRACT_THRESHOLD = 0.08D;
    private static final int SCAN_STEPS_BEFORE_CONTRACT = 8;

    private static final long NORMALIZED_ABSENT_COLLISION = Long.MIN_VALUE + 2L;
    private static final long NORMALIZED_INVALIDATED_COLLISION = Long.MIN_VALUE + 3L;
    private static final long NULL_SECTION_TAG = 0x5555_5555_5555_5555L;
    private static final long SPLITMIX_SEED = 0x9E37_79B9_7F4A_7C15L;
    private static final double MIN_DIRECTION_LENGTH_SQUARED = 1e-12D;
    private static final int INITIAL_MAP_CAPACITY = 32;

    /**
     * Immutable validated configuration snapshot for {@link GhostViewRingTracker}.
     *
     * <p>Enabled by default ({@code enabled = true}) to pair with {@code DirectLcaVisualStreamer}
     * ({@code goldleaf-ADR-038}, {@code goldleaf-ADR-040}). Validates all distance margins,
     * hysteresis, per-tick eviction cap, and heap trigger ratio bounds ({@code S-004}).</p>
     */
    public record Config(
        boolean enabled,
        int evictMarginBeyondSim,
        int recallHysteresis,
        int maxEvictionsPerTick,
        double triggerHeapRatio
    ) {
        public Config {
            if (evictMarginBeyondSim < 1) {
                throw new IllegalArgumentException(
                    "evictMarginBeyondSim must be >= 1, got " + evictMarginBeyondSim
                );
            }
            if (recallHysteresis < 1) {
                throw new IllegalArgumentException(
                    "recallHysteresis must be >= 1, got " + recallHysteresis
                );
            }
            if (maxEvictionsPerTick < 1) {
                throw new IllegalArgumentException(
                    "maxEvictionsPerTick must be >= 1, got " + maxEvictionsPerTick
                );
            }
            if (!Double.isFinite(triggerHeapRatio) || triggerHeapRatio < 0.0D || triggerHeapRatio > 1.0D) {
                throw new IllegalArgumentException(
                    "triggerHeapRatio must be finite and in [0.0, 1.0], got " + triggerHeapRatio
                );
            }
        }

        /**
         * Returns the default configuration ({@code enabled = true}, {@code maxEvictionsPerTick = 32}).
         */
        public static Config defaults() {
            return new Config(
                true,
                DEFAULT_EVICT_MARGIN_BEYOND_SIM,
                DEFAULT_RECALL_HYSTERESIS,
                DEFAULT_MAX_EVICTIONS_PER_TICK,
                DEFAULT_TRIGGER_HEAP_RATIO
            );
        }

        /**
         * Returns the eviction radius {@code R_evict = effectiveSimDistance + evictMarginBeyondSim}.
         */
        public int evictRadius(final int effectiveSimDistance) {
            return Math.max(0, effectiveSimDistance) + this.evictMarginBeyondSim;
        }

        /**
         * Returns the recall radius {@code R_recall = max(effectiveSimDistance, R_evict - recallHysteresis)},
         * strictly less than {@link #evictRadius(int)} so border strafing never thrashes.
         */
        public int recallRadius(final int effectiveSimDistance) {
            final int safeSim = Math.max(0, effectiveSimDistance);
            final int rEvict = safeSim + this.evictMarginBeyondSim;
            return Math.max(safeSim, rEvict - this.recallHysteresis);
        }
    }

    private final Supplier<Config> configSupplier;
    private final @Nullable GhostChunkInvalidationRegistry invalidationRegistry;
    private final long viewerId;
    private java.util.concurrent.atomic.@Nullable AtomicInteger cachedPendingInvalidations;
    private final Long2LongOpenHashMap ghostDigests;
    private final Long2LongOpenHashMap ghostEvictSeqs;
    private final long[] shadowRingKeys = new long[SHADOW_RING_CAPACITY];
    private final long[] shadowRingEvictSeqs = new long[SHADOW_RING_CAPACITY];
    private final long[] shadowIndexKeys = new long[SHADOW_INDEX_CAPACITY];
    private final int[] shadowIndexSlots = new int[SHADOW_INDEX_CAPACITY];
    private int shadowRingHead;
    private int shadowRingCount;
    private int shadowIndexLiveCount;
    private int shadowIndexTombstoneCount;

    private long evictSeq;
    private double refaultPressure;
    private int effectiveEvictMargin;
    private boolean adaptiveMarginActive;
    private int consecutiveQuietSteps;
    private long refaultHitCount;
    private long directStreamedGhostCount;

    private long evictionCount;
    private long recallCount;
    private long resendSkippedCount;
    private long invalidationCount;

    public GhostViewRingTracker() {
        this(Config.defaults(), null, 0L);
    }

    public GhostViewRingTracker(final Config config) {
        this(config, null, 0L);
    }

    public GhostViewRingTracker(final Supplier<Config> configSupplier) {
        this(configSupplier, null, 0L);
    }

    public GhostViewRingTracker(
        final Config config,
        final @Nullable GhostChunkInvalidationRegistry invalidationRegistry,
        final long viewerId
    ) {
        final Config nonNull = Objects.requireNonNull(config, "config");
        this.configSupplier = () -> nonNull;
        this.invalidationRegistry = invalidationRegistry;
        this.viewerId = viewerId;
        this.ghostDigests = new Long2LongOpenHashMap(INITIAL_MAP_CAPACITY);
        this.ghostDigests.defaultReturnValue(INVALIDATED_OR_ABSENT);
        this.ghostEvictSeqs = new Long2LongOpenHashMap(INITIAL_MAP_CAPACITY);
        this.ghostEvictSeqs.defaultReturnValue(NEVER_EVICTED);
        Arrays.fill(this.shadowRingEvictSeqs, NEVER_EVICTED);
        Arrays.fill(this.shadowIndexSlots, SHADOW_SLOT_EMPTY);
        this.effectiveEvictMargin = nonNull.evictMarginBeyondSim();
    }

    public GhostViewRingTracker(
        final Supplier<Config> configSupplier,
        final @Nullable GhostChunkInvalidationRegistry invalidationRegistry,
        final long viewerId
    ) {
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
        this.invalidationRegistry = invalidationRegistry;
        this.viewerId = viewerId;
        this.ghostDigests = new Long2LongOpenHashMap(INITIAL_MAP_CAPACITY);
        this.ghostDigests.defaultReturnValue(INVALIDATED_OR_ABSENT);
        this.ghostEvictSeqs = new Long2LongOpenHashMap(INITIAL_MAP_CAPACITY);
        this.ghostEvictSeqs.defaultReturnValue(NEVER_EVICTED);
        Arrays.fill(this.shadowRingEvictSeqs, NEVER_EVICTED);
        Arrays.fill(this.shadowIndexSlots, SHADOW_SLOT_EMPTY);
        final Config initial = configSupplier.get();
        this.effectiveEvictMargin = initial != null ? initial.evictMarginBeyondSim() : DEFAULT_EVICT_MARGIN_BEYOND_SIM;
    }

    /**
     * Normalizes a computed 64-bit digest so valid digests never alias {@link #INVALIDATED_OR_ABSENT}
     * ({@code Long.MIN_VALUE}) or {@link #INVALIDATED_SENTINEL} ({@code Long.MIN_VALUE + 1L}).
     */
    public static long normalizeDigest(final long rawDigest) {
        if (rawDigest == INVALIDATED_OR_ABSENT) {
            return NORMALIZED_ABSENT_COLLISION;
        }
        if (rawDigest == INVALIDATED_SENTINEL) {
            return NORMALIZED_INVALIDATED_COLLISION;
        }
        return rawDigest;
    }

    /**
     * Returns {@code true} when {@code chunk} is non-null and every section's in-memory mutation
     * epoch ({@link LevelChunkSection#paper$getSectionEpoch()}) is {@code 0} — the signature of a
     * chunk freshly reloaded from disk with zero post-load mutations ({@code goldleaf-ADR-047}).
     */
    public static boolean areAllSectionEpochsZero(final @Nullable LevelChunk chunk) {
        if (chunk == null) {
            return false;
        }
        if (chunk.paper$getSparseDescriptor() != null) {
            final int count = chunk.paper$getSectionCountRaw();
            if (count <= 0) {
                return false;
            }
            for (int i = 0; i < count; i++) {
                if (chunk.paper$getSectionEpoch(i) != 0) {
                    return false;
                }
            }
            return true;
        }
        final LevelChunkSection[] sections = chunk.getSections();
        if (sections == null || sections.length == 0) {
            return false;
        }
        for (int i = 0; i < sections.length; i++) {
            final LevelChunkSection section = sections[i];
            if (section != null && section.paper$getSectionEpoch() != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes a deterministic, zero-allocation 64-bit SplitMix64 digest over all section epochs
     * ({@link LevelChunkSection#paper$getSectionEpoch()}) in {@code chunk}.
     *
     * @return normalized non-sentinel digest, or {@link #INVALIDATED_OR_ABSENT} if {@code chunk} or
     *         its section array is {@code null}
     */
    public static long computeSectionEpochDigest(final @Nullable LevelChunk chunk) {
        if (chunk == null) {
            return INVALIDATED_OR_ABSENT;
        }
        if (chunk.paper$getSparseDescriptor() == null) {
            return computeSectionEpochDigest(chunk.getSections());
        }
        final int count = chunk.paper$getSectionCountRaw();
        long h = mix64(SPLITMIX_SEED ^ count);
        for (int i = 0; i < count; i++) {
            final long word = (((long) i) << 32) | (chunk.paper$getSectionEpoch(i) & 0xFFFF_FFFFL);
            h = mix64(h ^ word);
        }
        return normalizeDigest(h);
    }

    /**
     * Computes a deterministic, zero-allocation 64-bit SplitMix64 digest over {@code sections}.
     */
    public static long computeSectionEpochDigest(final LevelChunkSection @Nullable [] sections) {
        if (sections == null) {
            return INVALIDATED_OR_ABSENT;
        }
        long h = mix64(SPLITMIX_SEED ^ sections.length);
        for (int i = 0; i < sections.length; i++) {
            final LevelChunkSection section = sections[i];
            final long word = section != null
                ? ((((long) i) << 32) | (section.paper$getSectionEpoch() & 0xFFFF_FFFFL))
                : ((((long) i) << 32) ^ NULL_SECTION_TAG);
            h = mix64(h ^ word);
        }
        return normalizeDigest(h);
    }

    /**
     * Computes a deterministic, zero-allocation 64-bit SplitMix64 digest over raw section epoch
     * integers.
     */
    public static long computeSectionEpochDigest(final int @Nullable [] sectionEpochs) {
        if (sectionEpochs == null) {
            return INVALIDATED_OR_ABSENT;
        }
        long h = mix64(SPLITMIX_SEED ^ sectionEpochs.length);
        for (int i = 0; i < sectionEpochs.length; i++) {
            final long word = (((long) i) << 32) | (sectionEpochs[i] & 0xFFFF_FFFFL);
            h = mix64(h ^ word);
        }
        return normalizeDigest(h);
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    public Config currentConfig() {
        final Config cfg = this.configSupplier.get();
        return cfg != null ? cfg : Config.defaults();
    }

    public long viewerId() {
        return this.viewerId;
    }

    /**
     * Evaluates whether a sent outer-ring chunk at signed offset {@code (dx, dz)} from the player
     * may safely release its {@code PLAYER_TICKET} and transition to ghost state.
     *
     * <p>Returns {@code true} only when enabled, heap pressure meets or exceeds
     * {@link Config#triggerHeapRatio()} (with finite telemetry), no external non-player tickets pin
     * the chunk, the chunk is clean ({@code !isUnsaved}), per-tick eviction budget remains, and
     * Chebyshev distance strictly exceeds {@code effectiveSimDistance + evictMarginBeyondSim}.</p>
     */
    public boolean shouldEvictToGhost(
        final int dx,
        final int dz,
        final int effectiveSimDistance,
        final double heapUsedRatio,
        final boolean hasNonPlayerTickets,
        final boolean isUnsaved,
        final int evictionsThisTick
    ) {
        return shouldEvictToGhost(
            dx,
            dz,
            effectiveSimDistance,
            heapUsedRatio,
            hasNonPlayerTickets,
            isUnsaved,
            false,
            evictionsThisTick
        );
    }

    /**
     * Resolves the effective per-tick eviction cap, scaling upward under high tenured heap
     * pressure so {@code O(1)} outer-ring ticket release outpaces background chunk generation
     * even if G1GC pauses briefly lower tick rate ({@code goldleaf-ADR-038}, {@code S-002}).
     */
    public static int effectiveMaxEvictionsPerTick(final Config cfg, final double heapUsedRatio) {
        final int base = cfg.maxEvictionsPerTick();
        if (!Double.isFinite(heapUsedRatio) || heapUsedRatio < HIGH_PRESSURE_HEAP_RATIO) {
            return base;
        }
        final int mult = heapUsedRatio >= CRITICAL_PRESSURE_HEAP_RATIO ? 8 : 4;
        final long scaled = (long) base * mult;
        return (int) Math.min(Math.max(base, MAX_PRESSURE_EVICTIONS_PER_TICK), scaled);
    }

    /**
     * Evaluates whether a sent outer-ring chunk at signed offset {@code (dx, dz)} from the player
     * may safely release its {@code PLAYER_TICKET} and transition to ghost state, allowing freshly
     * generated untouched outer-ring chunks to flush once off-tick via zero-copy {@code .lca}
     * unload without retaining hydrated {@code LevelChunk} memory until periodic autosave
     * ({@code goldleaf-ADR-038}, {@code goldleaf-ADR-040}, {@code S-001}, {@code S-002}).
     */
    public boolean shouldEvictToGhost(
        final int dx,
        final int dz,
        final int effectiveSimDistance,
        final double heapUsedRatio,
        final boolean hasNonPlayerTickets,
        final boolean isUnsaved,
        final boolean isFreshUntouchedOuterChunk,
        final int evictionsThisTick
    ) {
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return false;
        }
        if (hasNonPlayerTickets) {
            return false;
        }
        final int effectiveMax = effectiveMaxEvictionsPerTick(cfg, heapUsedRatio);
        if (evictionsThisTick < 0 || evictionsThisTick >= effectiveMax) {
            return false;
        }
        final long safeSim = Math.max(0, effectiveSimDistance);
        final long margin = this.adaptiveMarginActive ? Math.max(1, this.effectiveEvictMargin) : cfg.evictMarginBeyondSim();
        final long rEvict = safeSim + margin;
        final long chebyshevDistance = Math.max(Math.abs((long) dx), Math.abs((long) dz));
        if (chebyshevDistance <= rEvict) {
            return false;
        }
        if (isFreshUntouchedOuterChunk) {
            return true;
        }
        if (isUnsaved) {
            return false;
        }
        return Double.isFinite(heapUsedRatio) && heapUsedRatio >= cfg.triggerHeapRatio();
    }

    /**
     * Evaluates whether a ghosted chunk at signed offset {@code (dx, dz)} relative to the player
     * must be recalled back to an active {@code PLAYER_TICKET}.
     *
     * <p>Recalls unconditionally when Chebyshev distance {@code d <= R_recall}, or proactively when
     * {@code movingFast} and {@code d <= R_evict} inside the forward velocity cone
     * ({@code cos(theta) >= 0.5}). Non-finite or near-zero heading vectors fail closed to the
     * symmetric {@code R_recall} ring.</p>
     */
    public boolean shouldRecallFromGhost(
        final int dx,
        final int dz,
        final int effectiveSimDistance,
        final double dirX,
        final double dirZ,
        final boolean movingFast
    ) {
        final Config cfg = currentConfig();
        final long safeSim = Math.max(0, effectiveSimDistance);
        final long margin = this.adaptiveMarginActive ? Math.max(1, this.effectiveEvictMargin) : cfg.evictMarginBeyondSim();
        final long rEvict = safeSim + margin;
        final long rRecall = Math.max(safeSim, rEvict - cfg.recallHysteresis());
        final long chebyshevDistance = Math.max(Math.abs((long) dx), Math.abs((long) dz));
        if (chebyshevDistance <= rRecall) {
            return true;
        }
        if (!movingFast || chebyshevDistance > rEvict) {
            return false;
        }
        if (!Double.isFinite(dirX) || !Double.isFinite(dirZ)) {
            return false;
        }
        final double dirLenSq = (dirX * dirX) + (dirZ * dirZ);
        if (!Double.isFinite(dirLenSq) || dirLenSq <= MIN_DIRECTION_LENGTH_SQUARED) {
            return false;
        }
        final double chunkLenSq = ((double) dx * (double) dx) + ((double) dz * (double) dz);
        if (chunkLenSq <= 0.0D) {
            return true;
        }
        final double dot = ((double) dx * dirX) + ((double) dz * dirZ);
        if (!Double.isFinite(dot) || dot <= 0.0D) {
            return false;
        }
        final double normalizedDot = dot / (Math.sqrt(dirLenSq) * Math.sqrt(chunkLenSq));
        return Double.isFinite(normalizedDot) && normalizedDot >= FORWARD_CONE_COS_THRESHOLD;
    }

    /**
     * Records {@code chunkKey} as ghosted after a server chunk eviction, incrementing the monotonic
     * {@code evictSeq} counter ({@code goldleaf-ADR-047} {@code PAGER-04}).
     *
     * @return {@code true} if newly ghosted; {@code false} if already ghosted (digest refreshed)
     */
    public boolean markGhosted(final long chunkKey, final long sectionEpochDigest) {
        return markGhosted(chunkKey, sectionEpochDigest, true);
    }

    /**
     * Records a zero-hydration direct-streamed chunk ({@code DIRECT_IO_INFLIGHT -> GHOST_DIGEST})
     * with {@code evictSeq = NEVER_EVICTED} without advancing {@code evictSeq}, preventing fresh
     * streaming terrain from falsely triggering short refault distances ({@code PAGER-04}).
     */
    public boolean markDirectStreamedGhosted(final long chunkKey, final long sectionEpochDigest) {
        return markGhosted(chunkKey, sectionEpochDigest, false);
    }

    /**
     * Records {@code chunkKey} as ghosted with its normalized {@code sectionEpochDigest}, stamping
     * monotonic {@code evictSeq} strictly when {@code fromServerEviction == true} ({@code PAGER-04}).
     */
    public boolean markGhosted(
        final long chunkKey,
        final long sectionEpochDigest,
        final boolean fromServerEviction
    ) {
        final long normalized = normalizeDigest(sectionEpochDigest);
        final long prev = this.ghostDigests.put(chunkKey, normalized);
        final boolean newlyGhosted = (prev == INVALIDATED_OR_ABSENT);
        if (fromServerEviction) {
            if (newlyGhosted) {
                this.evictionCount++;
            }
            this.evictSeq++;
            this.ghostEvictSeqs.put(chunkKey, this.evictSeq);
        } else {
            if (newlyGhosted) {
                this.directStreamedGhostCount++;
            }
            this.ghostEvictSeqs.put(chunkKey, NEVER_EVICTED);
        }
        if (this.invalidationRegistry != null) {
            this.cachedPendingInvalidations = this.invalidationRegistry.registerGhostAndGetCounter(this.viewerId, chunkKey);
        }
        return newlyGhosted;
    }

    /**
     * Returns {@code true} if {@code chunkKey} is currently in this viewer's ghost view ring.
     */
    public boolean isGhosted(final long chunkKey) {
        return this.ghostDigests.containsKey(chunkKey);
    }

    /**
     * Returns {@code true} if {@code chunkKey} is currently ghosted and has been invalidated locally
     * or by a cross-region chunk mutation in {@link GhostChunkInvalidationRegistry}
     * ({@code goldleaf-ADR-038}, {@code goldleaf-ADR-040}, {@code S-005}).
     */
    public boolean isInvalidated(final long chunkKey) {
        final long stored = this.ghostDigests.get(chunkKey);
        if (stored == INVALIDATED_OR_ABSENT) {
            return false;
        }
        if (stored == INVALIDATED_SENTINEL) {
            return true;
        }
        if (!this.hasAnyInvalidated()) {
            return false;
        }
        return this.invalidationRegistry != null
            && this.invalidationRegistry.isInvalidated(this.viewerId, chunkKey);
    }

    /**
     * Lock-free O(1) check indicating whether any ghosted chunk owned by this viewer has been
     * invalidated by a cross-region mutation and needs immediate recall ({@code S-005}).
     */
    public boolean hasAnyInvalidated() {
        if (this.ghostDigests.isEmpty() || this.invalidationRegistry == null) {
            return false;
        }
        final java.util.concurrent.atomic.AtomicInteger counter = this.cachedPendingInvalidations;
        if (counter != null) {
            return counter.get() > 0;
        }
        return this.invalidationRegistry.hasAnyInvalidated(this.viewerId);
    }

    /**
     * Removes {@code chunkKey} from the ghost ring (and unregisters from the attached
     * {@link GhostChunkInvalidationRegistry} if present) when recalling the chunk.
     *
     * @return the stored normalized {@code sectionEpochDigest} if still valid, or
     *         {@link #INVALIDATED_OR_ABSENT} ({@code Long.MIN_VALUE}) if the chunk was not ghosted
     *         or was invalidated locally or by a cross-viewer mutation
     */
    public long pollRecallDigest(final long chunkKey) {
        return pollRecallDigest(chunkKey, 0, currentConfig().evictMarginBeyondSim(), 0.0D);
    }

    /**
     * Removes {@code chunkKey} from the ghost ring and updates refault-distance adaptive eviction
     * telemetry ({@code goldleaf-ADR-047} {@code PAGER-04}).
     *
     * @param activeWorkingSetChunks Chebyshev active set size {@code (2 * (sim + margin) + 1)^2}
     *                               (pass {@code <= 0} to skip adaptive margin updates)
     * @param maxEvictMargin         upper bound {@code max(1, visualRadius - simRadius)}
     * @param heapUsedRatio          current tenured heap occupancy ratio in {@code [0.0, 1.0]}
     */
    public long pollRecallDigest(
        final long chunkKey,
        final int activeWorkingSetChunks,
        final int maxEvictMargin,
        final double heapUsedRatio
    ) {
        final long stored = this.ghostDigests.remove(chunkKey);
        final long recordedEvictSeq = this.ghostEvictSeqs.remove(chunkKey);
        if (stored == INVALIDATED_OR_ABSENT) {
            if (activeWorkingSetChunks > 0) {
                recordShadowRefaultCheck(chunkKey, activeWorkingSetChunks, maxEvictMargin, heapUsedRatio);
            }
            return INVALIDATED_OR_ABSENT;
        }
        this.recallCount++;
        if (activeWorkingSetChunks > 0 && recordedEvictSeq != NEVER_EVICTED) {
            applyRefaultSample(this.evictSeq - recordedEvictSeq, activeWorkingSetChunks, maxEvictMargin, heapUsedRatio);
        }
        final boolean externallyInvalidated = this.invalidationRegistry != null
            && this.invalidationRegistry.unregisterGhostAndPollInvalidated(this.viewerId, chunkKey);
        if (this.ghostDigests.isEmpty()) {
            this.cachedPendingInvalidations = null;
        }
        if (stored == INVALIDATED_SENTINEL) {
            return INVALIDATED_OR_ABSENT;
        }
        if (externallyInvalidated) {
            this.invalidationCount++;
            return INVALIDATED_OR_ABSENT;
        }
        return stored;
    }

    /**
     * Checks whether {@code chunkKey} re-entered from the bounded beyond-visual shadow ring
     * ({@value #SHADOW_RING_CAPACITY} entries) and updates refault pressure if found ({@code PAGER-04}).
     */
    public boolean recordShadowRefaultCheck(
        final long chunkKey,
        final int activeWorkingSetChunks,
        final int maxEvictMargin,
        final double heapUsedRatio
    ) {
        final long shadowSeq = removeFromShadowRing(chunkKey);
        if (shadowSeq == NEVER_EVICTED) {
            return false;
        }
        if (activeWorkingSetChunks > 0) {
            applyRefaultSample(this.evictSeq - shadowSeq, activeWorkingSetChunks, maxEvictMargin, heapUsedRatio);
        }
        return true;
    }

    /**
     * Advances the monotonic anti-stall decay cadence on a player chunk-step or fixed tick window
     * without refaults, contracting {@link #effectiveEvictMargin()} back toward {@code 1} during
     * straight-line exploration scans even when outer evictions have frozen ({@code PAGER-04}).
     */
    public void onChunkTravelStep(final int maxEvictMargin, final double heapUsedRatio) {
        this.adaptiveMarginActive = true;
        this.refaultPressure *= SCAN_DECAY_FACTOR;
        if (this.refaultPressure < 1e-4D) {
            this.refaultPressure = 0.0D;
        }
        this.consecutiveQuietSteps++;
        final int safeMax = Math.max(1, maxEvictMargin);
        final int heapCeiling = Double.isFinite(heapUsedRatio) && heapUsedRatio >= HIGH_PRESSURE_HEAP_RATIO
            ? Math.min(safeMax, Math.max(1, currentConfig().evictMarginBeyondSim()))
            : safeMax;
        if (this.effectiveEvictMargin > heapCeiling) {
            this.effectiveEvictMargin = heapCeiling;
        }
        if (this.refaultPressure <= SCAN_CONTRACT_THRESHOLD
            && this.consecutiveQuietSteps >= SCAN_STEPS_BEFORE_CONTRACT
            && this.effectiveEvictMargin > 1) {
            this.effectiveEvictMargin--;
            this.consecutiveQuietSteps = 0;
        }
    }

    private void applyRefaultSample(
        final long refaultDistance,
        final int activeWorkingSetChunks,
        final int maxEvictMargin,
        final double heapUsedRatio
    ) {
        this.adaptiveMarginActive = true;
        final int safeMax = Math.max(1, maxEvictMargin);
        final boolean shortRefault = refaultDistance >= 0L && refaultDistance <= activeWorkingSetChunks;
        if (shortRefault) {
            this.refaultHitCount++;
            this.consecutiveQuietSteps = 0;
            this.refaultPressure = this.refaultPressure + REFAULT_EWMA_ALPHA * (1.0D - this.refaultPressure);
            final boolean heapSafe = !Double.isFinite(heapUsedRatio) || heapUsedRatio < HIGH_PRESSURE_HEAP_RATIO;
            if (heapSafe && this.refaultPressure >= REFAULT_EXPAND_THRESHOLD && this.effectiveEvictMargin < safeMax) {
                this.effectiveEvictMargin++;
            }
        } else {
            this.refaultPressure *= SCAN_DECAY_FACTOR;
            this.consecutiveQuietSteps++;
            if (this.refaultPressure <= SCAN_CONTRACT_THRESHOLD
                && this.consecutiveQuietSteps >= SCAN_STEPS_BEFORE_CONTRACT
                && this.effectiveEvictMargin > 1) {
                this.effectiveEvictMargin--;
                this.consecutiveQuietSteps = 0;
            }
        }
        if (Double.isFinite(heapUsedRatio) && heapUsedRatio >= CRITICAL_PRESSURE_HEAP_RATIO) {
            this.effectiveEvictMargin = 1;
        } else if (this.effectiveEvictMargin > safeMax) {
            this.effectiveEvictMargin = safeMax;
        }
    }

    private void recordInShadowRing(final long chunkKey, final long recordedEvictSeq) {
        if (recordedEvictSeq == NEVER_EVICTED) {
            return;
        }
        final int idx = this.shadowRingHead;
        if (this.shadowRingCount == SHADOW_RING_CAPACITY && this.shadowRingEvictSeqs[idx] != NEVER_EVICTED) {
            removeShadowIndexIfSlotMatches(this.shadowRingKeys[idx], idx);
            this.shadowRingEvictSeqs[idx] = NEVER_EVICTED;
        }
        this.shadowRingKeys[idx] = chunkKey;
        this.shadowRingEvictSeqs[idx] = recordedEvictSeq;
        this.shadowRingHead = (idx + 1) & SHADOW_RING_MASK;
        if (this.shadowRingCount < SHADOW_RING_CAPACITY) {
            this.shadowRingCount++;
        }
        putShadowIndex(chunkKey, idx);
    }

    private long removeFromShadowRing(final long chunkKey) {
        if (this.shadowIndexLiveCount == 0) {
            return NEVER_EVICTED;
        }
        int pos = shadowHash(chunkKey);
        for (int probe = 0; probe < SHADOW_INDEX_CAPACITY; probe++) {
            final int slot = this.shadowIndexSlots[pos];
            if (slot == SHADOW_SLOT_EMPTY) {
                return NEVER_EVICTED;
            }
            if (slot >= 0 && this.shadowIndexKeys[pos] == chunkKey) {
                final long seq = this.shadowRingEvictSeqs[slot];
                this.shadowRingEvictSeqs[slot] = NEVER_EVICTED;
                this.shadowIndexSlots[pos] = SHADOW_SLOT_TOMBSTONE;
                this.shadowIndexLiveCount--;
                this.shadowIndexTombstoneCount++;
                return seq;
            }
            pos = (pos + 1) & SHADOW_INDEX_MASK;
        }
        return NEVER_EVICTED;
    }

    private void putShadowIndex(final long chunkKey, final int ringSlot) {
        if (this.shadowIndexLiveCount + this.shadowIndexTombstoneCount >= SHADOW_INDEX_REHASH_THRESHOLD) {
            rehashShadowIndex();
        }
        int pos = shadowHash(chunkKey);
        int firstTombstone = -1;
        for (int probe = 0; probe < SHADOW_INDEX_CAPACITY; probe++) {
            final int slot = this.shadowIndexSlots[pos];
            if (slot == SHADOW_SLOT_EMPTY) {
                final int insertPos = firstTombstone >= 0 ? firstTombstone : pos;
                if (firstTombstone >= 0) {
                    this.shadowIndexTombstoneCount--;
                }
                this.shadowIndexKeys[insertPos] = chunkKey;
                this.shadowIndexSlots[insertPos] = ringSlot;
                this.shadowIndexLiveCount++;
                return;
            }
            if (slot == SHADOW_SLOT_TOMBSTONE) {
                if (firstTombstone < 0) {
                    firstTombstone = pos;
                }
            } else if (this.shadowIndexKeys[pos] == chunkKey) {
                if (slot != ringSlot) {
                    this.shadowRingEvictSeqs[slot] = NEVER_EVICTED;
                }
                this.shadowIndexSlots[pos] = ringSlot;
                return;
            }
            pos = (pos + 1) & SHADOW_INDEX_MASK;
        }
        rehashShadowIndex();
        putShadowIndex(chunkKey, ringSlot);
    }

    private void removeShadowIndexIfSlotMatches(final long chunkKey, final int expectedSlot) {
        int pos = shadowHash(chunkKey);
        for (int probe = 0; probe < SHADOW_INDEX_CAPACITY; probe++) {
            final int slot = this.shadowIndexSlots[pos];
            if (slot == SHADOW_SLOT_EMPTY) {
                return;
            }
            if (slot >= 0 && this.shadowIndexKeys[pos] == chunkKey) {
                if (slot == expectedSlot) {
                    this.shadowIndexSlots[pos] = SHADOW_SLOT_TOMBSTONE;
                    this.shadowIndexLiveCount--;
                    this.shadowIndexTombstoneCount++;
                }
                return;
            }
            pos = (pos + 1) & SHADOW_INDEX_MASK;
        }
    }

    private void rehashShadowIndex() {
        Arrays.fill(this.shadowIndexSlots, SHADOW_SLOT_EMPTY);
        this.shadowIndexLiveCount = 0;
        this.shadowIndexTombstoneCount = 0;
        for (int slot = 0; slot < SHADOW_RING_CAPACITY; slot++) {
            if (this.shadowRingEvictSeqs[slot] == NEVER_EVICTED) {
                continue;
            }
            final long key = this.shadowRingKeys[slot];
            int pos = shadowHash(key);
            while (this.shadowIndexSlots[pos] != SHADOW_SLOT_EMPTY) {
                pos = (pos + 1) & SHADOW_INDEX_MASK;
            }
            this.shadowIndexKeys[pos] = key;
            this.shadowIndexSlots[pos] = slot;
            this.shadowIndexLiveCount++;
        }
    }

    private static int shadowHash(final long key) {
        long z = (key ^ (key >>> 33)) * 0xFF51_AFD7_ED55_8CCDL;
        z = (z ^ (z >>> 33)) * 0xC4CE_B9FE_1A85_EC53L;
        return (int) (z ^ (z >>> 33)) & SHADOW_INDEX_MASK;
    }

    /**
     * Returns {@code true} if and only if {@code recalledDigest} is valid (neither
     * {@link #INVALIDATED_OR_ABSENT} nor {@link #INVALIDATED_SENTINEL}) and matches
     * {@link #normalizeDigest(long) normalizeDigest(currentSectionEpochDigest)}, incrementing
     * {@link #resendSkippedCount()} on a match.
     */
    public boolean canSkipChunkPacketResend(final long recalledDigest, final long currentSectionEpochDigest) {
        return canSkipChunkPacketResend(recalledDigest, currentSectionEpochDigest, false);
    }

    /**
     * Returns {@code true} if {@code recalledDigest} is valid (not invalidated while ghosted in
     * {@link GhostChunkInvalidationRegistry}) and either matches
     * {@link #normalizeDigest(long) normalizeDigest(currentSectionEpochDigest)} directly or the
     * recalled chunk is a clean disk-reloaded chunk with all-zero post-load section epochs
     * ({@code cleanDiskReloadWithZeroEpochs == true}, since in-memory section epochs reset to 0 on
     * `.lca` reload while {@link GhostChunkInvalidationRegistry} already tracks every mutation
     * while ghosted; {@code goldleaf-ADR-047}, {@code S-001}, {@code S-004}).
     */
    public boolean canSkipChunkPacketResend(
        final long recalledDigest,
        final long currentSectionEpochDigest,
        final boolean cleanDiskReloadWithZeroEpochs
    ) {
        if (recalledDigest == INVALIDATED_OR_ABSENT || recalledDigest == INVALIDATED_SENTINEL) {
            return false;
        }
        if (recalledDigest == normalizeDigest(currentSectionEpochDigest) || cleanDiskReloadWithZeroEpochs) {
            this.resendSkippedCount++;
            return true;
        }
        return false;
    }

    /**
     * Marks an existing ghosted chunk's digest stale ({@link #INVALIDATED_SENTINEL}) while keeping
     * the chunk in the ghost set so {@link #onLeaveBroadcastView(long)} still emits a forget packet
     * and recall forces a full chunk packet resend.
     *
     * @return {@code true} if the chunk was ghosted with a valid digest and transitioned to stale;
     *         {@code false} if absent or already invalidated
     */
    public boolean invalidateDigest(final long chunkKey) {
        final long prev = this.ghostDigests.get(chunkKey);
        if (prev == INVALIDATED_OR_ABSENT || prev == INVALIDATED_SENTINEL) {
            return false;
        }
        this.ghostDigests.put(chunkKey, INVALIDATED_SENTINEL);
        this.invalidationCount++;
        return true;
    }

    /**
     * Removes {@code chunkKey} from the ghost set (and unregisters from the attached
     * {@link GhostChunkInvalidationRegistry} if present) when the chunk exits {@code broadcastMap}.
     *
     * @return {@code true} if the chunk was ghosted (caller must emit one
     *         {@code ClientboundForgetLevelChunkPacket}); {@code false} if not ghosted, preventing
     *         duplicate forget packets or double ticket release ({@code S-002})
     */
    public boolean onLeaveBroadcastView(final long chunkKey) {
        final long removed = this.ghostDigests.remove(chunkKey);
        final long recordedEvictSeq = this.ghostEvictSeqs.remove(chunkKey);
        if (removed == INVALIDATED_OR_ABSENT) {
            return false;
        }
        if (recordedEvictSeq != NEVER_EVICTED) {
            recordInShadowRing(chunkKey, recordedEvictSeq);
        }
        if (this.invalidationRegistry != null) {
            this.invalidationRegistry.unregisterGhost(this.viewerId, chunkKey);
            if (this.ghostDigests.isEmpty()) {
                this.cachedPendingInvalidations = null;
            }
        }
        return true;
    }

    /**
     * Invokes {@code consumer} for every chunk key currently in the ghost set without allocating.
     */
    public void forEachGhostedChunk(final LongConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        if (this.ghostDigests.isEmpty()) {
            return;
        }
        final var it = this.ghostDigests.keySet().iterator();
        while (it.hasNext()) {
            consumer.accept(it.nextLong());
        }
    }

    /**
     * Clears all ghosted chunks and unregisters this viewer from the attached
     * {@link GhostChunkInvalidationRegistry} on disconnect, dimension change, or halo transfer
     * ({@code S-002}).
     *
     * @return number of ghosted chunks cleared
     */
    public int clearAll() {
        final int cleared = this.ghostDigests.size();
        this.ghostDigests.clear();
        this.ghostDigests.trim(INITIAL_MAP_CAPACITY);
        this.ghostEvictSeqs.clear();
        this.ghostEvictSeqs.trim(INITIAL_MAP_CAPACITY);
        this.shadowRingHead = 0;
        this.shadowRingCount = 0;
        this.shadowIndexLiveCount = 0;
        this.shadowIndexTombstoneCount = 0;
        Arrays.fill(this.shadowRingEvictSeqs, NEVER_EVICTED);
        Arrays.fill(this.shadowIndexSlots, SHADOW_SLOT_EMPTY);
        if (this.invalidationRegistry != null) {
            this.invalidationRegistry.unregisterViewer(this.viewerId);
        }
        this.cachedPendingInvalidations = null;
        return cleared;
    }

    public long currentEvictSeq() {
        return this.evictSeq;
    }

    public double refaultPressure() {
        return this.refaultPressure;
    }

    public int effectiveEvictMargin() {
        return this.effectiveEvictMargin;
    }

    public int shadowRingCount() {
        return this.shadowRingCount;
    }

    public long refaultHitCount() {
        return this.refaultHitCount;
    }

    public long directStreamedGhostCount() {
        return this.directStreamedGhostCount;
    }

    public int ghostedCount() {
        return this.ghostDigests.size();
    }

    public long evictionCount() {
        return this.evictionCount;
    }

    public long recallCount() {
        return this.recallCount;
    }

    public long resendSkippedCount() {
        return this.resendSkippedCount;
    }

    public long invalidationCount() {
        return this.invalidationCount;
    }
}
