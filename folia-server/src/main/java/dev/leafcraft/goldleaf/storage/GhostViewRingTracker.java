package dev.leafcraft.goldleaf.storage;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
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
    private final Long2LongOpenHashMap ghostDigests;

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
        final long rEvict = safeSim + cfg.evictMarginBeyondSim();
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
        final long rEvict = safeSim + cfg.evictMarginBeyondSim();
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
     * Records {@code chunkKey} as ghosted with its normalized {@code sectionEpochDigest} and
     * registers the viewer in the attached {@link GhostChunkInvalidationRegistry} if present.
     *
     * @return {@code true} if newly ghosted; {@code false} if already ghosted (digest refreshed)
     */
    public boolean markGhosted(final long chunkKey, final long sectionEpochDigest) {
        final long normalized = normalizeDigest(sectionEpochDigest);
        final long prev = this.ghostDigests.put(chunkKey, normalized);
        final boolean newlyGhosted = (prev == INVALIDATED_OR_ABSENT);
        if (newlyGhosted) {
            this.evictionCount++;
        }
        if (this.invalidationRegistry != null) {
            this.invalidationRegistry.registerGhost(this.viewerId, chunkKey);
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
        return this.invalidationRegistry != null
            && this.invalidationRegistry.isInvalidated(this.viewerId, chunkKey);
    }

    /**
     * Lock-free O(1) check indicating whether any ghosted chunk owned by this viewer has been
     * invalidated by a cross-region mutation and needs immediate recall ({@code S-005}).
     */
    public boolean hasAnyInvalidated() {
        return !this.ghostDigests.isEmpty()
            && this.invalidationRegistry != null
            && this.invalidationRegistry.hasAnyInvalidated(this.viewerId);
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
        final long stored = this.ghostDigests.remove(chunkKey);
        if (stored == INVALIDATED_OR_ABSENT) {
            return INVALIDATED_OR_ABSENT;
        }
        this.recallCount++;
        final boolean externallyInvalidated = this.invalidationRegistry != null
            && this.invalidationRegistry.unregisterGhostAndPollInvalidated(this.viewerId, chunkKey);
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
     * Returns {@code true} if and only if {@code recalledDigest} is valid (neither
     * {@link #INVALIDATED_OR_ABSENT} nor {@link #INVALIDATED_SENTINEL}) and matches
     * {@link #normalizeDigest(long) normalizeDigest(currentSectionEpochDigest)}, incrementing
     * {@link #resendSkippedCount()} on a match.
     */
    public boolean canSkipChunkPacketResend(final long recalledDigest, final long currentSectionEpochDigest) {
        if (recalledDigest == INVALIDATED_OR_ABSENT || recalledDigest == INVALIDATED_SENTINEL) {
            return false;
        }
        if (recalledDigest == normalizeDigest(currentSectionEpochDigest)) {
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
        if (removed == INVALIDATED_OR_ABSENT) {
            return false;
        }
        if (this.invalidationRegistry != null) {
            this.invalidationRegistry.unregisterGhost(this.viewerId, chunkKey);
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
        if (this.invalidationRegistry != null) {
            this.invalidationRegistry.unregisterViewer(this.viewerId);
        }
        return cleared;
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
