package dev.leafcraft.goldleaf.storage;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe, non-blocking cross-region registry tracking which viewers currently hold a chunk in
 * ghost view-ring state and propagating chunk mutations across Folia regions without mutating any
 * viewer's region-owned {@link GhostViewRingTracker} ({@code goldleaf-ADR-038}).
 *
 * <p>Region threads mutating a chunk invoke {@link #onChunkMutated(long)} via a lock-free fast path
 * that returns immediately when zero viewers hold the chunk in ghost state ({@code S-005},
 * {@code F-001}..{@code F-003}). Viewers consume invalidation flags synchronously on their own
 * owning region tick thread during recall. Removing the last viewer for a chunk or unregistering a
 * viewer removes empty entries completely so no per-chunk or per-viewer state leaks
 * ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-036
 * @trace S-002, S-004, S-005, F-001, F-002, F-003
 */
public final class GhostChunkInvalidationRegistry {

    private static final GhostChunkInvalidationRegistry GLOBAL = new GhostChunkInvalidationRegistry();
    private static final ConcurrentHashMap<String, GhostChunkInvalidationRegistry> BY_DIMENSION =
        new ConcurrentHashMap<>();

    private final ConcurrentHashMap<Long, ChunkGhostState> trackedChunks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ViewerGhostState> trackedViewers = new ConcurrentHashMap<>();
    private final AtomicInteger trackedChunkEntries = new AtomicInteger();
    private final AtomicInteger trackedViewerEntries = new AtomicInteger();
    private final LongAdder totalMutationSignals = new LongAdder();
    private final LongAdder totalInvalidations = new LongAdder();

    private static final class ChunkGhostState {
        final AtomicLong mutationEpoch = new AtomicLong();
        final ConcurrentHashMap<Long, AtomicBoolean> viewers = new ConcurrentHashMap<>();
    }

    private static final class ViewerGhostState {
        final Set<Long> chunks = ConcurrentHashMap.newKeySet();
        final AtomicInteger pendingInvalidations = new AtomicInteger();
    }

    /**
     * Returns the process-wide shared registry instance (legacy fallback).
     */
    public static GhostChunkInvalidationRegistry global() {
        return GLOBAL;
    }

    /**
     * Returns the strictly per-dimension registry for {@code dimensionKey}
     * ({@code goldleaf-ADR-047} {@code PAGER-05}) so identical {@code (chunkX, chunkZ)} coordinates
     * across Overworld, Nether, End, and custom dimensions never collide.
     */
    public static GhostChunkInvalidationRegistry forDimension(final String dimensionKey) {
        if (dimensionKey == null || dimensionKey.isEmpty()) {
            return GLOBAL;
        }
        return BY_DIMENSION.computeIfAbsent(dimensionKey, ignored -> new GhostChunkInvalidationRegistry());
    }

    /**
     * Removes and clears the per-dimension registry when a dimension unloads ({@code S-002}).
     */
    public static void removeDimension(final String dimensionKey) {
        if (dimensionKey == null || dimensionKey.isEmpty()) {
            return;
        }
        final GhostChunkInvalidationRegistry removed = BY_DIMENSION.remove(dimensionKey);
        if (removed != null) {
            removed.clear();
        }
    }

    /**
     * Returns the number of currently registered per-dimension invalidation registries.
     */
    public static int trackedDimensionCount() {
        return BY_DIMENSION.size();
    }

    /**
     * Creates an isolated registry instance (e.g., per-world or per-test).
     */
    public GhostChunkInvalidationRegistry() {
    }

    /**
     * Registers {@code (viewerId, chunkKey)} as actively ghosted with a fresh valid digest flag.
     * Re-registering an existing pair resets its invalidation flag to {@code false}.
     */
    public void registerGhost(final long viewerId, final long chunkKey) {
        registerGhostAndGetCounter(viewerId, chunkKey);
    }

    /**
     * Registers {@code (viewerId, chunkKey)} and returns the viewer's lock-free
     * {@code pendingInvalidations} counter for direct {@code O(1)} polling without boxing or
     * map lookups ({@code S-005}).
     */
    public AtomicInteger registerGhostAndGetCounter(final long viewerId, final long chunkKey) {
        final Long viewerBox = Long.valueOf(viewerId);
        final Long chunkBox = Long.valueOf(chunkKey);
        final AtomicInteger[] counterRef = new AtomicInteger[1];
        // Lock hierarchy: trackedViewers -> trackedChunks (never reversed) to prevent deadlock and orphans.
        this.trackedViewers.compute(viewerBox, (v, existingViewer) -> {
            final ViewerGhostState viewerState;
            if (existingViewer != null) {
                viewerState = existingViewer;
            } else {
                viewerState = new ViewerGhostState();
                this.trackedViewerEntries.incrementAndGet();
            }
            counterRef[0] = viewerState.pendingInvalidations;
            viewerState.chunks.add(chunkBox);
            this.trackedChunks.compute(chunkBox, (k, state) -> {
                final ChunkGhostState target;
                if (state != null) {
                    target = state;
                } else {
                    target = new ChunkGhostState();
                    this.trackedChunkEntries.incrementAndGet();
                }
                final AtomicBoolean prev = target.viewers.put(viewerBox, new AtomicBoolean(false));
                if (prev != null && prev.get()) {
                    decrementClamped(viewerState.pendingInvalidations);
                }
                return target;
            });
            return viewerState;
        });
        return counterRef[0];
    }

    /**
     * Unregisters {@code (viewerId, chunkKey)} and removes empty chunk/viewer buckets immediately
     * ({@code S-002}).
     *
     * @return {@code true} if the pair was registered; {@code false} otherwise
     */
    public boolean unregisterGhost(final long viewerId, final long chunkKey) {
        final Long viewerBox = Long.valueOf(viewerId);
        final Long chunkBox = Long.valueOf(chunkKey);
        final boolean[] removed = new boolean[1];
        final boolean[] wasInvalidated = new boolean[1];
        this.trackedViewers.computeIfPresent(viewerBox, (v, viewerState) -> {
            if (viewerState.chunks.remove(chunkBox)) {
                removed[0] = true;
                removeViewerFromChunk(viewerBox, chunkBox, wasInvalidated);
                if (wasInvalidated[0]) {
                    decrementClamped(viewerState.pendingInvalidations);
                }
            }
            if (viewerState.chunks.isEmpty()) {
                decrementClamped(this.trackedViewerEntries);
                return null;
            }
            return viewerState;
        });
        return removed[0];
    }

    /**
     * Atomically unregisters {@code (viewerId, chunkKey)} and returns {@code true} if and only if
     * the pair was registered and had been invalidated by {@link #onChunkMutated(long)}.
     */
    public boolean unregisterGhostAndPollInvalidated(final long viewerId, final long chunkKey) {
        final Long viewerBox = Long.valueOf(viewerId);
        final Long chunkBox = Long.valueOf(chunkKey);
        final boolean[] wasInvalidated = new boolean[1];
        this.trackedViewers.computeIfPresent(viewerBox, (v, viewerState) -> {
            if (viewerState.chunks.remove(chunkBox)) {
                removeViewerFromChunk(viewerBox, chunkBox, wasInvalidated);
                if (wasInvalidated[0]) {
                    decrementClamped(viewerState.pendingInvalidations);
                }
            }
            if (viewerState.chunks.isEmpty()) {
                decrementClamped(this.trackedViewerEntries);
                return null;
            }
            return viewerState;
        });
        return wasInvalidated[0];
    }

    /**
     * Unregisters all ghosted chunks held by {@code viewerId} (e.g., on disconnect, dimension
     * change, or halo transfer) and deletes every chunk entry whose last viewer was removed
     * ({@code S-002}).
     *
     * @return number of chunk registrations removed for {@code viewerId}
     */
    public int unregisterViewer(final long viewerId) {
        final Long viewerBox = Long.valueOf(viewerId);
        final int[] removedCount = new int[1];
        this.trackedViewers.computeIfPresent(viewerBox, (v, viewerState) -> {
            for (final Long chunkBox : viewerState.chunks) {
                removeViewerFromChunk(viewerBox, chunkBox, null);
                removedCount[0]++;
            }
            viewerState.chunks.clear();
            viewerState.pendingInvalidations.set(0);
            decrementClamped(this.trackedViewerEntries);
            return null;
        });
        return removedCount[0];
    }

    /**
     * Notifies the registry that {@code chunkKey} was mutated (e.g., block edit, light change, or
     * {@code LevelChunk#markUnsaved()}).
     *
     * <p>Lock-free O(1) fast path when zero viewers currently ghost {@code chunkKey}; never blocks
     * any tick thread and never mutates any viewer's region-owned {@link GhostViewRingTracker}
     * ({@code S-005}, {@code F-001}..{@code F-003}).</p>
     *
     * @return number of viewers whose ghost digest was newly marked stale by this mutation
     */
    public int onChunkMutated(final long chunkKey) {
        if (this.trackedChunkEntries.get() == 0) {
            return 0;
        }
        final ChunkGhostState state = this.trackedChunks.get(Long.valueOf(chunkKey));
        if (state == null) {
            return 0;
        }
        state.mutationEpoch.incrementAndGet();
        int newlyInvalidated = 0;
        for (final Map.Entry<Long, AtomicBoolean> entry : state.viewers.entrySet()) {
            if (entry.getValue().compareAndSet(false, true)) {
                newlyInvalidated++;
                final ViewerGhostState viewerState = this.trackedViewers.get(entry.getKey());
                if (viewerState != null) {
                    viewerState.pendingInvalidations.incrementAndGet();
                }
            }
        }
        this.totalMutationSignals.increment();
        if (newlyInvalidated > 0) {
            this.totalInvalidations.add(newlyInvalidated);
        }
        return newlyInvalidated;
    }

    /**
     * Lock-free O(1) check returning {@code true} if {@code viewerId} has at least one ghosted
     * chunk invalidated by a cross-region mutation ({@code S-005}).
     */
    public boolean hasAnyInvalidated(final long viewerId) {
        if (this.trackedViewerEntries.get() == 0) {
            return false;
        }
        final ViewerGhostState viewerState = this.trackedViewers.get(Long.valueOf(viewerId));
        return viewerState != null && viewerState.pendingInvalidations.get() > 0;
    }

    private static void decrementClamped(final AtomicInteger counter) {
        int cur;
        do {
            cur = counter.get();
            if (cur <= 0) {
                return;
            }
        } while (!counter.compareAndSet(cur, cur - 1));
    }

    /**
     * Returns {@code true} if {@code (viewerId, chunkKey)} is currently registered and marked
     * invalidated by a cross-region mutation.
     */
    public boolean isInvalidated(final long viewerId, final long chunkKey) {
        if (this.trackedChunkEntries.get() == 0) {
            return false;
        }
        final ChunkGhostState state = this.trackedChunks.get(Long.valueOf(chunkKey));
        if (state == null) {
            return false;
        }
        final AtomicBoolean flag = state.viewers.get(Long.valueOf(viewerId));
        return flag != null && flag.get();
    }

    /**
     * Returns {@code true} if at least one viewer currently holds {@code chunkKey} in ghost state.
     */
    public boolean isChunkTracked(final long chunkKey) {
        return this.trackedChunkEntries.get() > 0 && this.trackedChunks.containsKey(Long.valueOf(chunkKey));
    }

    /**
     * Returns the number of viewers currently holding {@code chunkKey} in ghost state.
     */
    public int viewerCountForChunk(final long chunkKey) {
        if (this.trackedChunkEntries.get() == 0) {
            return 0;
        }
        final ChunkGhostState state = this.trackedChunks.get(Long.valueOf(chunkKey));
        return state != null ? state.viewers.size() : 0;
    }

    /**
     * Returns the number of distinct chunks currently tracked by at least one ghost viewer.
     */
    public int trackedChunkCount() {
        return this.trackedChunks.size();
    }

    /**
     * Returns the number of distinct viewers currently tracking at least one ghost chunk.
     */
    public int trackedViewerCount() {
        return this.trackedViewers.size();
    }

    /**
     * Returns the total number of {@link #onChunkMutated(long)} calls that hit an actively ghosted
     * chunk.
     */
    public long totalMutationSignals() {
        return this.totalMutationSignals.sum();
    }

    /**
     * Returns the total number of viewer-chunk ghost entries marked stale across all mutations.
     */
    public long totalInvalidations() {
        return this.totalInvalidations.sum();
    }

    /**
     * Clears all viewer and chunk registrations (for world shutdown or test teardown).
     */
    public void clear() {
        this.trackedViewers.clear();
        this.trackedChunks.clear();
        this.trackedViewerEntries.set(this.trackedViewers.size());
        this.trackedChunkEntries.set(this.trackedChunks.size());
    }

    private void removeViewerFromChunk(
        final Long viewerBox,
        final Long chunkBox,
        final boolean[] outWasInvalidated
    ) {
        this.trackedChunks.computeIfPresent(chunkBox, (k, state) -> {
            final AtomicBoolean flag = state.viewers.remove(viewerBox);
            if (outWasInvalidated != null && flag != null && flag.get()) {
                outWasInvalidated[0] = true;
            }
            if (state.viewers.isEmpty()) {
                decrementClamped(this.trackedChunkEntries);
                return null;
            }
            return state;
        });
    }
}
