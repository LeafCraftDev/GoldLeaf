package dev.leafcraft.goldleaf.compute;

import com.mojang.logging.LogUtils;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.lang.ref.Cleaner;
import java.nio.ByteOrder;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Unified {@code io_uring}-style persistent off-heap Submission/Completion Queue (SQ/CQ) native
 * compute ring ({@code goldleaf-ADR-049}, {@code TICKLESS-05..07}).
 *
 * <p>Replaces fragmented per-kernel FFM marshaling across {@link ParallelMobEngineCoordinator},
 * {@link ParallelPathfindingCoordinator}, {@link SectionVoxelTileArena}, {@link EntityComputeSlab},
 * {@link RegionEntityTrackerSlab}, and {@link K4PathMlpModel} with one 64-byte-aligned off-heap
 * ring of fixed 64-byte {@code GlComputeSqe} entries and 16-byte {@code GlComputeCqe} entries
 * dispatched through a single non-critical FFM doorbell ({@code gl_compute_ring_submit}).</p>
 *
 * <p>Concurrency &amp; lifecycle invariants:
 * <ul>
 *   <li>Strictly single-producer confined per Folia region {@code TickThread} or parallel worker
 *       slice ({@code F-001}, {@code DSN-1}), with acquire/release {@link VarHandle} cursors
 *       mirrored by C11 acquire/release atomics in {@code goldleaf_compute_ring.c}.</li>
 *   <li>Every synchronous submission executes inside a re-entrant {@link QsbrReclaimer#enterOnline()}
 *       frame; asynchronous GPU/NPU waves pin a single {@link QsbrReclaimer.EpochPinCounter} via
 *       {@link #pinAsyncWave()} ({@code TICKLESS-06}).</li>
 *   <li>Deterministic {@link #close()} drains pending CQEs and retires the backing
 *       {@link NativeOffHeapAllocator.NativeBlock} via {@link QsbrReclaimer#retire} if any async
 *       wave lease is still in flight ({@code DSN-2}, {@code S-002}).</li>
 * </ul>
 * </p>
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-045, goldleaf-ADR-027, goldleaf-ADR-028, ADR-115
 * @trace TICKLESS-05, TICKLESS-06, TICKLESS-07, S-001, S-002, S-004, S-005, F-001
 */
@NullMarked
public final class NativeComputeRing implements AutoCloseable {

    private static final Logger LOGGER = LogUtils.getClassLogger();

    public static final int DEFAULT_SQ_CAPACITY = 64;
    public static final int DEFAULT_AUX_BYTES = 4096;
    private static final int MIN_CAPACITY = 4;
    private static final int MAX_CAPACITY = 4096;

    /* GlComputeRing header field offsets (64 B). */
    public static final long RING_OFF_SQ_PTR = 0L;
    public static final long RING_OFF_CQ_PTR = 8L;
    public static final long RING_OFF_SQ_MASK = 16L;
    public static final long RING_OFF_CQ_MASK = 20L;
    public static final long RING_OFF_SQ_HEAD = 24L;
    public static final long RING_OFF_SQ_TAIL = 28L;
    public static final long RING_OFF_CQ_HEAD = 32L;
    public static final long RING_OFF_CQ_TAIL = 36L;
    public static final long RING_OFF_ABI_VERSION = 40L;
    public static final long RING_OFF_FLAGS = 44L;
    public static final long RING_OFF_SUBMITTED_TOTAL = 48L;
    public static final long RING_OFF_FAILED_TOTAL = 56L;

    /* GlComputeSqe field offsets (64 B). */
    private static final long SQE_OFF_OPCODE = 0L;
    private static final long SQE_OFF_FLAGS = 2L;
    private static final long SQE_OFF_ITEM_COUNT = 4L;
    private static final long SQE_OFF_USER_DATA = 8L;
    private static final long SQE_OFF_INPUT_PTR = 16L;
    private static final long SQE_OFF_OUTPUT_PTR = 24L;
    private static final long SQE_OFF_AUX_PTR = 32L;
    private static final long SQE_OFF_DESC_PTR = 40L;
    private static final long SQE_OFF_PARAM0 = 48L;
    private static final long SQE_OFF_PARAM1 = 56L;

    /* GlComputeCqe field offsets (16 B). */
    private static final long CQE_OFF_USER_DATA = 0L;
    private static final long CQE_OFF_STATUS = 8L;
    private static final long CQE_OFF_RESULT_COUNT = 12L;

    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle RING_CURSOR_VH = ValueLayout.JAVA_INT.withOrder(ByteOrder.LITTLE_ENDIAN).varHandle();

    private static final NativeOffHeapAllocator.SegmentPool RING_POOL = new NativeOffHeapAllocator.SegmentPool(
        4096L,
        256L * 1024L,
        32,
        8L * 1024L * 1024L,
        64L
    );

    private static final Set<NativeComputeRing> ACTIVE_RINGS = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<@Nullable NativeComputeRing> THREAD_LOCAL_RING = new ThreadLocal<>();

    private static final AtomicLong TOTAL_DOORBELLS = new AtomicLong();
    private static final AtomicLong TOTAL_SQES_SUBMITTED = new AtomicLong();
    private static final AtomicLong TOTAL_FAILED_CQES = new AtomicLong();
    private static final AtomicLong TOTAL_QSBR_DEFERRED_RETIREMENTS = new AtomicLong();
    private static final AtomicBoolean WARNED_FAILURE = new AtomicBoolean();

    /**
     * Pluggable backend tier selected by {@link GoldLeafWorkloadArbiter} ({@code TICKLESS-06}).
     */
    public enum Backend {
        CPU_SIMD,
        OPENCL,
        VULKAN,
        NPU_INT8,
        JAVA_FALLBACK
    }

    /**
     * Routing outcome pairing a resolved {@link Backend} with an optional arbiter GPU lease.
     */
    public record BackendRoute(
        Backend backend,
        GoldLeafWorkloadArbiter.@Nullable Lease gpuLease,
        @Nullable String spillReason
    ) implements AutoCloseable {
        @Override
        public void close() {
            if (this.gpuLease != null) {
                this.gpuLease.close();
            }
        }
    }

    /**
     * Zero-allocation completion receiver for {@link #drainCompletions(CqeConsumer)}.
     */
    @FunctionalInterface
    public interface CqeConsumer {
        void accept(long userData, int status, int resultCount);
    }

    /**
     * Reusable completion holder for zero-allocation {@link #pollNextCqe(CqeResult)}.
     */
    public static final class CqeResult {
        public long userData;
        public int status;
        public int resultCount;
    }

    /**
     * RAII async wave lease pinning one {@link QsbrReclaimer.EpochPinCounter} across an
     * asynchronous GPU/NPU ring submission ({@code TICKLESS-06}, {@code DSN-2}, {@code S-002}).
     */
    public final class AsyncWaveLease implements AutoCloseable {
        private final QsbrReclaimer.EpochPinCounter epochToken;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private AsyncWaveLease(final QsbrReclaimer.EpochPinCounter epochToken) {
            this.epochToken = epochToken;
        }

        public long epoch() {
            return this.epochToken.epoch();
        }

        public boolean isReleased() {
            return this.released.get();
        }

        @Override
        public void close() {
            if (this.released.compareAndSet(false, true)) {
                QsbrReclaimer.releaseAsyncLease(this.epochToken);
                NativeComputeRing.this.inFlightAsyncLeases.decrementAndGet();
            }
        }
    }

    private final int sqCapacity;
    private final int cqCapacity;
    private final int sqMask;
    private final int cqMask;
    private final int auxCapacityBytes;
    private final boolean pooled;

    private final NativeOffHeapAllocator.NativeBlock backingBlock;
    private final MemorySegment headerSeg;
    private final MemorySegment sqSeg;
    private final MemorySegment cqSeg;
    private final MemorySegment auxSeg;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean blockReleased = new AtomicBoolean(false);
    private final AtomicInteger inFlightAsyncLeases = new AtomicInteger(0);
    private final Cleaner.@Nullable Cleanable cleanable;

    private int localSqHead;
    private int localSqTail;
    private int localCqHead;
    private int auxWriteOffset;
    private long lastObservedNativeFailedTotal;

    public NativeComputeRing() {
        this(DEFAULT_SQ_CAPACITY, DEFAULT_SQ_CAPACITY, DEFAULT_AUX_BYTES, GoldLeafNativeBridge.GL_RING_FLAG_SINGLE_PRODUCER, true);
    }

    public NativeComputeRing(final int requestedSqCapacity, final int requestedCqCapacity) {
        this(requestedSqCapacity, requestedCqCapacity, DEFAULT_AUX_BYTES, GoldLeafNativeBridge.GL_RING_FLAG_SINGLE_PRODUCER, true);
    }

    public NativeComputeRing(
        final int requestedSqCapacity,
        final int requestedCqCapacity,
        final int requestedAuxBytes,
        final int ringFlags
    ) {
        this(requestedSqCapacity, requestedCqCapacity, requestedAuxBytes, ringFlags, true);
    }

    /**
     * Creates an unpooled {@link NativeComputeRing} whose off-heap {@link NativeOffHeapAllocator.NativeBlock}
     * is freed directly via {@code freeNow()} upon {@link #close()} (suitable for subsystems with
     * strict deterministic teardown accounting such as {@link EntityComputeSlab} and
     * {@link ParallelMobEngineCoordinator}, {@code S-002}).
     */
    public static NativeComputeRing createUnpooled(final int requestedSqCapacity, final int requestedCqCapacity) {
        return new NativeComputeRing(
            requestedSqCapacity,
            requestedCqCapacity,
            1024,
            GoldLeafNativeBridge.GL_RING_FLAG_SINGLE_PRODUCER,
            false
        );
    }

    private NativeComputeRing(
        final int requestedSqCapacity,
        final int requestedCqCapacity,
        final int requestedAuxBytes,
        final int ringFlags,
        final boolean pooled
    ) {
        this.sqCapacity = normalizePowerOfTwo(requestedSqCapacity);
        this.cqCapacity = normalizePowerOfTwo(requestedCqCapacity);
        this.sqMask = this.sqCapacity - 1;
        this.cqMask = this.cqCapacity - 1;
        this.auxCapacityBytes = alignUp64(Math.max(256, requestedAuxBytes));
        this.pooled = pooled;

        final long headerBytes = GoldLeafNativeBridge.GL_COMPUTE_RING_BYTES;
        final long sqBytes = (long) this.sqCapacity * GoldLeafNativeBridge.GL_COMPUTE_SQE_BYTES;
        final long cqBytes = alignUp64((long) this.cqCapacity * GoldLeafNativeBridge.GL_COMPUTE_CQE_BYTES);
        final long totalBytes = headerBytes + sqBytes + cqBytes + this.auxCapacityBytes;

        this.backingBlock = pooled
            ? RING_POOL.acquire(totalBytes)
            : NativeOffHeapAllocator.allocateZeroed(totalBytes, 64L, true);
        final MemorySegment base = this.backingBlock.segment();
        if (pooled) {
            base.asSlice(0L, totalBytes).fill((byte) 0);
        }

        this.headerSeg = base.asSlice(0L, headerBytes);
        this.sqSeg = base.asSlice(headerBytes, sqBytes);
        this.cqSeg = base.asSlice(headerBytes + sqBytes, (long) this.cqCapacity * GoldLeafNativeBridge.GL_COMPUTE_CQE_BYTES);
        this.auxSeg = base.asSlice(headerBytes + sqBytes + cqBytes, this.auxCapacityBytes);

        this.headerSeg.set(LONG_LE, RING_OFF_SQ_PTR, this.sqSeg.address());
        this.headerSeg.set(LONG_LE, RING_OFF_CQ_PTR, this.cqSeg.address());
        this.headerSeg.set(INT_LE, RING_OFF_SQ_MASK, this.sqMask);
        this.headerSeg.set(INT_LE, RING_OFF_CQ_MASK, this.cqMask);
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_SQ_HEAD, 0);
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_SQ_TAIL, 0);
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_CQ_HEAD, 0);
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_CQ_TAIL, 0);
        this.headerSeg.set(INT_LE, RING_OFF_ABI_VERSION, GoldLeafNativeBridge.EXPECTED_ABI_VERSION);
        this.headerSeg.set(INT_LE, RING_OFF_FLAGS, ringFlags);
        this.headerSeg.set(LONG_LE, RING_OFF_SUBMITTED_TOTAL, 0L);
        this.headerSeg.set(LONG_LE, RING_OFF_FAILED_TOTAL, 0L);

        this.cleanable = pooled
            ? NativeOffHeapAllocator.registerOwnerReleaseCleaner(this, this.backingBlock, RING_POOL, this.blockReleased)
            : null;
        ACTIVE_RINGS.add(this);
    }

    /**
     * Returns the thread-confined {@link NativeComputeRing} for the calling thread (TickThread or
     * {@code RegionReadOnlyFanOut} worker), lazily creating one if absent or closed ({@code F-001}).
     */
    public static NativeComputeRing forCurrentThread() {
        NativeComputeRing ring = THREAD_LOCAL_RING.get();
        if (ring == null || ring.isClosed()) {
            ring = new NativeComputeRing();
            THREAD_LOCAL_RING.set(ring);
        }
        return ring;
    }

    /**
     * Returns the per-region {@link NativeComputeRing} owned by {@code worldData}, lazily
     * binding it into {@link dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals#COMPUTE_RING}
     * so {@code merge}/{@code split}/{@code resetForPool}/{@code destroyForRetirement} tear it
     * down deterministically ({@code TICKLESS-07}, {@code REGION-01}, {@code REGION-06}, {@code S-002}).
     */
    public static NativeComputeRing forRegion(final @Nullable RegionizedWorldData worldData) {
        if (worldData == null) {
            return forCurrentThread();
        }
        NativeComputeRing ring = dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.COMPUTE_RING.get(worldData);
        if (ring == null || ring.isClosed()) {
            ring = new NativeComputeRing();
            dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.COMPUTE_RING.set(worldData, ring);
        }
        return ring;
    }

    /**
     * Resolves the execution backend for a ring wave using {@link GoldLeafWorkloadArbiter}
     * ({@code TICKLESS-06}). Caller must close the returned {@link BackendRoute} to release any
     * admitted GPU lease ({@code S-002}).
     */
    public static BackendRoute resolveBackend(
        final GoldLeafWorkloadArbiter.PriorityLane lane,
        final long estVramBytes,
        final int itemCount,
        final int gpuMinItems,
        final boolean gpuOpenClCapable,
        final boolean gpuVulkanCapable,
        final boolean npuCapable,
        final @Nullable OpenClFailureCircuitBreaker breaker,
        final @Nullable GoldLeafWorkloadArbiter arbiter
    ) {
        if (npuCapable && itemCount >= gpuMinItems) {
            return new BackendRoute(Backend.NPU_INT8, null, null);
        }
        if ((gpuOpenClCapable || gpuVulkanCapable) && arbiter != null && breaker != null) {
            final GoldLeafWorkloadArbiter.DispatchAdmission admission = arbiter.tryAcquireGpuDispatch(
                lane,
                estVramBytes,
                itemCount,
                gpuMinItems,
                breaker,
                System.nanoTime()
            );
            if (admission.admittedGpu() && admission.lease() != null) {
                return new BackendRoute(
                    gpuOpenClCapable ? Backend.OPENCL : Backend.VULKAN,
                    admission.lease(),
                    null
                );
            }
            final String reason = admission.spillReason() != null ? admission.spillReason().name() : "spilled";
            if (GoldLeafNativeBridge.isAvailable()) {
                return new BackendRoute(Backend.CPU_SIMD, null, reason);
            }
            return new BackendRoute(Backend.JAVA_FALLBACK, null, reason);
        }
        if (GoldLeafNativeBridge.isAvailable()) {
            return new BackendRoute(Backend.CPU_SIMD, null, null);
        }
        return new BackendRoute(Backend.JAVA_FALLBACK, null, "native-unavailable");
    }

    /**
     * Deterministically closes all active region and worker rings and drains the pooled off-heap
     * ring slab allocator ({@code S-002}, {@code DSN-2}). Invoked from
     * {@code GoldLeafBootstrap#shutdown()} prior to {@link QsbrReclaimer#drainAllOnShutdown()}.
     */
    public static void shutdownAll() {
        THREAD_LOCAL_RING.remove();
        for (final NativeComputeRing ring : ACTIVE_RINGS.toArray(new NativeComputeRing[0])) {
            ring.close();
        }
        RING_POOL.drainAll();
    }

    public static long totalDoorbells() {
        return TOTAL_DOORBELLS.get();
    }

    public static long totalSqesSubmitted() {
        return TOTAL_SQES_SUBMITTED.get();
    }

    public static long totalFailedCqes() {
        return TOTAL_FAILED_CQES.get();
    }

    public static long totalQsbrDeferredRetirements() {
        return TOTAL_QSBR_DEFERRED_RETIREMENTS.get();
    }

    public static int activeRingCount() {
        return ACTIVE_RINGS.size();
    }

    public int sqCapacity() {
        return this.sqCapacity;
    }

    public int cqCapacity() {
        return this.cqCapacity;
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    public int inFlightAsyncLeaseCount() {
        return this.inFlightAsyncLeases.get();
    }

    public MemorySegment headerSegment() {
        return this.headerSeg;
    }

    public long nativeSubmittedTotal() {
        return this.closed.get() ? 0L : this.headerSeg.get(LONG_LE, RING_OFF_SUBMITTED_TOTAL);
    }

    public long nativeFailedTotal() {
        return this.closed.get() ? 0L : this.headerSeg.get(LONG_LE, RING_OFF_FAILED_TOTAL);
    }

    public int pendingSqeCount() {
        if (this.closed.get()) {
            return 0;
        }
        final int sqHead = (int) RING_CURSOR_VH.getAcquire(this.headerSeg, RING_OFF_SQ_HEAD);
        return this.localSqTail - sqHead;
    }

    public int unreadCqeCount() {
        if (this.closed.get()) {
            return 0;
        }
        final int cqTail = (int) RING_CURSOR_VH.getAcquire(this.headerSeg, RING_OFF_CQ_TAIL);
        return cqTail - this.localCqHead;
    }

    /**
     * Acquires a single {@link QsbrReclaimer.EpochPinCounter} lease covering an asynchronous
     * GPU/NPU ring wave ({@code TICKLESS-06}, {@code DSN-2}).
     */
    public AsyncWaveLease pinAsyncWave() {
        if (this.closed.get()) {
            throw new IllegalStateException("Cannot pin async wave on closed NativeComputeRing");
        }
        this.inFlightAsyncLeases.incrementAndGet();
        if (this.closed.get()) {
            this.inFlightAsyncLeases.decrementAndGet();
            throw new IllegalStateException("NativeComputeRing closed concurrently during pinAsyncWave");
        }
        return new AsyncWaveLease(QsbrReclaimer.pinAsyncLease());
    }

    /**
     * Resets the embedded per-wave auxiliary scratch bump allocator (invoked automatically after
     * each {@link #submit()} wave completes).
     */
    public void resetAuxScratch() {
        this.auxWriteOffset = 0;
    }

    private long allocateAuxBytes(final int bytes) {
        final int aligned = alignUp64(bytes);
        if (this.auxWriteOffset + aligned > this.auxCapacityBytes) {
            return -1L;
        }
        final long off = this.auxWriteOffset;
        this.auxWriteOffset += aligned;
        return off;
    }

    /**
     * Low-level SQE enqueue helper validating ring open state and SQ capacity.
     *
     * @return {@code true} if the SQE was enqueued, {@code false} if closed or SQ is full
     */
    public boolean enqueueRawSqe(
        final int opcode,
        final int flags,
        final int itemCount,
        final long userData,
        final long inputPtr,
        final long outputPtr,
        final long auxPtr,
        final long descTablePtr,
        final long param0,
        final long param1
    ) {
        if (this.closed.get()) {
            return false;
        }
        if ((this.localSqTail - this.localSqHead) >= this.sqCapacity) {
            return false;
        }
        final long base = (long) (this.localSqTail & this.sqMask) * GoldLeafNativeBridge.GL_COMPUTE_SQE_BYTES;
        this.sqSeg.set(SHORT_LE, base + SQE_OFF_OPCODE, (short) (opcode & 0xFFFF));
        this.sqSeg.set(SHORT_LE, base + SQE_OFF_FLAGS, (short) (flags & 0xFFFF));
        this.sqSeg.set(INT_LE, base + SQE_OFF_ITEM_COUNT, itemCount);
        this.sqSeg.set(LONG_LE, base + SQE_OFF_USER_DATA, userData);
        this.sqSeg.set(LONG_LE, base + SQE_OFF_INPUT_PTR, inputPtr);
        this.sqSeg.set(LONG_LE, base + SQE_OFF_OUTPUT_PTR, outputPtr);
        this.sqSeg.set(LONG_LE, base + SQE_OFF_AUX_PTR, auxPtr);
        this.sqSeg.set(LONG_LE, base + SQE_OFF_DESC_PTR, descTablePtr);
        this.sqSeg.set(LONG_LE, base + SQE_OFF_PARAM0, param0);
        this.sqSeg.set(LONG_LE, base + SQE_OFF_PARAM1, param1);
        this.localSqTail++;
        return true;
    }

    public boolean enqueueNop(final long userData, final int itemCount) {
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_NOP,
            GoldLeafNativeBridge.GL_SQE_FLAG_NONE,
            itemCount,
            userData,
            0L, 0L, 0L, 0L, 0L, 0L
        );
    }

    public boolean enqueueMobStep(
        final long userData,
        final MemorySegment inMobs,
        final MemorySegment outMobs,
        final int startIdx,
        final int endIdx,
        final @Nullable MemorySegment players,
        final int nPlayers,
        final MemorySegment sparseGrid,
        final int worldMinY,
        final int worldMaxY,
        final int daytimeSunFlag
    ) {
        if (!isValidInt16Range(worldMinY) || !isValidInt16Range(worldMaxY)
            || startIdx < 0 || endIdx < startIdx || nPlayers < 0 || nPlayers > 0xFFFFFF) {
            return false;
        }
        final long p0 = Integer.toUnsignedLong(startIdx) | (Integer.toUnsignedLong(endIdx) << 32);
        final long p1 = ((long) (worldMinY & 0xFFFF))
            | (((long) (worldMaxY & 0xFFFF)) << 16)
            | ((Integer.toUnsignedLong(nPlayers) & 0xFFFFFFL) << 32)
            | ((Integer.toUnsignedLong(daytimeSunFlag) & 0xFFL) << 56);
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_MOB_STEP,
            GoldLeafNativeBridge.GL_SQE_FLAG_NONE,
            endIdx - startIdx,
            userData,
            inMobs.address(),
            outMobs.address(),
            players != null ? players.address() : 0L,
            sparseGrid.address(),
            p0,
            p1
        );
    }

    public boolean enqueueKinematicStep(
        final long userData,
        final MemorySegment inEntities,
        final MemorySegment outEntities,
        final int startIdx,
        final int endIdx,
        final @Nullable MemorySegment players,
        final int nPlayers,
        final MemorySegment sparseGrid,
        final int worldMinY,
        final int worldMaxY
    ) {
        if (!isValidInt16Range(worldMinY) || !isValidInt16Range(worldMaxY)
            || startIdx < 0 || endIdx < startIdx || nPlayers < 0 || nPlayers > 0xFFFFFF) {
            return false;
        }
        final long p0 = Integer.toUnsignedLong(startIdx) | (Integer.toUnsignedLong(endIdx) << 32);
        final long p1 = ((long) (worldMinY & 0xFFFF))
            | (((long) (worldMaxY & 0xFFFF)) << 16)
            | ((Integer.toUnsignedLong(nPlayers) & 0xFFFFFFL) << 32);
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_KINEMATIC_STEP,
            GoldLeafNativeBridge.GL_SQE_FLAG_NONE,
            endIdx - startIdx,
            userData,
            inEntities.address(),
            outEntities.address(),
            players != null ? players.address() : 0L,
            sparseGrid.address(),
            p0,
            p1
        );
    }

    public boolean enqueueSlabBuildCells(
        final long userData,
        final MemorySegment inBuf,
        final int cap,
        final int nEntities,
        final int modeFlags,
        final MemorySegment outCellHead,
        final MemorySegment outCellNext,
        final MemorySegment outBucketMask
    ) {
        if (this.closed.get()) {
            return false;
        }
        final long auxOff = this.allocateAuxBytes(GoldLeafNativeBridge.GL_SLAB_EVAL_AUX_BYTES);
        if (auxOff < 0L) {
            return false;
        }
        this.auxSeg.set(LONG_LE, auxOff, outCellHead.address());
        this.auxSeg.set(LONG_LE, auxOff + 8L, outCellNext.address());
        this.auxSeg.set(LONG_LE, auxOff + 16L, outBucketMask.address());
        this.auxSeg.set(INT_LE, auxOff + 24L, cap);
        this.auxSeg.set(INT_LE, auxOff + 28L, nEntities);
        this.auxSeg.set(INT_LE, auxOff + 32L, 0);
        this.auxSeg.set(INT_LE, auxOff + 36L, 0);
        this.auxSeg.set(INT_LE, auxOff + 40L, modeFlags);
        this.auxSeg.set(INT_LE, auxOff + 44L, 0);
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_KINEMATIC_STEP,
            GoldLeafNativeBridge.GL_SQE_FLAG_SLAB_BUILD_CELLS,
            nEntities,
            userData,
            inBuf.address(),
            0L,
            this.auxSeg.address() + auxOff,
            0L,
            0L,
            0L
        );
    }

    public boolean enqueueSlabEvalK1K2K3(
        final long userData,
        final MemorySegment inBuf,
        final MemorySegment outBuf,
        final int cap,
        final int nEntities,
        final int startIdx,
        final int endIdx,
        final int nPlayers,
        final int nArchetypes,
        final int modeFlags,
        final @Nullable MemorySegment extCellHead,
        final @Nullable MemorySegment extCellNext,
        final int extBucketMask,
        final @Nullable MemorySegment optVoxelGrid
    ) {
        if (this.closed.get() || startIdx < 0 || endIdx < startIdx) {
            return false;
        }
        final long auxOff = this.allocateAuxBytes(GoldLeafNativeBridge.GL_SLAB_EVAL_AUX_BYTES);
        if (auxOff < 0L) {
            return false;
        }
        this.auxSeg.set(LONG_LE, auxOff, extCellHead != null ? extCellHead.address() : 0L);
        this.auxSeg.set(LONG_LE, auxOff + 8L, extCellNext != null ? extCellNext.address() : 0L);
        this.auxSeg.set(LONG_LE, auxOff + 16L, 0L);
        this.auxSeg.set(INT_LE, auxOff + 24L, cap);
        this.auxSeg.set(INT_LE, auxOff + 28L, nEntities);
        this.auxSeg.set(INT_LE, auxOff + 32L, nPlayers);
        this.auxSeg.set(INT_LE, auxOff + 36L, nArchetypes);
        this.auxSeg.set(INT_LE, auxOff + 40L, modeFlags);
        this.auxSeg.set(INT_LE, auxOff + 44L, extBucketMask);
        final long p0 = Integer.toUnsignedLong(startIdx) | (Integer.toUnsignedLong(endIdx) << 32);
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_KINEMATIC_STEP,
            GoldLeafNativeBridge.GL_SQE_FLAG_SLAB_K1K2K3,
            endIdx - startIdx,
            userData,
            inBuf.address(),
            outBuf.address(),
            this.auxSeg.address() + auxOff,
            optVoxelGrid != null ? optVoxelGrid.address() : 0L,
            p0,
            0L
        );
    }

    public boolean enqueueSparseVoxelAStar(
        final long userData,
        final MemorySegment sparseGrid,
        final int worldMinY,
        final int worldMaxY,
        final MemorySegment reqs,
        final MemorySegment results,
        final MemorySegment outXyzPool,
        final int strideNodes,
        final int startIdx,
        final int endIdx
    ) {
        if (!isValidInt16Range(worldMinY) || !isValidInt16Range(worldMaxY)
            || startIdx < 0 || endIdx < startIdx || strideNodes <= 0) {
            return false;
        }
        final long p0 = Integer.toUnsignedLong(startIdx) | (Integer.toUnsignedLong(endIdx) << 32);
        final long p1 = ((long) (worldMinY & 0xFFFF))
            | (((long) (worldMaxY & 0xFFFF)) << 16)
            | (Integer.toUnsignedLong(strideNodes) << 32);
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_VOXEL_ASTAR,
            GoldLeafNativeBridge.GL_SQE_FLAG_NONE,
            endIdx - startIdx,
            userData,
            reqs.address(),
            results.address(),
            outXyzPool.address(),
            sparseGrid.address(),
            p0,
            p1
        );
    }

    public boolean enqueueSingleVoxelAStar(
        final long userData,
        final MemorySegment gridView,
        final int startX, final int startY, final int startZ,
        final int goalX, final int goalY, final int goalZ,
        final float mobWidth, final float mobHeight, final int maxFall,
        final int maxNodes, final int reachDist,
        final MemorySegment outXyz,
        final int maxOutNodes,
        final MemorySegment outLen
    ) {
        if (this.closed.get() || maxOutNodes <= 0) {
            return false;
        }
        final long auxOff = this.allocateAuxBytes(GoldLeafNativeBridge.GL_SPARSE_PATH_REQ_BYTES);
        if (auxOff < 0L) {
            return false;
        }
        this.auxSeg.set(INT_LE, auxOff, startX);
        this.auxSeg.set(INT_LE, auxOff + 4L, startY);
        this.auxSeg.set(INT_LE, auxOff + 8L, startZ);
        this.auxSeg.set(INT_LE, auxOff + 12L, goalX);
        this.auxSeg.set(INT_LE, auxOff + 16L, goalY);
        this.auxSeg.set(INT_LE, auxOff + 20L, goalZ);
        this.auxSeg.set(FLOAT_LE, auxOff + 24L, mobWidth);
        this.auxSeg.set(FLOAT_LE, auxOff + 28L, mobHeight);
        this.auxSeg.set(INT_LE, auxOff + 32L, maxFall);
        this.auxSeg.set(INT_LE, auxOff + 36L, maxNodes);
        this.auxSeg.set(INT_LE, auxOff + 40L, reachDist);
        this.auxSeg.set(INT_LE, auxOff + 44L, maxOutNodes);
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_VOXEL_ASTAR,
            GoldLeafNativeBridge.GL_SQE_FLAG_SINGLE_GRID_ASTAR,
            1,
            userData,
            this.auxSeg.address() + auxOff,
            outLen.address(),
            outXyz.address(),
            gridView.address(),
            Integer.toUnsignedLong(maxOutNodes),
            0L
        );
    }

    public boolean enqueueTrackerDelta(
        final long userData,
        final MemorySegment inRecords64,
        final MemorySegment outFlags,
        final int count
    ) {
        if (count < 0) {
            return false;
        }
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_TRACKER_DELTA,
            GoldLeafNativeBridge.GL_SQE_FLAG_NONE,
            count,
            userData,
            inRecords64.address(),
            outFlags.address(),
            0L,
            0L,
            0L,
            0L
        );
    }

    public boolean enqueueK4Int8Infer(
        final long userData,
        final MemorySegment xIn,
        final @Nullable MemorySegment outLogits,
        final @Nullable MemorySegment outPacked,
        final MemorySegment modelDesc80,
        final int sampleCount
    ) {
        if (sampleCount <= 0 || (outLogits == null && outPacked == null)) {
            return false;
        }
        return this.enqueueRawSqe(
            GoldLeafNativeBridge.GL_OP_K4_INT8_INFER,
            GoldLeafNativeBridge.GL_SQE_FLAG_NONE,
            sampleCount,
            userData,
            xIn.address(),
            outLogits != null ? outLogits.address() : 0L,
            outPacked != null ? outPacked.address() : 0L,
            modelDesc80.address(),
            0L,
            0L
        );
    }

    /**
     * Rings the single non-critical FFM doorbell ({@code gl_compute_ring_submit}) under a
     * re-entrant {@link QsbrReclaimer#enterOnline()} read-side frame ({@code TICKLESS-05},
     * {@code TICKLESS-06}, {@code DSN-1}).
     *
     * @return {@link GoldLeafNativeBridge#GL_OK} on successful wave execution, or a negative
     *         {@code GL_ERR_*} code (in which case unsubmitted SQEs are rolled back so the ring
     *         remains consistent for subsequent callers)
     */
    public int submit() {
        if (this.closed.get()) {
            return GoldLeafNativeBridge.GL_ERR_UNAVAILABLE;
        }
        final int pending = this.localSqTail - this.localSqHead;
        if (pending == 0) {
            this.auxWriteOffset = 0;
            return GoldLeafNativeBridge.GL_OK;
        }

        /* Release all SQE payload writes before ringing the native doorbell (DSN-1). */
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_SQ_TAIL, this.localSqTail);

        QsbrReclaimer.enterOnline();
        final int rc;
        try {
            rc = GoldLeafNativeBridge.computeRingSubmit(this.headerSeg, this.localSqTail);
        } finally {
            QsbrReclaimer.exitToQuiescent();
            this.auxWriteOffset = 0;
        }

        final int postHead = (int) RING_CURSOR_VH.getAcquire(this.headerSeg, RING_OFF_SQ_HEAD);
        this.localSqHead = postHead;
        if (rc != GoldLeafNativeBridge.GL_OK) {
            /* Roll back producer cursor to consumed sq_head so the ring never wedges (S-004). */
            this.localSqTail = postHead;
            RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_SQ_TAIL, postHead);
            TOTAL_FAILED_CQES.addAndGet(Math.max(1, pending));
            warnFailureOnce("NativeComputeRing doorbell failed with rc=" + rc + "; failing closed to Java fallback");
            return rc;
        }

        TOTAL_DOORBELLS.incrementAndGet();
        TOTAL_SQES_SUBMITTED.addAndGet(pending);
        return GoldLeafNativeBridge.GL_OK;
    }

    /**
     * Drains all completed CQEs produced since the last drain and invokes {@code consumer} in
     * exact submission order with zero heap allocation.
     *
     * @return number of CQEs drained
     */
    public int drainCompletions(final @Nullable CqeConsumer consumer) {
        if (this.closed.get()) {
            return 0;
        }
        final int cqTail = (int) RING_CURSOR_VH.getAcquire(this.headerSeg, RING_OFF_CQ_TAIL);
        int head = this.localCqHead;
        final int count = cqTail - head;
        if (count == 0) {
            return 0;
        }
        final long nativeFailed = this.headerSeg.get(LONG_LE, RING_OFF_FAILED_TOTAL);
        if (consumer == null && nativeFailed == this.lastObservedNativeFailedTotal) {
            /* Fast O(1) drain when caller needs no per-CQE callback and native reported 0 new failures. */
            this.localCqHead = cqTail;
            RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_CQ_HEAD, cqTail);
            return count;
        }
        int drained = 0;
        while (head != cqTail) {
            final long base = (long) (head & this.cqMask) * GoldLeafNativeBridge.GL_COMPUTE_CQE_BYTES;
            final long userData = this.cqSeg.get(LONG_LE, base + CQE_OFF_USER_DATA);
            final int status = this.cqSeg.get(INT_LE, base + CQE_OFF_STATUS);
            final int resultCount = this.cqSeg.get(INT_LE, base + CQE_OFF_RESULT_COUNT);
            if (status < 0) {
                TOTAL_FAILED_CQES.incrementAndGet();
                warnFailureOnce("NativeComputeRing CQE failed (status=" + status + ", userData=" + userData + ")");
            }
            if (consumer != null) {
                consumer.accept(userData, status, resultCount);
            }
            head++;
            drained++;
        }
        this.lastObservedNativeFailedTotal = nativeFailed;
        this.localCqHead = head;
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_CQ_HEAD, head);
        return drained;
    }

    /**
     * Polls a single CQE into {@code out} without allocating.
     *
     * @return {@code true} if a CQE was available and copied into {@code out}
     */
    public boolean pollNextCqe(final CqeResult out) {
        if (this.closed.get()) {
            return false;
        }
        final int cqTail = (int) RING_CURSOR_VH.getAcquire(this.headerSeg, RING_OFF_CQ_TAIL);
        if (this.localCqHead == cqTail) {
            return false;
        }
        final long base = (long) (this.localCqHead & this.cqMask) * GoldLeafNativeBridge.GL_COMPUTE_CQE_BYTES;
        out.userData = this.cqSeg.get(LONG_LE, base + CQE_OFF_USER_DATA);
        out.status = this.cqSeg.get(INT_LE, base + CQE_OFF_STATUS);
        out.resultCount = this.cqSeg.get(INT_LE, base + CQE_OFF_RESULT_COUNT);
        if (out.status < 0) {
            TOTAL_FAILED_CQES.incrementAndGet();
            warnFailureOnce("NativeComputeRing CQE failed (status=" + out.status + ", userData=" + out.userData + ")");
        }
        this.localCqHead++;
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_CQ_HEAD, this.localCqHead);
        return true;
    }

    /**
     * Convenience helper submitting the single enqueued SQE and returning its CQE status (or the
     * negative doorbell error code if submission failed).
     */
    public int submitSingleAndPollStatus() {
        final int rc = this.submit();
        if (rc != GoldLeafNativeBridge.GL_OK) {
            return rc;
        }
        final int cqTail = (int) RING_CURSOR_VH.getAcquire(this.headerSeg, RING_OFF_CQ_TAIL);
        if (this.localCqHead == cqTail) {
            return GoldLeafNativeBridge.GL_ERR_CORRUPT;
        }
        final long base = (long) (this.localCqHead & this.cqMask) * GoldLeafNativeBridge.GL_COMPUTE_CQE_BYTES;
        final int status = this.cqSeg.get(INT_LE, base + CQE_OFF_STATUS);
        final long userData = this.cqSeg.get(LONG_LE, base + CQE_OFF_USER_DATA);
        this.localCqHead++;
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_CQ_HEAD, this.localCqHead);
        if (status < 0) {
            TOTAL_FAILED_CQES.incrementAndGet();
            warnFailureOnce("NativeComputeRing single SQE failed (status=" + status + ", userData=" + userData + ")");
        }
        return status;
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        ACTIVE_RINGS.remove(this);
        if (THREAD_LOCAL_RING.get() == this) {
            THREAD_LOCAL_RING.remove();
        }
        /* Advance cq_head past any unread synchronous completions before freeing (DSN-2). */
        final int cqTail = (int) RING_CURSOR_VH.getAcquire(this.headerSeg, RING_OFF_CQ_TAIL);
        this.localCqHead = cqTail;
        RING_CURSOR_VH.setRelease(this.headerSeg, RING_OFF_CQ_HEAD, cqTail);

        if (this.blockReleased.compareAndSet(false, true)) {
            if (this.inFlightAsyncLeases.get() > 0) {
                /* Async GPU/NPU wave still holds an EpochPinCounter: defer free via QSBR (DSN-2, S-002). */
                TOTAL_QSBR_DEFERRED_RETIREMENTS.incrementAndGet();
                QsbrReclaimer.retire(this.backingBlock, this.pooled ? RING_POOL : null);
            } else if (this.pooled) {
                RING_POOL.release(this.backingBlock);
            } else {
                this.backingBlock.freeNow();
            }
        }
        if (this.cleanable != null) {
            this.cleanable.clean();
        }
    }

    private static void warnFailureOnce(final String message) {
        if (WARNED_FAILURE.compareAndSet(false, true)) {
            LOGGER.warn("[GoldLeafComputeRing S-004] {}", message);
        }
    }

    private static boolean isValidInt16Range(final int v) {
        return v >= Short.MIN_VALUE && v <= Short.MAX_VALUE;
    }

    private static int normalizePowerOfTwo(final int requested) {
        final int clamped = Math.max(MIN_CAPACITY, Math.min(MAX_CAPACITY, requested));
        if ((clamped & (clamped - 1)) == 0) {
            return clamped;
        }
        final int next = Integer.highestOneBit(clamped) << 1;
        return Math.min(MAX_CAPACITY, Math.max(MIN_CAPACITY, next));
    }

    private static int alignUp64(final int bytes) {
        return (bytes + 63) & ~63;
    }

    private static long alignUp64(final long bytes) {
        return (bytes + 63L) & ~63L;
    }
}
