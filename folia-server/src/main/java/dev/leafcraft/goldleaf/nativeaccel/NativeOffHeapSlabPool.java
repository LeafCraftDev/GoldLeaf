package dev.leafcraft.goldleaf.nativeaccel;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded-capacity off-heap {@link MemorySegment} slab pool for non-critical Tier 1 native
 * compute calls ({@code goldleaf-ADR-028} §2.2, {@code S-002}).
 *
 * <p>Allocates fixed-size slabs up to a hard byte ceiling ({@code native-accel.offheap-slab-max-mb}).
 * When the cap is reached, {@link #tryAcquire(long)} returns {@code null} so callers fall back
 * cleanly to a confined {@link Arena#ofConfined()} or the pure-Java reference path rather than
 * growing off-heap memory unboundedly. All arenas are released deterministically on {@link #close()}.</p>
 */
public final class NativeOffHeapSlabPool implements AutoCloseable {

    private final long maxBytes;
    private final long slabBytes;
    private final AtomicLong allocatedBytes = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ConcurrentLinkedQueue<Slab> freeSlabs = new ConcurrentLinkedQueue<>();
    private final List<Arena> ownedArenas = new ArrayList<>();

    public NativeOffHeapSlabPool(final long maxBytes, final long slabBytes) {
        if (slabBytes <= 0L) {
            throw new IllegalArgumentException("slabBytes must be > 0, got " + slabBytes);
        }
        if (maxBytes < slabBytes) {
            throw new IllegalArgumentException("maxBytes (" + maxBytes + ") must be >= slabBytes (" + slabBytes + ")");
        }
        this.maxBytes = maxBytes;
        this.slabBytes = slabBytes;
    }

    public long maxBytes() {
        return this.maxBytes;
    }

    public long slabBytes() {
        return this.slabBytes;
    }

    public long allocatedBytes() {
        return this.allocatedBytes.get();
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    /**
     * Acquires a pooled off-heap slab of at least {@code minBytes}, or returns {@code null} if the
     * request exceeds {@link #slabBytes()}, the pool is closed, or the hard byte ceiling is reached.
     */
    public Slab tryAcquire(final long minBytes) {
        if (minBytes <= 0L || minBytes > this.slabBytes || this.closed.get()) {
            return null;
        }
        final Slab recycled = this.freeSlabs.poll();
        if (recycled != null) {
            if (this.closed.get()) {
                return null;
            }
            recycled.inUse.set(true);
            return recycled;
        }
        while (true) {
            final long cur = this.allocatedBytes.get();
            if (cur + this.slabBytes > this.maxBytes || this.closed.get()) {
                return null;
            }
            if (this.allocatedBytes.compareAndSet(cur, cur + this.slabBytes)) {
                break;
            }
        }
        synchronized (this.ownedArenas) {
            if (this.closed.get()) {
                this.allocatedBytes.addAndGet(-this.slabBytes);
                return null;
            }
            final Arena arena = Arena.ofShared();
            final MemorySegment segment = arena.allocate(this.slabBytes, 64L);
            this.ownedArenas.add(arena);
            final Slab slab = new Slab(this, segment);
            slab.inUse.set(true);
            return slab;
        }
    }

    private void release(final Slab slab) {
        if (!slab.inUse.compareAndSet(true, false)) {
            return;
        }
        if (!this.closed.get()) {
            this.freeSlabs.offer(slab);
        }
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        this.freeSlabs.clear();
        synchronized (this.ownedArenas) {
            for (final Arena arena : this.ownedArenas) {
                arena.close();
            }
            this.ownedArenas.clear();
            this.allocatedBytes.set(0L);
        }
    }

    public static final class Slab implements AutoCloseable {
        private final NativeOffHeapSlabPool pool;
        private final MemorySegment segment;
        private final AtomicBoolean inUse = new AtomicBoolean();

        private Slab(final NativeOffHeapSlabPool pool, final MemorySegment segment) {
            this.pool = pool;
            this.segment = segment;
        }

        public MemorySegment segment() {
            return this.segment;
        }

        @Override
        public void close() {
            this.pool.release(this);
        }
    }
}
