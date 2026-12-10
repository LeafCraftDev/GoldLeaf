package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Zero-copy active pinned off-heap slab arena for direct GPU PCIe DMA writeback and lock-free
 * live chunk section activation ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-017}, {@code S-002}).
 *
 * <p>Each slab wraps an OpenCL {@code CL_MEM_ALLOC_HOST_PTR} mapped host region exposed to Java via
 * {@code NewDirectByteBuffer} (with clean fallback to unpinned direct {@link ByteBuffer} slabs when
 * OpenCL is unavailable or the pinned memory budget is reached). GPU worldgen waves command OpenCL
 * to DMA variable-length compacted Mode A streams directly into {@code activeSlab + bumpCursor},
 * advancing {@code bumpCursor} only by the exact compressed byte count transferred. Live chunk
 * sections activate zero-copy off-heap slices on the slab and reclaim leases via {@link Cleaner}
 * safe memory reclamation (preventing use-after-free against concurrent lock-free Folia readers).</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-017, goldleaf-ADR-030, goldleaf-ADR-031, goldleaf-ADR-040
 * @trace S-002, S-004, S-005, F-001
 */
public final class GoldLeafActivePinnedArena {

    public static final int DEFAULT_SLAB_BYTES = resolveDefaultSlabBytes();
    public static final long DEFAULT_MAX_PINNED_BYTES = Long.getLong("goldleaf.pinnedArenaMaxBytes", 512L * 1024L * 1024L);
    public static final int DEFAULT_MAX_POOLED_SLABS_PER_DEVICE = resolveDefaultMaxPooledSlabs();
    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;

    static int resolveDefaultSlabBytesForHeap(final long maxHeapBytes) {
        if (maxHeapBytes > 0L && maxHeapBytes <= GIB) {
            return 4 * 1024 * 1024;
        }
        if (maxHeapBytes > 0L && maxHeapBytes <= 4L * GIB) {
            return 8 * 1024 * 1024;
        }
        return 16 * 1024 * 1024;
    }

    static int resolveDefaultMaxPooledSlabsForHeap(final long maxHeapBytes) {
        if (maxHeapBytes > 0L && maxHeapBytes <= GIB) {
            return 2;
        }
        if (maxHeapBytes > 0L && maxHeapBytes <= 4L * GIB) {
            return 4;
        }
        return 8;
    }

    /**
     * Resolves the unified off-heap slab byte cap (covering both OpenCL-pinned and unpinned
     * {@code DirectByteBuffer} slabs) from {@code storage.max-offheap-slab-mb} and JVM max heap.
     */
    public static long resolveMaxTotalOffHeapBytesForConfig(final int configuredMb, final long maxHeapBytes) {
        if (configuredMb == 0) {
            return Long.MAX_VALUE;
        }
        if (configuredMb >= 16) {
            return configuredMb * MIB;
        }
        if (maxHeapBytes > 0L && maxHeapBytes <= GIB) {
            return 64L * MIB;
        }
        if (maxHeapBytes > 0L && maxHeapBytes <= 4L * GIB) {
            return 256L * MIB;
        }
        return 512L * MIB;
    }

    private static int resolveDefaultSlabBytes() {
        final Integer prop = Integer.getInteger("goldleaf.pinnedArenaSlabBytes");
        if (prop != null) {
            return prop;
        }
        return resolveDefaultSlabBytesForHeap(Runtime.getRuntime().maxMemory());
    }

    private static int resolveDefaultMaxPooledSlabs() {
        final Integer prop = Integer.getInteger("goldleaf.pinnedArenaMaxPooledSlabs");
        if (prop != null) {
            return prop;
        }
        return resolveDefaultMaxPooledSlabsForHeap(Runtime.getRuntime().maxMemory());
    }

    private static final Cleaner SLAB_CLEANER = Cleaner.create();
    private static final GoldLeafActivePinnedArena GLOBAL = new GoldLeafActivePinnedArena(
        Math.max(4 * 1024 * 1024, DEFAULT_SLAB_BYTES),
        Math.max(16L * 1024L * 1024L, DEFAULT_MAX_PINNED_BYTES),
        Math.max(2, DEFAULT_MAX_POOLED_SLABS_PER_DEVICE)
    );

    private final int defaultSlabBytes;
    private final long maxPinnedBytes;
    private final int maxPooledSlabsPerDevice;
    private final long maxTotalOffHeapBytesOverride;

    private final ConcurrentHashMap<Integer, ConcurrentLinkedDeque<ActiveSlab>> writerSlabsByDevice = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, ConcurrentLinkedDeque<ActiveSlab>> freeSlabsByDevice = new ConcurrentHashMap<>();
    private final Set<ActiveSlab> retiredLiveSlabs = ConcurrentHashMap.newKeySet();

    private final AtomicLong livePinnedBytes = new AtomicLong();
    private final AtomicLong pooledPinnedBytes = new AtomicLong();
    private final AtomicLong liveOffHeapBytes = new AtomicLong();
    private final AtomicLong pooledOffHeapBytes = new AtomicLong();
    private final AtomicLong totalSlabsAllocated = new AtomicLong();
    private final AtomicLong totalSlabsRecycled = new AtomicLong();
    private final AtomicLong totalIdleSlabsEvicted = new AtomicLong();
    private final AtomicLong totalSlicesEvacuated = new AtomicLong();
    private final AtomicLong totalDmaBytesTransferred = new AtomicLong();
    private final AtomicLong totalUncompactedSlotBytes = new AtomicLong();
    private final AtomicLong totalZeroCopySectionsActivated = new AtomicLong();

    public GoldLeafActivePinnedArena(
        final int defaultSlabBytes,
        final long maxPinnedBytes,
        final int maxPooledSlabsPerDevice
    ) {
        this(defaultSlabBytes, maxPinnedBytes, maxPooledSlabsPerDevice, -1L);
    }

    public GoldLeafActivePinnedArena(
        final int defaultSlabBytes,
        final long maxPinnedBytes,
        final int maxPooledSlabsPerDevice,
        final long maxTotalOffHeapBytesOverride
    ) {
        if (defaultSlabBytes <= 0) {
            throw new IllegalArgumentException("defaultSlabBytes must be > 0");
        }
        this.defaultSlabBytes = defaultSlabBytes;
        this.maxPinnedBytes = Math.max(defaultSlabBytes, maxPinnedBytes);
        this.maxPooledSlabsPerDevice = Math.max(1, maxPooledSlabsPerDevice);
        this.maxTotalOffHeapBytesOverride = maxTotalOffHeapBytesOverride;
    }

    public static GoldLeafActivePinnedArena global() {
        return GLOBAL;
    }

    /**
     * Checks out an exclusively owned active writer slab for {@code deviceIndex} with at least
     * {@code minRequiredBytes} of contiguous free tail capacity. Caller MUST return the slab via
     * {@link #returnWriterSlab(ActiveSlab)} in a {@code finally} block.
     */
    public ActiveSlab checkoutWriterSlab(final int deviceIndex, final int minRequiredBytes) {
        if (minRequiredBytes <= 0) {
            throw new IllegalArgumentException("minRequiredBytes must be > 0");
        }
        final ConcurrentLinkedDeque<ActiveSlab> writers = this.writerSlabsByDevice.computeIfAbsent(
            deviceIndex, ignored -> new ConcurrentLinkedDeque<>()
        );
        final ActiveSlab existing = writers.pollFirst();
        if (existing != null) {
            if (!existing.isFreed() && existing.remaining() >= minRequiredBytes) {
                return existing;
            }
            existing.retire();
        }
        return acquireFreshSlab(deviceIndex, minRequiredBytes);
    }

    /**
     * Returns an exclusively owned writer slab back to the per-device writer pool (or retires it if
     * exhausted).
     */
    public void returnWriterSlab(final @Nullable ActiveSlab slab) {
        if (slab == null || slab.isFreed()) {
            return;
        }
        if (slab.isRetired() || slab.remaining() < 65536) {
            slab.retire();
            return;
        }
        final ConcurrentLinkedDeque<ActiveSlab> writers = this.writerSlabsByDevice.computeIfAbsent(
            slab.deviceIndex(), ignored -> new ConcurrentLinkedDeque<>()
        );
        writers.offerFirst(slab);
    }

    public void recordWaveDmaTelemetry(
        final int actualStreamBytes,
        final int uncompactedSlotBytes
    ) {
        if (actualStreamBytes > 0) {
            this.totalDmaBytesTransferred.addAndGet(actualStreamBytes);
        }
        if (uncompactedSlotBytes > 0) {
            this.totalUncompactedSlotBytes.addAndGet(uncompactedSlotBytes);
        }
    }

    public void recordZeroCopySectionActivated() {
        this.totalZeroCopySectionsActivated.incrementAndGet();
    }

    public long livePinnedBytes() {
        return this.livePinnedBytes.get();
    }

    public long pooledPinnedBytes() {
        return this.pooledPinnedBytes.get();
    }

    public long liveOffHeapBytes() {
        return this.liveOffHeapBytes.get();
    }

    public long pooledOffHeapBytes() {
        return this.pooledOffHeapBytes.get();
    }

    public long effectiveMaxTotalOffHeapBytes() {
        if (this.maxTotalOffHeapBytesOverride > 0L) {
            return this.maxTotalOffHeapBytesOverride;
        }
        final Long prop = Long.getLong("goldleaf.pinnedArenaMaxTotalBytes");
        if (prop != null && prop > 0L) {
            return prop;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int configuredMb = (cfg != null && cfg.storage != null) ? cfg.storage.maxOffheapSlabMb : -1;
        return resolveMaxTotalOffHeapBytesForConfig(configuredMb, Runtime.getRuntime().maxMemory());
    }

    public boolean isOverOffHeapBudget() {
        return this.liveOffHeapBytes.get() >= effectiveMaxTotalOffHeapBytes();
    }

    public long totalSlabsAllocated() {
        return this.totalSlabsAllocated.get();
    }

    public long totalSlabsRecycled() {
        return this.totalSlabsRecycled.get();
    }

    public long totalIdleSlabsEvicted() {
        return this.totalIdleSlabsEvicted.get();
    }

    public long totalSlicesEvacuated() {
        return this.totalSlicesEvacuated.get();
    }

    public int retiredLiveSlabCount() {
        return this.retiredLiveSlabs.size();
    }

    /**
     * Evicts idle pooled slabs whose {@code pooledAtNanos} age is at least {@code maxIdleNanos}.
     * Uses an atomic {@code STATE_POOLED -> STATE_FREED} transition so concurrent
     * {@link #acquireFreshSlab(int, int)} callers can never race or double-free a slab ({@code S-002}).
     */
    public int evictIdlePooledSlabs(final long maxIdleNanos, final long nowNanos) {
        if (maxIdleNanos <= 0L) {
            return 0;
        }
        int evicted = 0;
        for (final ConcurrentLinkedDeque<ActiveSlab> freePool : this.freeSlabsByDevice.values()) {
            for (final ActiveSlab candidate : freePool) {
                if (nowNanos - candidate.pooledAtNanos() < maxIdleNanos) {
                    continue;
                }
                if (candidate.tryClaimPooledForDestroy()) {
                    freePool.remove(candidate);
                    this.pooledOffHeapBytes.addAndGet(-candidate.capacity());
                    if (candidate.isPinned()) {
                        this.pooledPinnedBytes.addAndGet(-candidate.capacity());
                    }
                    candidate.finishDestroyFromClaimed();
                    this.totalIdleSlabsEvicted.incrementAndGet();
                    evicted++;
                }
            }
        }
        return evicted;
    }

    /**
     * Trims pooled slabs across all devices until at least {@code targetReleaseBytes} are freed or
     * all free pools are empty.
     */
    public long trimPooledSlabs(final long targetReleaseBytes) {
        long freed = 0L;
        for (final ConcurrentLinkedDeque<ActiveSlab> freePool : this.freeSlabsByDevice.values()) {
            while (freed < targetReleaseBytes) {
                final ActiveSlab candidate = freePool.pollLast();
                if (candidate == null) {
                    break;
                }
                if (candidate.tryClaimPooledForDestroy()) {
                    this.pooledOffHeapBytes.addAndGet(-candidate.capacity());
                    if (candidate.isPinned()) {
                        this.pooledPinnedBytes.addAndGet(-candidate.capacity());
                    }
                    candidate.finishDestroyFromClaimed();
                    this.totalIdleSlabsEvicted.incrementAndGet();
                    freed += candidate.capacity();
                }
            }
            if (freed >= targetReleaseBytes) {
                break;
            }
        }
        return freed;
    }

    /**
     * Lock-free off-tick sparse-slab evacuation (defrag): scans retired slabs whose live-slice
     * occupancy ratio is strictly below {@code maxOccupancyRatio} and whose retired age is at least
     * {@code minRetiredAgeNanos}, copies surviving Mode A slices direct-to-direct into a fresh
     * writer slab, and swaps each backing's {@code volatile SlabSliceView} atomically so the sparse
     * slab drops to zero refs and recycles ({@code S-002}, {@code S-005}).
     */
    public int evacuateSparseSlabs(
        final double maxOccupancyRatio,
        final long minRetiredAgeNanos,
        final int maxSectionsPerPass,
        final long nowNanos
    ) {
        if (maxOccupancyRatio <= 0.0 || maxSectionsPerPass <= 0) {
            return 0;
        }
        int evacuated = 0;
        for (final ActiveSlab sparse : this.retiredLiveSlabs) {
            if (evacuated >= maxSectionsPerPass) {
                break;
            }
            if (!sparse.isRetiredOnly() || sparse.liveRefCount() <= 0) {
                this.retiredLiveSlabs.remove(sparse);
                continue;
            }
            if (sparse.gatherWritePinCount() > 0) {
                continue;
            }
            if (minRetiredAgeNanos > 0L && (nowNanos - sparse.retiredAtNanos()) < minRetiredAgeNanos) {
                continue;
            }
            if (sparse.liveOccupancyRatio() >= maxOccupancyRatio) {
                continue;
            }
            final List<GoldLeafOffHeapModeABlockSectionBacking> candidates = sparse.snapshotEvacuableBackings();
            if (candidates.isEmpty()) {
                continue;
            }
            int estimatedBytes = 0;
            for (final GoldLeafOffHeapModeABlockSectionBacking b : candidates) {
                estimatedBytes += align16(b.payloadLength());
            }
            if (estimatedBytes <= 0) {
                continue;
            }
            final ActiveSlab dest = checkoutWriterSlab(sparse.deviceIndex(), Math.max(4096, estimatedBytes));
            try {
                if (dest == sparse) {
                    continue;
                }
                for (final GoldLeafOffHeapModeABlockSectionBacking backing : candidates) {
                    if (evacuated >= maxSectionsPerPass) {
                        break;
                    }
                    final int needed = align16(backing.payloadLength());
                    if (dest.remaining() < needed) {
                        break;
                    }
                    if (backing.tryEvacuateFromSlab(sparse, dest)) {
                        evacuated++;
                        this.totalSlicesEvacuated.incrementAndGet();
                    }
                }
            } finally {
                returnWriterSlab(dest);
            }
        }
        return evacuated;
    }

    public long totalDmaBytesTransferred() {
        return this.totalDmaBytesTransferred.get();
    }

    public long totalUncompactedSlotBytes() {
        return this.totalUncompactedSlotBytes.get();
    }

    public long totalZeroCopySectionsActivated() {
        return this.totalZeroCopySectionsActivated.get();
    }

    public void resetTelemetryForTest() {
        this.totalDmaBytesTransferred.set(0L);
        this.totalUncompactedSlotBytes.set(0L);
        this.totalZeroCopySectionsActivated.set(0L);
    }

    private ActiveSlab acquireFreshSlab(final int deviceIndex, final int minRequiredBytes) {
        final ConcurrentLinkedDeque<ActiveSlab> freePool = this.freeSlabsByDevice.computeIfAbsent(
            deviceIndex, ignored -> new ConcurrentLinkedDeque<>()
        );
        while (true) {
            final ActiveSlab pooled = freePool.pollFirst();
            if (pooled == null) {
                break;
            }
            if (!pooled.tryClaimPooledForReuse()) {
                continue;
            }
            this.pooledOffHeapBytes.addAndGet(-pooled.capacity());
            if (pooled.isPinned()) {
                this.pooledPinnedBytes.addAndGet(-pooled.capacity());
            }
            if (pooled.capacity() >= minRequiredBytes) {
                return pooled;
            }
            pooled.destroyNativeNow();
        }

        final int allocBytes = Math.max(this.defaultSlabBytes, align4K(minRequiredBytes));
        final long maxTotalBytes = effectiveMaxTotalOffHeapBytes();
        if (this.liveOffHeapBytes.get() + allocBytes > maxTotalBytes) {
            trimPooledSlabs(allocBytes);
        }
        long nativeHandle = 0L;
        NativeOffHeapAllocator.NativeBlock nativeBlock = null;
        ByteBuffer directBuf = null;
        if (deviceIndex >= 0 && GoldLeafOpenClBridge.isInitializedAndAvailable() && tryReservePinnedBudget(allocBytes)) {
            final GoldLeafOpenClBridge.PinnedHostSlab pinned = GoldLeafOpenClBridge.allocPinnedSlab(deviceIndex, allocBytes);
            if (pinned != null) {
                nativeHandle = pinned.nativeHandle();
                directBuf = pinned.buffer().order(ByteOrder.LITTLE_ENDIAN);
            } else {
                this.livePinnedBytes.addAndGet(-allocBytes);
            }
        }
        if (directBuf == null) {
            nativeBlock = NativeOffHeapAllocator.allocateZeroed(allocBytes, 4096L, true);
            directBuf = nativeBlock.asByteBuffer();
        }
        this.liveOffHeapBytes.addAndGet(allocBytes);
        this.totalSlabsAllocated.incrementAndGet();
        return new ActiveSlab(this, deviceIndex, directBuf, nativeHandle, nativeBlock);
    }

    private boolean tryReservePinnedBudget(final int bytes) {
        while (true) {
            final long cur = this.livePinnedBytes.get();
            if (cur + bytes > this.maxPinnedBytes) {
                return false;
            }
            if (this.livePinnedBytes.compareAndSet(cur, cur + bytes)) {
                return true;
            }
        }
    }

    private void onSlabReclaimable(final ActiveSlab slab) {
        if (!slab.tryClaimForReclaim()) {
            return;
        }
        this.retiredLiveSlabs.remove(slab);
        final ConcurrentLinkedDeque<ActiveSlab> freePool = this.freeSlabsByDevice.computeIfAbsent(
            slab.deviceIndex(), ignored -> new ConcurrentLinkedDeque<>()
        );
        if (slab.capacity() == this.defaultSlabBytes && this.maxPooledSlabsPerDevice > 0) {
            final long nowNanos = System.nanoTime();
            slab.markPooled(nowNanos);
            this.pooledOffHeapBytes.addAndGet(slab.capacity());
            if (slab.isPinned()) {
                this.pooledPinnedBytes.addAndGet(slab.capacity());
            }
            this.totalSlabsRecycled.incrementAndGet();
            // FIFO enqueue: newly emptied slabs stay mapped while oldest idle slabs recycle/evict first.
            freePool.offerLast(slab);
            while (freePool.size() > this.maxPooledSlabsPerDevice
                || this.liveOffHeapBytes.get() > effectiveMaxTotalOffHeapBytes()) {
                final ActiveSlab oldest = freePool.pollFirst();
                if (oldest == null) {
                    break;
                }
                if (oldest == slab && freePool.isEmpty() && this.liveOffHeapBytes.get() <= effectiveMaxTotalOffHeapBytes()) {
                    freePool.offerLast(oldest);
                    break;
                }
                if (!oldest.tryClaimPooledForDestroy()) {
                    continue;
                }
                this.pooledOffHeapBytes.addAndGet(-oldest.capacity());
                if (oldest.isPinned()) {
                    this.pooledPinnedBytes.addAndGet(-oldest.capacity());
                }
                oldest.finishDestroyFromClaimed();
                this.totalIdleSlabsEvicted.incrementAndGet();
            }
            return;
        }
        slab.destroyNativeNow();
    }

    private static int align4K(final int bytes) {
        return (bytes + 4095) & ~4095;
    }

    private static int align16(final int bytes) {
        return (bytes + 15) & ~15;
    }

    /**
     * A single off-heap (OpenCL DMA-pinned when GPU is active) memory slab directly written by
     * GPU PCIe DMA and sliced zero-copy by live {@link GoldLeafOffHeapModeABlockSectionBacking}
     * instances.
     */
    public static final class ActiveSlab {
        private final GoldLeafActivePinnedArena ownerArena;
        private final int deviceIndex;
        private final ByteBuffer buffer;
        private final long nativeHandle;
        private final NativeOffHeapAllocator.@Nullable NativeBlock nativeBlock;
        private final int capacity;
        private int bumpCursor;
        private static final int STATE_ACTIVE = 0;
        private static final int STATE_RETIRED = 1;
        private static final int STATE_RECLAIMING = 2;
        private static final int STATE_POOLED = 3;
        private static final int STATE_FREED = 4;

        private final AtomicInteger liveRefs = new AtomicInteger();
        private final AtomicInteger liveSliceBytes = new AtomicInteger();
        private final AtomicInteger gatherWritePins = new AtomicInteger();
        private final AtomicInteger state = new AtomicInteger(STATE_ACTIVE);
        private volatile long retiredAtNanos;
        private volatile long pooledAtNanos;
        private final Object evacRefsLock = new Object();
        private WeakReference<GoldLeafOffHeapModeABlockSectionBacking> @Nullable [] evacRefs;
        private int evacRefCount;

        ActiveSlab(
            final GoldLeafActivePinnedArena ownerArena,
            final int deviceIndex,
            final ByteBuffer buffer,
            final long nativeHandle,
            final NativeOffHeapAllocator.@Nullable NativeBlock nativeBlock
        ) {
            this.ownerArena = Objects.requireNonNull(ownerArena, "ownerArena");
            this.deviceIndex = deviceIndex;
            this.buffer = Objects.requireNonNull(buffer, "buffer");
            this.nativeHandle = nativeHandle;
            this.nativeBlock = nativeBlock;
            this.capacity = buffer.capacity();
        }

        public int deviceIndex() {
            return this.deviceIndex;
        }

        public ByteBuffer buffer() {
            return this.buffer;
        }

        public boolean isPinned() {
            return this.nativeHandle != 0L;
        }

        public int capacity() {
            return this.capacity;
        }

        public int bumpCursor() {
            return this.bumpCursor;
        }

        public int remaining() {
            return this.capacity - this.bumpCursor;
        }

        public int liveRefCount() {
            return this.liveRefs.get();
        }

        public int liveSliceBytes() {
            return Math.max(0, this.liveSliceBytes.get());
        }

        public double liveOccupancyRatio() {
            if (this.capacity <= 0) {
                return 1.0;
            }
            return Math.min(1.0, (double) Math.max(0, this.liveSliceBytes.get()) / (double) this.capacity);
        }

        public long retiredAtNanos() {
            return this.retiredAtNanos;
        }

        public long pooledAtNanos() {
            return this.pooledAtNanos;
        }

        public int gatherWritePinCount() {
            return this.gatherWritePins.get();
        }

        public boolean isRetired() {
            return this.state.get() != STATE_ACTIVE;
        }

        boolean isRetiredOnly() {
            return this.state.get() == STATE_RETIRED;
        }

        public boolean isFreed() {
            return this.state.get() == STATE_FREED;
        }

        /**
         * Advances the exclusive writer bump cursor by the 16-byte-aligned actual compressed DMA
         * payload length returned from OpenCL.
         */
        public int commitBytes(final int actualBytes) {
            if (actualBytes < 0 || this.bumpCursor + actualBytes > this.capacity) {
                throw new IllegalArgumentException(
                    "Invalid DMA commit: cursor=" + this.bumpCursor + ", actual=" + actualBytes + ", cap=" + this.capacity
                );
            }
            final int start = this.bumpCursor;
            final int aligned = align16(actualBytes);
            this.bumpCursor = Math.min(this.capacity, start + aligned);
            return start;
        }

        /**
         * Retains a safe-memory-reclamation lease on this slab tied to {@code owner}'s reachability.
         * Guarantees the slab is never recycled or unmapped while any reader can still reach {@code owner}.
         */
        public Cleaner.Cleanable retain(final Object owner) {
            return retainSlice(owner, 0);
        }

        /**
         * Retains a safe-memory-reclamation lease on this slab tied to {@code leaseOwner}'s
         * reachability, accounting for {@code sliceBytes} of live payload occupancy. Callers that
         * participate in sparse-slab defragmentation must invoke
         * {@link #registerEvacuableBacking(GoldLeafOffHeapModeABlockSectionBacking)} strictly after
         * construction or {@code sliceView} publication completes ({@code S-002}).
         */
        public Cleaner.Cleanable retainSlice(
            final Object leaseOwner,
            final int sliceBytes
        ) {
            Objects.requireNonNull(leaseOwner, "leaseOwner");
            final int trackedBytes = Math.max(0, sliceBytes);
            this.liveRefs.incrementAndGet();
            if (trackedBytes > 0) {
                this.liveSliceBytes.addAndGet(trackedBytes);
            }
            final ActiveSlab slabRef = this;
            final AtomicBoolean released = new AtomicBoolean(false);
            return SLAB_CLEANER.register(leaseOwner, () -> {
                if (released.compareAndSet(false, true)) {
                    if (trackedBytes > 0) {
                        slabRef.liveSliceBytes.addAndGet(-trackedBytes);
                    }
                    slabRef.releaseOne();
                }
            });
        }

        @SuppressWarnings("unchecked")
        void registerEvacuableBacking(final GoldLeafOffHeapModeABlockSectionBacking backing) {
            synchronized (this.evacRefsLock) {
                if (this.evacRefs == null) {
                    this.evacRefs = new WeakReference[16];
                } else if (this.evacRefCount == this.evacRefs.length) {
                    this.evacRefs = Arrays.copyOf(this.evacRefs, this.evacRefs.length * 2);
                }
                this.evacRefs[this.evacRefCount++] = new WeakReference<>(backing);
            }
        }

        List<GoldLeafOffHeapModeABlockSectionBacking> snapshotEvacuableBackings() {
            synchronized (this.evacRefsLock) {
                if (this.evacRefs == null || this.evacRefCount == 0) {
                    return List.of();
                }
                final List<GoldLeafOffHeapModeABlockSectionBacking> live = new ArrayList<>(this.evacRefCount);
                int writeIdx = 0;
                for (int i = 0; i < this.evacRefCount; i++) {
                    final WeakReference<GoldLeafOffHeapModeABlockSectionBacking> ref = this.evacRefs[i];
                    final GoldLeafOffHeapModeABlockSectionBacking b = ref != null ? ref.get() : null;
                    if (b != null && !b.isLeaseReleased() && b.activeSlab() == this) {
                        live.add(b);
                        this.evacRefs[writeIdx++] = ref;
                    }
                }
                for (int i = writeIdx; i < this.evacRefCount; i++) {
                    this.evacRefs[i] = null;
                }
                this.evacRefCount = writeIdx;
                return live;
            }
        }

        private void clearEvacRefs() {
            synchronized (this.evacRefsLock) {
                this.evacRefs = null;
                this.evacRefCount = 0;
            }
        }

        /**
         * Pins this slab for the duration of parallel host-apply reading a newly DMA'd wave before
         * individual section backings register their {@link Cleaner} leases.
         */
        public void beginWaveRead() {
            this.liveRefs.incrementAndGet();
        }

        /**
         * Releases the wave-read pin acquired by {@link #beginWaveRead()}.
         */
        public void endWaveRead() {
            releaseOne();
        }

        /**
         * Acquires a temporary gather-write I/O pin so this slab cannot be recycled or freed
         * while a vectored {@code FileChannel.write(ByteBuffer[])} is in flight
         * ({@code goldleaf-ADR-030}, {@code goldleaf-ADR-031} §2.2, {@code S-002}). Caller MUST
         * pair every {@code true} return with {@link #releaseGatherWritePin()} in a {@code finally}
         * or {@code onFlushComplete} callback.
         *
         * @return {@code true} if pinned, or {@code false} if the slab is already reclaiming/freed
         */
        public boolean acquireGatherWritePin() {
            while (true) {
                final int st = this.state.get();
                if (st != STATE_ACTIVE && st != STATE_RETIRED) {
                    return false;
                }
                final int pins = this.gatherWritePins.get();
                if (st == STATE_RETIRED && this.liveRefs.get() == 0 && pins == 0) {
                    return false;
                }
                if (this.gatherWritePins.compareAndSet(pins, pins + 1)) {
                    // Re-verify state after increment to close any race with tryClaimForReclaim
                    final int postSt = this.state.get();
                    if (postSt != STATE_ACTIVE && postSt != STATE_RETIRED) {
                        this.gatherWritePins.decrementAndGet();
                        return false;
                    }
                    return true;
                }
            }
        }

        /**
         * Releases a gather-write I/O pin acquired via {@link #acquireGatherWritePin()}
         * ({@code goldleaf-ADR-031} §2.2, {@code S-002}).
         */
        public void releaseGatherWritePin() {
            final int rem = this.gatherWritePins.decrementAndGet();
            if (rem == 0 && this.liveRefs.get() == 0 && this.state.get() == STATE_RETIRED) {
                this.ownerArena.onSlabReclaimable(this);
            }
        }

        public boolean tryPinForIo() {
            while (true) {
                final int st = this.state.get();
                if (st != STATE_ACTIVE && st != STATE_RETIRED) {
                    return false;
                }
                final int refs = this.liveRefs.get();
                if (st == STATE_RETIRED && refs == 0 && this.gatherWritePins.get() == 0) {
                    return false;
                }
                if (this.liveRefs.compareAndSet(refs, refs + 1)) {
                    final int postSt = this.state.get();
                    if (postSt != STATE_ACTIVE && postSt != STATE_RETIRED) {
                        this.liveRefs.decrementAndGet();
                        return false;
                    }
                    return true;
                }
            }
        }

        public void releaseIoPin() {
            releaseOne();
        }

        private void releaseOne() {
            final int rem = this.liveRefs.decrementAndGet();
            if (rem == 0 && this.gatherWritePins.get() == 0 && this.state.get() == STATE_RETIRED) {
                this.ownerArena.onSlabReclaimable(this);
            }
        }

        public void retire() {
            if (this.state.compareAndSet(STATE_ACTIVE, STATE_RETIRED)) {
                this.retiredAtNanos = System.nanoTime();
                if (this.liveRefs.get() == 0 && this.gatherWritePins.get() == 0) {
                    this.ownerArena.onSlabReclaimable(this);
                } else {
                    this.ownerArena.retiredLiveSlabs.add(this);
                }
            }
        }

        boolean tryClaimForReclaim() {
            if (this.liveRefs.get() != 0 || this.gatherWritePins.get() != 0) {
                return false;
            }
            if (!this.state.compareAndSet(STATE_RETIRED, STATE_RECLAIMING)) {
                return false;
            }
            // Re-check both counters after state transition to prevent reclaiming a concurrently pinned slab
            if (this.liveRefs.get() != 0 || this.gatherWritePins.get() != 0) {
                this.state.compareAndSet(STATE_RECLAIMING, STATE_RETIRED);
                return false;
            }
            return true;
        }

        void markPooled(final long nowNanos) {
            clearEvacRefs();
            this.liveSliceBytes.set(0);
            this.pooledAtNanos = nowNanos;
            this.state.set(STATE_POOLED);
        }

        boolean tryClaimPooledForReuse() {
            if (!this.state.compareAndSet(STATE_POOLED, STATE_ACTIVE)) {
                return false;
            }
            this.bumpCursor = 0;
            this.retiredAtNanos = 0L;
            this.pooledAtNanos = 0L;
            return true;
        }

        boolean tryClaimPooledForDestroy() {
            return this.state.compareAndSet(STATE_POOLED, STATE_FREED);
        }

        void finishDestroyFromClaimed() {
            clearEvacRefs();
            this.liveSliceBytes.set(0);
            this.ownerArena.retiredLiveSlabs.remove(this);
            this.ownerArena.liveOffHeapBytes.addAndGet(-this.capacity);
            if (this.nativeHandle != 0L) {
                GoldLeafOpenClBridge.releasePinnedSlab(this.nativeHandle);
                this.ownerArena.livePinnedBytes.addAndGet(-this.capacity);
            }
            if (this.nativeBlock != null) {
                this.nativeBlock.freeNow();
            }
        }

        void destroyNativeNow() {
            final int prev = this.state.getAndSet(STATE_FREED);
            if (prev != STATE_FREED) {
                finishDestroyFromClaimed();
            }
        }
    }
}
