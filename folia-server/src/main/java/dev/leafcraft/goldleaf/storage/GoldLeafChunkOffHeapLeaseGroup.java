package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.spi.ChunkOffHeapLeaseGroupSpi;
import java.lang.ref.Cleaner;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.jspecify.annotations.Nullable;

/**
 * Chunk-level off-heap section lease group consolidating up to 48 per-section {@link Cleaner}
 * {@code PhantomReference} registrations into a single fallback {@link Cleaner} per
 * {@link ChunkAccess} ({@code goldleaf-ADR-053}, {@code REQ-GL-MEM-009}).
 *
 * <p>The {@link Cleaner} referent is the {@code GoldLeafChunkOffHeapLeaseGroup} instance itself,
 * while its static {@link State} action holds a per-chunk non-static {@link AtomicReferenceArray}
 * with zero back-reference to the group or {@link ChunkAccess}. Transferring the group from
 * {@code ProtoChunk} to {@code LevelChunk} keeps the group strongly reachable and prevents
 * premature cleanup on {@code ProtoChunk} collection ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-045, goldleaf-ADR-053, goldleaf-ADR-040
 * @trace REQ-GL-MEM-009, S-002, S-004, S-005
 */
public final class GoldLeafChunkOffHeapLeaseGroup implements ChunkOffHeapLeaseGroupSpi {

    private static final Logger LOGGER = Logger.getLogger(GoldLeafChunkOffHeapLeaseGroup.class.getName());
    private static final Cleaner CHUNK_LEASE_CLEANER = Cleaner.create();

    private static final class State implements Runnable {
        private final AtomicReferenceArray<@Nullable Runnable> slots;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        State(final int sectionCount) {
            this.slots = new AtomicReferenceArray<>(Math.max(1, sectionCount));
        }

        void bind(final int sectionIndex, final @Nullable Runnable action) {
            if (sectionIndex < 0 || sectionIndex >= this.slots.length()) {
                if (action != null) {
                    runSafely(action);
                }
                return;
            }
            if (this.closed.get()) {
                if (action != null) {
                    runSafely(action);
                }
                return;
            }
            final Runnable prev = this.slots.getAndSet(sectionIndex, action);
            if (prev != null && prev != action) {
                runSafely(prev);
            }
            if (action != null && this.closed.get()) {
                if (this.slots.compareAndSet(sectionIndex, action, null)) {
                    runSafely(action);
                }
            }
        }

        void clearIfMatches(final int sectionIndex, final @Nullable Runnable expected) {
            if (expected == null || sectionIndex < 0 || sectionIndex >= this.slots.length()) {
                return;
            }
            this.slots.compareAndSet(sectionIndex, expected, null);
        }

        int activeCount() {
            int count = 0;
            final int len = this.slots.length();
            for (int i = 0; i < len; i++) {
                if (this.slots.get(i) != null) {
                    count++;
                }
            }
            return count;
        }

        @Override
        public void run() {
            this.closed.set(true);
            final int len = this.slots.length();
            for (int i = 0; i < len; i++) {
                final Runnable action = this.slots.getAndSet(i, null);
                if (action != null) {
                    runSafely(action);
                }
            }
        }

        private static void runSafely(final Runnable action) {
            try {
                action.run();
            } catch (final Throwable t) {
                LOGGER.log(Level.WARNING, "Chunk off-heap lease retirement failed", t);
            }
        }
    }

    private final State state;
    private final Cleaner.Cleanable cleanable;

    public GoldLeafChunkOffHeapLeaseGroup(final int sectionCount) {
        if (sectionCount <= 0) {
            throw new IllegalArgumentException("sectionCount must be > 0, got " + sectionCount);
        }
        this.state = new State(sectionCount);
        this.cleanable = CHUNK_LEASE_CLEANER.register(this, this.state);
    }

    /**
     * Returns the chunk's existing {@link GoldLeafChunkOffHeapLeaseGroup}, atomically installing a
     * new one via CAS when absent ({@code S-002}, {@code S-005}).
     */
    public static @Nullable GoldLeafChunkOffHeapLeaseGroup getOrCreateForChunk(final @Nullable ChunkAccess chunk) {
        if (chunk == null) {
            return null;
        }
        final ChunkOffHeapLeaseGroupSpi existing = chunk.goldleaf$getOffHeapLeaseGroup();
        if (existing instanceof GoldLeafChunkOffHeapLeaseGroup group) {
            return group;
        }
        final int count = Math.max(1, chunk.paper$getSectionCountRaw());
        final GoldLeafChunkOffHeapLeaseGroup created = new GoldLeafChunkOffHeapLeaseGroup(count);
        if (chunk.goldleaf$casOffHeapLeaseGroup(null, created)) {
            return created;
        }
        created.releaseAllOnUnload();
        final ChunkOffHeapLeaseGroupSpi winner = chunk.goldleaf$getOffHeapLeaseGroup();
        return winner instanceof GoldLeafChunkOffHeapLeaseGroup group ? group : null;
    }

    @Override
    public void bindSectionLease(final int sectionIndex, final @Nullable Runnable retireAction) {
        this.state.bind(sectionIndex, retireAction);
    }

    @Override
    public void clearSectionLease(final int sectionIndex, final @Nullable Runnable expectedAction) {
        this.state.clearIfMatches(sectionIndex, expectedAction);
    }

    @Override
    public void releaseAllOnUnload() {
        this.cleanable.clean();
    }

    @Override
    public int activeLeaseCount() {
        return this.state.activeCount();
    }
}
