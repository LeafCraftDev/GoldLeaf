package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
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
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-017
 * @trace S-002, S-004, F-001
 */
public final class GoldLeafActivePinnedArena {

    public static final int DEFAULT_SLAB_BYTES = Integer.getInteger("goldleaf.pinnedArenaSlabBytes", 16 * 1024 * 1024);
    public static final long DEFAULT_MAX_PINNED_BYTES = Long.getLong("goldleaf.pinnedArenaMaxBytes", 512L * 1024L * 1024L);
    public static final int DEFAULT_MAX_POOLED_SLABS_PER_DEVICE = Integer.getInteger("goldleaf.pinnedArenaMaxPooledSlabs", 8);

    private static final Cleaner SLAB_CLEANER = Cleaner.create();
    private static final GoldLeafActivePinnedArena GLOBAL = new GoldLeafActivePinnedArena(
        Math.max(4 * 1024 * 1024, DEFAULT_SLAB_BYTES),
        Math.max(16L * 1024L * 1024L, DEFAULT_MAX_PINNED_BYTES),
        Math.max(2, DEFAULT_MAX_POOLED_SLABS_PER_DEVICE)
    );

    private final int defaultSlabBytes;
    private final long maxPinnedBytes;
    private final int maxPooledSlabsPerDevice;

    private final ConcurrentHashMap<Integer, ConcurrentLinkedDeque<ActiveSlab>> writerSlabsByDevice = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, ConcurrentLinkedDeque<ActiveSlab>> freeSlabsByDevice = new ConcurrentHashMap<>();

    private final AtomicLong livePinnedBytes = new AtomicLong();
    private final AtomicLong pooledPinnedBytes = new AtomicLong();
    private final AtomicLong totalSlabsAllocated = new AtomicLong();
    private final AtomicLong totalSlabsRecycled = new AtomicLong();
    private final AtomicLong totalDmaBytesTransferred = new AtomicLong();
    private final AtomicLong totalUncompactedSlotBytes = new AtomicLong();
    private final AtomicLong totalZeroCopySectionsActivated = new AtomicLong();

    public GoldLeafActivePinnedArena(
        final int defaultSlabBytes,
        final long maxPinnedBytes,
        final int maxPooledSlabsPerDevice
    ) {
        if (defaultSlabBytes <= 0) {
            throw new IllegalArgumentException("defaultSlabBytes must be > 0");
        }
        this.defaultSlabBytes = defaultSlabBytes;
        this.maxPinnedBytes = Math.max(defaultSlabBytes, maxPinnedBytes);
        this.maxPooledSlabsPerDevice = Math.max(1, maxPooledSlabsPerDevice);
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

    public long totalSlabsAllocated() {
        return this.totalSlabsAllocated.get();
    }

    public long totalSlabsRecycled() {
        return this.totalSlabsRecycled.get();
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
            if (pooled.isPinned()) {
                this.pooledPinnedBytes.addAndGet(-pooled.capacity());
            }
            if (!pooled.isFreed() && pooled.capacity() >= minRequiredBytes) {
                pooled.resetForReuse();
                return pooled;
            }
            pooled.destroyNativeNow();
        }

        final int allocBytes = Math.max(this.defaultSlabBytes, align4K(minRequiredBytes));
        long nativeHandle = 0L;
        ByteBuffer directBuf = null;
        if (deviceIndex >= 0 && GoldLeafOpenClBridge.isAvailable() && tryReservePinnedBudget(allocBytes)) {
            final GoldLeafOpenClBridge.PinnedHostSlab pinned = GoldLeafOpenClBridge.allocPinnedSlab(deviceIndex, allocBytes);
            if (pinned != null) {
                nativeHandle = pinned.nativeHandle();
                directBuf = pinned.buffer().order(ByteOrder.LITTLE_ENDIAN);
            } else {
                this.livePinnedBytes.addAndGet(-allocBytes);
            }
        }
        if (directBuf == null) {
            directBuf = ByteBuffer.allocateDirect(allocBytes).order(ByteOrder.LITTLE_ENDIAN);
        }
        this.totalSlabsAllocated.incrementAndGet();
        return new ActiveSlab(this, deviceIndex, directBuf, nativeHandle);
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
        final ConcurrentLinkedDeque<ActiveSlab> freePool = this.freeSlabsByDevice.computeIfAbsent(
            slab.deviceIndex(), ignored -> new ConcurrentLinkedDeque<>()
        );
        if (slab.capacity() == this.defaultSlabBytes && freePool.size() < this.maxPooledSlabsPerDevice) {
            slab.markPooled();
            if (slab.isPinned()) {
                this.pooledPinnedBytes.addAndGet(slab.capacity());
            }
            this.totalSlabsRecycled.incrementAndGet();
            freePool.offerFirst(slab);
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
        private final int capacity;
        private int bumpCursor;
        private static final int STATE_ACTIVE = 0;
        private static final int STATE_RETIRED = 1;
        private static final int STATE_RECLAIMING = 2;
        private static final int STATE_POOLED = 3;
        private static final int STATE_FREED = 4;

        private final AtomicInteger liveRefs = new AtomicInteger();
        private final AtomicInteger gatherWritePins = new AtomicInteger();
        private final AtomicInteger state = new AtomicInteger(STATE_ACTIVE);

        ActiveSlab(
            final GoldLeafActivePinnedArena ownerArena,
            final int deviceIndex,
            final ByteBuffer buffer,
            final long nativeHandle
        ) {
            this.ownerArena = Objects.requireNonNull(ownerArena, "ownerArena");
            this.deviceIndex = deviceIndex;
            this.buffer = Objects.requireNonNull(buffer, "buffer");
            this.nativeHandle = nativeHandle;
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

        public int gatherWritePinCount() {
            return this.gatherWritePins.get();
        }

        public boolean isRetired() {
            return this.state.get() != STATE_ACTIVE;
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
            Objects.requireNonNull(owner, "owner");
            this.liveRefs.incrementAndGet();
            final ActiveSlab slabRef = this;
            return SLAB_CLEANER.register(owner, slabRef::releaseOne);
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
                if (this.liveRefs.get() == 0 && this.gatherWritePins.get() == 0) {
                    this.ownerArena.onSlabReclaimable(this);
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

        void markPooled() {
            this.state.set(STATE_POOLED);
        }

        void resetForReuse() {
            this.bumpCursor = 0;
            this.state.set(STATE_ACTIVE);
        }

        void destroyNativeNow() {
            final int prev = this.state.getAndSet(STATE_FREED);
            if (prev != STATE_FREED && this.nativeHandle != 0L) {
                GoldLeafOpenClBridge.releasePinnedSlab(this.nativeHandle);
                this.ownerArena.livePinnedBytes.addAndGet(-this.capacity);
            }
        }
    }
}
