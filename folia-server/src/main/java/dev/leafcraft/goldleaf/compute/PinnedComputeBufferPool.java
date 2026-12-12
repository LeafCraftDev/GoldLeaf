package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Bounded pool of OpenCL pinned host DMA slabs ({@code CL_MEM_ALLOC_HOST_PTR}) with automatic
 * fallback to {@link NativeOffHeapAllocator.SegmentPool} when OpenCL is unavailable
 * ({@code goldleaf-ADR-027}, {@code S-002}, {@code S-004}).
 *
 * <p>Avoids hidden OpenCL driver host-to-pinned staging copies on discrete PCIe GPUs while
 * enforcing strict {@link AutoCloseable} ref-release and explicit {@link #drainAll()} teardown.</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-031
 * @trace S-002, S-004
 */
@NullMarked
public final class PinnedComputeBufferPool {

    private static final int MIN_SLAB_BYTES = 4096;

    private final int maxBlockBytes;
    private final int maxPooledPinned;
    private final long maxTotalPinnedBytes;
    private final NativeOffHeapAllocator.SegmentPool fallbackPool;
    private final ConcurrentLinkedDeque<GoldLeafOpenClBridge.PinnedHostSlab> pinnedPool =
        new ConcurrentLinkedDeque<>();
    private final AtomicInteger pooledPinnedCount = new AtomicInteger();
    private final AtomicLong pooledPinnedBytes = new AtomicLong();
    private final AtomicLong livePinnedCount = new AtomicLong();

    public PinnedComputeBufferPool(
        final int maxBlockBytes,
        final int maxPooledPerTier,
        final long maxTotalBytes
    ) {
        if (maxBlockBytes < MIN_SLAB_BYTES) {
            throw new IllegalArgumentException("maxBlockBytes must be >= " + MIN_SLAB_BYTES);
        }
        this.maxBlockBytes = maxBlockBytes;
        this.maxPooledPinned = Math.max(2, maxPooledPerTier);
        this.maxTotalPinnedBytes = Math.max(maxBlockBytes, maxTotalBytes);
        this.fallbackPool = new NativeOffHeapAllocator.SegmentPool(
            MIN_SLAB_BYTES,
            maxBlockBytes,
            Math.max(2, maxPooledPerTier),
            this.maxTotalPinnedBytes,
            64L
        );
    }

    /**
     * Acquires a direct little-endian buffer of at least {@code minBytes}, preferring an OpenCL
     * pinned DMA slab when OpenCL is initialized and available.
     */
    public Lease acquire(final int minBytes) {
        if (minBytes <= 0 || minBytes > this.maxBlockBytes) {
            throw new IllegalArgumentException(
                "Requested bytes (" + minBytes + ") out of range [1, " + this.maxBlockBytes + "]"
            );
        }
        final int targetCap = nextPowerOfTwoClamped(minBytes, this.maxBlockBytes);
        if (GoldLeafOpenClBridge.isInitializedAndAvailable()) {
            GoldLeafOpenClBridge.PinnedHostSlab slab = pollReusablePinned(targetCap);
            if (slab == null) {
                slab = GoldLeafOpenClBridge.allocPinnedSlab(0, targetCap);
                if (slab != null) {
                    this.livePinnedCount.incrementAndGet();
                }
            }
            if (slab != null) {
                return new Lease(this, slab, null, minBytes);
            }
        }
        final NativeOffHeapAllocator.NativeBlock block = this.fallbackPool.acquire(minBytes);
        return new Lease(this, null, block, minBytes);
    }

    private GoldLeafOpenClBridge.@Nullable PinnedHostSlab pollReusablePinned(final int minCap) {
        final int attempts = Math.min(4, this.pooledPinnedCount.get());
        for (int i = 0; i < attempts; i++) {
            final GoldLeafOpenClBridge.PinnedHostSlab cand = this.pinnedPool.pollFirst();
            if (cand == null) {
                return null;
            }
            this.pooledPinnedCount.decrementAndGet();
            this.pooledPinnedBytes.addAndGet(-cand.buffer().capacity());
            final int cap = cand.buffer().capacity();
            if (cap >= minCap && cap <= minCap * 2) {
                return cand;
            }
            // Return mismatched slab to tail so other callers with matching sizes reuse it.
            this.pinnedPool.offerLast(cand);
            this.pooledPinnedCount.incrementAndGet();
            this.pooledPinnedBytes.addAndGet(cap);
        }
        return null;
    }

    private void releasePinned(final GoldLeafOpenClBridge.PinnedHostSlab slab) {
        final int cap = slab.buffer().capacity();
        if (this.pooledPinnedCount.get() < this.maxPooledPinned
            && this.pooledPinnedBytes.get() + cap <= this.maxTotalPinnedBytes) {
            this.pinnedPool.offerFirst(slab);
            this.pooledPinnedCount.incrementAndGet();
            this.pooledPinnedBytes.addAndGet(cap);
            return;
        }
        GoldLeafOpenClBridge.releasePinnedSlab(slab.nativeHandle());
        this.livePinnedCount.decrementAndGet();
    }

    /**
     * Releases all cached pinned host slabs and fallback direct segments ({@code S-002}).
     */
    public void drainAll() {
        GoldLeafOpenClBridge.PinnedHostSlab slab;
        while ((slab = this.pinnedPool.pollFirst()) != null) {
            this.pooledPinnedCount.decrementAndGet();
            this.pooledPinnedBytes.addAndGet(-slab.buffer().capacity());
            GoldLeafOpenClBridge.releasePinnedSlab(slab.nativeHandle());
            this.livePinnedCount.decrementAndGet();
        }
        this.fallbackPool.drainAll();
    }

    public long livePinnedSlabCount() {
        return this.livePinnedCount.get();
    }

    private static int nextPowerOfTwoClamped(final int value, final int max) {
        int cap = Math.max(MIN_SLAB_BYTES, value);
        final int highest = Integer.highestOneBit(cap - 1) << 1;
        if (highest > 0 && highest <= max) {
            return highest;
        }
        return max;
    }

    /**
     * Idempotent {@link AutoCloseable} buffer lease ({@code S-002}).
     */
    public static final class Lease implements AutoCloseable {

        private final PinnedComputeBufferPool owner;
        private final GoldLeafOpenClBridge.@Nullable PinnedHostSlab pinned;
        private final NativeOffHeapAllocator.@Nullable NativeBlock fallback;
        private final ByteBuffer view;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private Lease(
            final PinnedComputeBufferPool owner,
            final GoldLeafOpenClBridge.@Nullable PinnedHostSlab pinned,
            final NativeOffHeapAllocator.@Nullable NativeBlock fallback,
            final int sliceBytes
        ) {
            this.owner = owner;
            this.pinned = pinned;
            this.fallback = fallback;
            final ByteBuffer raw = pinned != null
                ? pinned.buffer().duplicate()
                : fallback.asByteBufferSlice(sliceBytes);
            raw.clear().limit(sliceBytes);
            this.view = raw.slice().order(ByteOrder.LITTLE_ENDIAN);
        }

        public ByteBuffer buffer() {
            return this.view;
        }

        public boolean isPinnedDma() {
            return this.pinned != null;
        }

        @Override
        public void close() {
            if (!this.closed.compareAndSet(false, true)) {
                return;
            }
            if (this.pinned != null) {
                this.owner.releasePinned(this.pinned);
            } else if (this.fallback != null) {
                this.owner.fallbackPool.release(this.fallback);
            }
        }
    }
}
