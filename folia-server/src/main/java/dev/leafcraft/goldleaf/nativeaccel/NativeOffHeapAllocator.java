package dev.leafcraft.goldleaf.nativeaccel;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Deterministic off-heap native memory allocator and bounded power-of-two segment pool backed by
 * standard C {@code calloc}/{@code free} via JDK 25 FFM ({@code goldleaf-ADR-028},
 * {@code goldleaf-ADR-030}, {@code S-002}, {@code S-004}).
 *
 * <p>Bypasses JVM {@code DirectByteBuffer} {@code Bits.reserveMemory} accounting (preventing
 * {@code -XX:MaxDirectMemorySize} exhaustion and synchronous STW {@code System.gc()} pauses) and
 * avoids per-region/per-slab {@code Arena.ofShared().close()} calls (preventing HotSpot global
 * {@code CloseScopedMemory} thread handshakes across Folia region threads). Every allocated
 * {@link NativeBlock} enforces exactly-once native release via an {@link AtomicBoolean} guard.</p>
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-030, goldleaf-ADR-035
 * @trace S-002, S-004, S-005
 */
@NullMarked
public final class NativeOffHeapAllocator {

    private static final Logger LOGGER = Logger.getLogger(NativeOffHeapAllocator.class.getName());
    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;
    private static final long RECLAIM_MIN_INTERVAL_NANOS = 2_000_000L;

    private static final Cleaner CLEANER = Cleaner.create();
    private static final AtomicLong LIVE_ALLOCATED_BYTES = new AtomicLong();
    private static final AtomicLong RESERVED_OFFHEAP_BYTES = new AtomicLong();
    private static final AtomicLong PEAK_RESERVED_OFFHEAP_BYTES = new AtomicLong();
    private static final AtomicLong BUDGET_SPILLS = new AtomicLong();
    private static final AtomicLong TOTAL_ALLOCATIONS = new AtomicLong();
    private static final AtomicLong TOTAL_FREES = new AtomicLong();
    private static final AtomicLong FREED_BYTES_SINCE_TRIM = new AtomicLong();
    private static final AtomicLong LAST_TRIM_NANOS = new AtomicLong(Long.MIN_VALUE);
    private static final AtomicLong TOTAL_NATIVE_TRIMS = new AtomicLong();
    private static final AtomicLong LAST_RECLAIM_NANOS = new AtomicLong(Long.MIN_VALUE);
    private static final AtomicLong LAST_GPU_RECLAIM_NANOS = new AtomicLong(Long.MIN_VALUE);
    private static final ThreadLocal<Boolean> IN_RECLAIM = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_GPU_WRITER_RECLAIM = new ThreadLocal<>();
    private static final CopyOnWriteArrayList<LongConsumer> RECLAIM_HOOKS = new CopyOnWriteArrayList<>();
    private static volatile @Nullable LongSupplier globalBudgetSupplier;
    private static volatile long globalBudgetOverrideBytes = -1L;
    private static volatile @Nullable LongSupplier gpuWriterHeadroomSupplier;
    private static volatile long gpuWriterHeadroomOverrideBytes = -1L;

    private static final MethodHandle CALLOC;
    private static final MethodHandle FREE;
    private static final @Nullable MethodHandle MALLOC_TRIM;

    static {
        final Linker linker = Linker.nativeLinker();
        final SymbolLookup stdlib = linker.defaultLookup();
        final MemorySegment callocSym = stdlib.find("calloc")
            .orElseThrow(() -> new ExceptionInInitializerError("Standard C symbol 'calloc' not found"));
        final MemorySegment freeSym = stdlib.find("free")
            .orElseThrow(() -> new ExceptionInInitializerError("Standard C symbol 'free' not found"));
        CALLOC = linker.downcallHandle(
            callocSym,
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG)
        );
        FREE = linker.downcallHandle(
            freeSym,
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
        );
        MALLOC_TRIM = stdlib.find("malloc_trim")
            .map(sym -> linker.downcallHandle(
                sym,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
            ))
            .orElse(null);
    }

    private NativeOffHeapAllocator() {
    }

    /**
     * Current live off-heap bytes allocated via this allocator and not yet passed to {@code free}.
     */
    public static long liveAllocatedBytes() {
        return LIVE_ALLOCATED_BYTES.get();
    }

    public static long totalAllocations() {
        return TOTAL_ALLOCATIONS.get();
    }

    public static long totalFrees() {
        return TOTAL_FREES.get();
    }

    /**
     * Returns {@code true} when glibc {@code malloc_trim(0)} is available on the current OS.
     */
    public static boolean isNativeTrimSupported() {
        return MALLOC_TRIM != null;
    }

    public static long totalNativeTrims() {
        return TOTAL_NATIVE_TRIMS.get();
    }

    public static long freedBytesSinceLastTrim() {
        return FREED_BYTES_SINCE_TRIM.get();
    }

    /**
     * Current total reserved off-heap bytes across all live {@link NativeBlock} allocations and
     * external OpenCL-pinned reservations tracked by the Global CAS Ledger ({@code S-002}).
     */
    public static long totalReservedOffHeapBytes() {
        return Math.max(0L, RESERVED_OFFHEAP_BYTES.get());
    }

    /**
     * High-water mark of {@link #totalReservedOffHeapBytes()} observed since startup or the last
     * {@link #resetBudgetTelemetryForTest()} call.
     */
    public static long peakReservedOffHeapBytes() {
        return PEAK_RESERVED_OFFHEAP_BYTES.get();
    }

    /**
     * Cumulative count of budgeted allocation or external reservation attempts that failed closed
     * after exhausting the Global CAS Ledger and reclaim cascade ({@code S-004}).
     */
    public static long budgetSpills() {
        return BUDGET_SPILLS.get();
    }

    /**
     * Resolves the effective global off-heap hard byte ceiling. Returns {@link Long#MAX_VALUE}
     * only when explicitly configured as unlimited ({@code 0}).
     */
    public static long effectiveGlobalOffHeapBudgetBytes() {
        final long override = globalBudgetOverrideBytes;
        if (override == 0L) {
            return Long.MAX_VALUE;
        }
        if (override > 0L) {
            return override;
        }
        final LongSupplier supplier = globalBudgetSupplier;
        if (supplier != null) {
            final long supplied = supplier.getAsLong();
            return supplied <= 0L ? Long.MAX_VALUE : supplied;
        }
        final long maxHeap = Runtime.getRuntime().maxMemory();
        if (maxHeap > 0L && maxHeap <= GIB) {
            return 64L * MIB;
        }
        if (maxHeap > 0L && maxHeap <= 4L * GIB) {
            return 256L * MIB;
        }
        return 512L * MIB;
    }

    /**
     * Returns the current unified off-heap budget occupancy ratio in {@code [0.0, 1.0]}.
     */
    public static double globalBudgetOccupancyRatio() {
        final long budget = effectiveGlobalOffHeapBudgetBytes();
        if (budget == Long.MAX_VALUE || budget <= 0L) {
            return 0.0D;
        }
        final long reserved = RESERVED_OFFHEAP_BYTES.get();
        if (reserved <= 0L) {
            return 0.0D;
        }
        return Math.min(1.0D, (double) reserved / (double) budget);
    }

    /**
     * Resolves the dedicated byte band inside {@link #effectiveGlobalOffHeapBudgetBytes()} reserved
     * exclusively for GPU DMA writer slabs ({@code goldleaf-ADR-053}). Returns {@code 0} when the
     * global budget is unlimited, on CPU-only hosts, or when explicitly disabled, and is clamped to
     * at most half of the global ceiling so standard residency callers always retain at least 50%.
     */
    public static long effectiveGpuWriterHeadroomBytes() {
        final long budget = effectiveGlobalOffHeapBudgetBytes();
        if (budget == Long.MAX_VALUE || budget <= 0L) {
            return 0L;
        }
        final long override = gpuWriterHeadroomOverrideBytes;
        final long raw;
        if (override >= 0L) {
            raw = override;
        } else {
            final LongSupplier supplier = gpuWriterHeadroomSupplier;
            raw = supplier != null ? Math.max(0L, supplier.getAsLong()) : 0L;
        }
        return Math.min(raw, budget / 2L);
    }

    /**
     * Resolves the standard (non-GPU-writer) budgeted off-heap ceiling:
     * {@code effectiveGlobalOffHeapBudgetBytes() - effectiveGpuWriterHeadroomBytes()}.
     */
    public static long effectiveStandardOffHeapBudgetBytes() {
        final long budget = effectiveGlobalOffHeapBudgetBytes();
        if (budget == Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return Math.max(0L, budget - effectiveGpuWriterHeadroomBytes());
    }

    /**
     * Returns {@code true} when unified reserved off-heap bytes have reached or exceeded the
     * standard (non-GPU-writer) budget ceiling ({@code B - H}).
     */
    public static boolean isOverStandardBudget() {
        final long budget = effectiveStandardOffHeapBudgetBytes();
        return budget != Long.MAX_VALUE && RESERVED_OFFHEAP_BYTES.get() >= budget;
    }

    /**
     * Returns {@code true} when unified reserved off-heap bytes have reached or exceeded the
     * effective global budget ceiling.
     */
    public static boolean isOverGlobalBudget() {
        final long budget = effectiveGlobalOffHeapBudgetBytes();
        return budget != Long.MAX_VALUE && RESERVED_OFFHEAP_BYTES.get() >= budget;
    }

    /**
     * Registers the default supplier for {@link #effectiveGlobalOffHeapBudgetBytes()} (typically
     * {@code GoldLeafActivePinnedArena.global()::effectiveMaxTotalOffHeapBytes}).
     */
    public static void setDefaultGlobalBudgetSupplier(final @Nullable LongSupplier supplier) {
        globalBudgetSupplier = supplier;
    }

    /**
     * Overrides the global off-heap budget ceiling ({@code > 0} hard byte cap, {@code 0}
     * unlimited, {@code < 0} revert to default supplier).
     */
    public static void setGlobalBudgetOverrideBytes(final long bytes) {
        globalBudgetOverrideBytes = bytes;
    }

    /**
     * Registers the default supplier for {@link #effectiveGpuWriterHeadroomBytes()} (typically
     * {@code GoldLeafActivePinnedArena.global()::effectiveGpuWriterHeadroomBytes}).
     */
    public static void setDefaultGpuWriterHeadroomSupplier(final @Nullable LongSupplier supplier) {
        gpuWriterHeadroomSupplier = supplier;
    }

    /**
     * Overrides the dedicated GPU writer-slab headroom band ({@code > 0} fixed bytes clamped to
     * half the global ceiling, {@code 0} disabled, {@code < 0} revert to default supplier).
     */
    public static void setGpuWriterHeadroomOverrideBytes(final long bytes) {
        gpuWriterHeadroomOverrideBytes = bytes;
    }

    /**
     * Returns {@code true} when the current thread is executing inside a reclaim callback triggered
     * by a GPU writer-slab reservation (allowing reclaim hooks to protect recycled GPU slabs from
     * non-GPU eviction).
     */
    public static boolean isCurrentReclaimForGpuWriter() {
        return Boolean.TRUE.equals(IN_GPU_WRITER_RECLAIM.get());
    }

    /**
     * Resets peak/spill telemetry and reclaim rate-limiting state for deterministic unit tests.
     */
    public static void resetBudgetTelemetryForTest() {
        PEAK_RESERVED_OFFHEAP_BYTES.set(Math.max(0L, RESERVED_OFFHEAP_BYTES.get()));
        BUDGET_SPILLS.set(0L);
        LAST_RECLAIM_NANOS.set(Long.MIN_VALUE);
        LAST_GPU_RECLAIM_NANOS.set(Long.MIN_VALUE);
    }

    /**
     * Registers a reclaim callback invoked (rate-limited, non-reentrant) before budgeted off-heap
     * allocations fail closed ({@code S-004}, {@code S-005}).
     */
    public static void registerReclaimHook(final LongConsumer hook) {
        Objects.requireNonNull(hook, "hook");
        RECLAIM_HOOKS.addIfAbsent(hook);
    }

    /**
     * Unregisters a previously registered reclaim callback.
     */
    public static void unregisterReclaimHook(final LongConsumer hook) {
        Objects.requireNonNull(hook, "hook");
        RECLAIM_HOOKS.remove(hook);
    }

    /**
     * Idempotent {@link AutoCloseable} reservation token representing external native memory (such
     * as OpenCL-pinned {@code CL_MEM_ALLOC_HOST_PTR} slabs) accounted in the Global CAS Ledger.
     * Enforces exact-once release via an {@link AtomicBoolean} guard ({@code S-002}).
     */
    public static final class ExternalReservation implements AutoCloseable {
        private final long reservedBytes;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private ExternalReservation(final long reservedBytes) {
            this.reservedBytes = reservedBytes;
        }

        public long reservedBytes() {
            return this.reservedBytes;
        }

        public boolean isReleased() {
            return this.released.get();
        }

        @Override
        public void close() {
            if (this.released.compareAndSet(false, true)) {
                RESERVED_OFFHEAP_BYTES.addAndGet(-this.reservedBytes);
            }
        }
    }

    /**
     * Atomically reserves {@code bytes} in the Global CAS Ledger for standard external native
     * allocations (capped at {@link #effectiveStandardOffHeapBudgetBytes()}). Invokes registered
     * reclaim hooks before failing closed and returning {@code null} ({@code S-002}, {@code S-004}).
     */
    public static @Nullable ExternalReservation tryReserveExternalBytes(final long bytes) {
        return tryReserveExternalBytesInternal(bytes, false);
    }

    /**
     * GPU writer-slab variant of {@link #tryReserveExternalBytes(long)} allowed to draw from the
     * dedicated {@link #effectiveGpuWriterHeadroomBytes()} band up to the hard global ceiling
     * {@link #effectiveGlobalOffHeapBudgetBytes()} ({@code goldleaf-ADR-053}, {@code S-002},
     * {@code S-004}).
     */
    public static @Nullable ExternalReservation tryReserveExternalBytesForGpuWriter(final long bytes) {
        return tryReserveExternalBytesInternal(bytes, true);
    }

    private static @Nullable ExternalReservation tryReserveExternalBytesInternal(
        final long bytes,
        final boolean forGpuWriter
    ) {
        if (bytes <= 0L) {
            throw new IllegalArgumentException("bytes must be > 0, got " + bytes);
        }
        if (!tryReserveInternalBytes(bytes, forGpuWriter)) {
            return null;
        }
        return new ExternalReservation(bytes);
    }

    /**
     * Unbounded external reservation for structural/legacy callers that must still keep the Global
     * CAS Ledger exact on release ({@code S-002}).
     */
    public static ExternalReservation reserveExternalBytesUnbounded(final long bytes) {
        if (bytes <= 0L) {
            throw new IllegalArgumentException("bytes must be > 0, got " + bytes);
        }
        addReservedBytesUnbounded(bytes);
        return new ExternalReservation(bytes);
    }

    private static void addReservedBytesUnbounded(final long bytes) {
        final long next = RESERVED_OFFHEAP_BYTES.addAndGet(bytes);
        updatePeakReserved(next);
    }

    private static void updatePeakReserved(final long candidate) {
        while (true) {
            final long prev = PEAK_RESERVED_OFFHEAP_BYTES.get();
            if (candidate <= prev) {
                return;
            }
            if (PEAK_RESERVED_OFFHEAP_BYTES.compareAndSet(prev, candidate)) {
                return;
            }
        }
    }

    private static boolean tryCasReserve(final long bytes, final boolean forGpuWriter) {
        final long budget = forGpuWriter
            ? effectiveGlobalOffHeapBudgetBytes()
            : effectiveStandardOffHeapBudgetBytes();
        while (true) {
            final long cur = RESERVED_OFFHEAP_BYTES.get();
            if (budget != Long.MAX_VALUE && cur > budget - bytes) {
                return false;
            }
            final long next = cur + bytes;
            if (RESERVED_OFFHEAP_BYTES.compareAndSet(cur, next)) {
                updatePeakReserved(next);
                return true;
            }
        }
    }

    private static boolean triggerReclaimCascade(final long targetBytes, final boolean forGpuWriter) {
        if (Boolean.TRUE.equals(IN_RECLAIM.get()) || RECLAIM_HOOKS.isEmpty()) {
            return false;
        }
        final AtomicLong lastReclaim = forGpuWriter ? LAST_GPU_RECLAIM_NANOS : LAST_RECLAIM_NANOS;
        final long now = System.nanoTime();
        while (true) {
            final long last = lastReclaim.get();
            if (last != Long.MIN_VALUE && (now - last) < RECLAIM_MIN_INTERVAL_NANOS) {
                return false;
            }
            if (lastReclaim.compareAndSet(last, now)) {
                break;
            }
        }
        IN_RECLAIM.set(Boolean.TRUE);
        if (forGpuWriter) {
            IN_GPU_WRITER_RECLAIM.set(Boolean.TRUE);
        }
        try {
            for (final LongConsumer hook : RECLAIM_HOOKS) {
                try {
                    hook.accept(targetBytes);
                } catch (final RuntimeException e) {
                    LOGGER.log(Level.WARNING, "Off-heap reclaim hook failed", e);
                }
            }
            return true;
        } finally {
            IN_RECLAIM.remove();
            if (forGpuWriter) {
                IN_GPU_WRITER_RECLAIM.remove();
            }
        }
    }

    private static boolean tryReserveInternalBytes(final long bytes, final boolean forGpuWriter) {
        if (tryCasReserve(bytes, forGpuWriter)) {
            return true;
        }
        if (triggerReclaimCascade(bytes, forGpuWriter) && tryCasReserve(bytes, forGpuWriter)) {
            return true;
        }
        BUDGET_SPILLS.incrementAndGet();
        return false;
    }

    private static boolean tryReserveInternalBytes(final long bytes) {
        return tryReserveInternalBytes(bytes, false);
    }

    /**
     * Requests the native allocator to return unused free-list pages to the OS ({@code S-002}).
     * Call strictly off Folia region tick threads ({@code S-005}).
     *
     * @return {@code true} if {@code malloc_trim(0)} ran and reported pages released to the OS
     */
    public static boolean trimNativeHeapNow() {
        if (MALLOC_TRIM == null) {
            return false;
        }
        FREED_BYTES_SINCE_TRIM.set(0L);
        LAST_TRIM_NANOS.set(System.nanoTime());
        TOTAL_NATIVE_TRIMS.incrementAndGet();
        return callMallocTrim(0L) != 0;
    }

    /**
     * Lock-free rate-limited native heap trim triggered off-tick after freeing off-heap slabs or
     * chunk light blocks ({@code S-002}, {@code S-005}).
     *
     * @return {@code true} when a trim ran (regardless of whether glibc reclaimed additional pages)
     */
    public static boolean maybeTrimNativeHeap(
        final long minFreedBytes,
        final long minIntervalNanos,
        final long nowNanos
    ) {
        if (minFreedBytes < 0L) {
            throw new IllegalArgumentException("minFreedBytes must be >= 0, got " + minFreedBytes);
        }
        if (minIntervalNanos < 0L) {
            throw new IllegalArgumentException("minIntervalNanos must be >= 0, got " + minIntervalNanos);
        }
        if (MALLOC_TRIM == null) {
            return false;
        }
        if (FREED_BYTES_SINCE_TRIM.get() < minFreedBytes) {
            return false;
        }
        while (true) {
            final long last = LAST_TRIM_NANOS.get();
            if (last != Long.MIN_VALUE && (nowNanos - last) < minIntervalNanos) {
                return false;
            }
            if (LAST_TRIM_NANOS.compareAndSet(last, nowNanos)) {
                FREED_BYTES_SINCE_TRIM.set(0L);
                TOTAL_NATIVE_TRIMS.incrementAndGet();
                callMallocTrim(0L);
                return true;
            }
        }
    }

    /**
     * Allocates a zero-initialized off-heap block of {@code sizeBytes} aligned to
     * {@code alignment} (a power of two, {@code >= 1}).
     *
     * @param sizeBytes       requested usable byte length ({@code > 0})
     * @param alignment       required base alignment in bytes (power of two, {@code >= 1})
     * @param registerCleaner when {@code true}, registers a fallback {@link Cleaner} to free the
     *                        block if the owner fails to invoke {@link NativeBlock#freeNow()}
     * @throws OutOfMemoryError if native {@code calloc} returns {@code NULL} ({@code S-004})
     */
    public static NativeBlock allocateZeroed(
        final long sizeBytes,
        final long alignment,
        final boolean registerCleaner
    ) {
        if (sizeBytes <= 0L) {
            throw new IllegalArgumentException("sizeBytes must be > 0, got " + sizeBytes);
        }
        if (alignment <= 0L || (alignment & (alignment - 1L)) != 0L) {
            throw new IllegalArgumentException("alignment must be a positive power of two, got " + alignment);
        }

        final long allocBytes;
        final long rawAddr;
        final long alignedAddr;
        if (alignment <= 16L) {
            allocBytes = sizeBytes;
            rawAddr = callCalloc(allocBytes);
            alignedAddr = rawAddr;
        } else {
            // Try exact size first when >= 128 KiB (glibc mmap already returns page-aligned memory).
            if (sizeBytes >= 131_072L && alignment <= 4096L) {
                final long exactAddr = callCalloc(sizeBytes);
                if ((exactAddr & (alignment - 1L)) == 0L) {
                    allocBytes = sizeBytes;
                    rawAddr = exactAddr;
                    alignedAddr = exactAddr;
                } else {
                    callFree(exactAddr);
                    allocBytes = Math.addExact(sizeBytes, alignment);
                    rawAddr = callCalloc(allocBytes);
                    alignedAddr = (rawAddr + alignment - 1L) & ~(alignment - 1L);
                }
            } else {
                allocBytes = Math.addExact(sizeBytes, alignment);
                rawAddr = callCalloc(allocBytes);
                alignedAddr = (rawAddr + alignment - 1L) & ~(alignment - 1L);
            }
        }

        final MemorySegment segment = MemorySegment.ofAddress(alignedAddr).reinterpret(sizeBytes);
        LIVE_ALLOCATED_BYTES.addAndGet(allocBytes);
        addReservedBytesUnbounded(allocBytes);
        TOTAL_ALLOCATIONS.incrementAndGet();
        return new NativeBlock(rawAddr, allocBytes, segment, registerCleaner);
    }

    /**
     * Hard-budgeted variant of {@link #allocateZeroed(long, long, boolean)} that reserves bytes
     * atomically via CAS in the Global CAS Ledger <em>before</em> invoking native {@code calloc},
     * triggering registered reclaim hooks on saturation and returning {@code null} (fail-closed)
     * rather than breaching the configured global off-heap ceiling ({@code S-002}, {@code S-004}).
     * Rolls back the CAS reservation immediately if {@code calloc} throws {@link OutOfMemoryError}
     * or any other {@link Throwable}.
     */
    public static @Nullable NativeBlock tryAllocateZeroed(
        final long sizeBytes,
        final long alignment,
        final boolean registerCleaner
    ) {
        return tryAllocateZeroedInternal(sizeBytes, alignment, registerCleaner, false);
    }

    /**
     * GPU writer-slab variant of {@link #tryAllocateZeroed(long, long, boolean)} allowed to draw
     * from the dedicated {@link #effectiveGpuWriterHeadroomBytes()} band up to the hard global
     * ceiling {@link #effectiveGlobalOffHeapBudgetBytes()} ({@code goldleaf-ADR-053},
     * {@code S-002}, {@code S-004}).
     */
    public static @Nullable NativeBlock tryAllocateZeroedForGpuWriter(
        final long sizeBytes,
        final long alignment,
        final boolean registerCleaner
    ) {
        return tryAllocateZeroedInternal(sizeBytes, alignment, registerCleaner, true);
    }

    private static @Nullable NativeBlock tryAllocateZeroedInternal(
        final long sizeBytes,
        final long alignment,
        final boolean registerCleaner,
        final boolean forGpuWriter
    ) {
        if (sizeBytes <= 0L) {
            throw new IllegalArgumentException("sizeBytes must be > 0, got " + sizeBytes);
        }
        if (alignment <= 0L || (alignment & (alignment - 1L)) != 0L) {
            throw new IllegalArgumentException("alignment must be a positive power of two, got " + alignment);
        }

        final long allocBytes;
        final long rawAddr;
        final long alignedAddr;
        if (alignment <= 16L) {
            if (!tryReserveInternalBytes(sizeBytes, forGpuWriter)) {
                return null;
            }
            try {
                allocBytes = sizeBytes;
                rawAddr = callCalloc(allocBytes);
                alignedAddr = rawAddr;
            } catch (final Throwable t) {
                RESERVED_OFFHEAP_BYTES.addAndGet(-sizeBytes);
                throw t;
            }
        } else if (sizeBytes >= 131_072L && alignment <= 4096L) {
            if (!tryReserveInternalBytes(sizeBytes, forGpuWriter)) {
                return null;
            }
            long reserved = sizeBytes;
            try {
                final long exactAddr = callCalloc(sizeBytes);
                if ((exactAddr & (alignment - 1L)) == 0L) {
                    allocBytes = sizeBytes;
                    rawAddr = exactAddr;
                    alignedAddr = exactAddr;
                } else {
                    callFree(exactAddr);
                    if (!tryReserveInternalBytes(alignment, forGpuWriter)) {
                        RESERVED_OFFHEAP_BYTES.addAndGet(-reserved);
                        return null;
                    }
                    reserved = Math.addExact(sizeBytes, alignment);
                    allocBytes = reserved;
                    rawAddr = callCalloc(allocBytes);
                    alignedAddr = (rawAddr + alignment - 1L) & ~(alignment - 1L);
                }
            } catch (final Throwable t) {
                RESERVED_OFFHEAP_BYTES.addAndGet(-reserved);
                throw t;
            }
        } else {
            final long paddedBytes = Math.addExact(sizeBytes, alignment);
            if (!tryReserveInternalBytes(paddedBytes, forGpuWriter)) {
                return null;
            }
            try {
                allocBytes = paddedBytes;
                rawAddr = callCalloc(allocBytes);
                alignedAddr = (rawAddr + alignment - 1L) & ~(alignment - 1L);
            } catch (final Throwable t) {
                RESERVED_OFFHEAP_BYTES.addAndGet(-paddedBytes);
                throw t;
            }
        }

        final MemorySegment segment = MemorySegment.ofAddress(alignedAddr).reinterpret(sizeBytes);
        LIVE_ALLOCATED_BYTES.addAndGet(allocBytes);
        TOTAL_ALLOCATIONS.incrementAndGet();
        return new NativeBlock(rawAddr, allocBytes, segment, registerCleaner);
    }

    /**
     * Registers a fallback {@link Cleaner} bound to {@code owner} that releases {@code block} back
     * to {@code pool} (or frees it if {@code pool} is {@code null}) at most once using
     * {@code releasedGuard}. Callers that release deterministically should flip
     * {@code releasedGuard} first and then call {@link Cleaner.Cleanable#clean()} to unlink the
     * cleaner entry immediately.
     */
    public static Cleaner.Cleanable registerOwnerReleaseCleaner(
        final Object owner,
        final NativeBlock block,
        final @Nullable SegmentPool pool,
        final AtomicBoolean releasedGuard
    ) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(releasedGuard, "releasedGuard");
        return CLEANER.register(owner, new PoolReleaseAction(block, pool, releasedGuard));
    }

    private static long callCalloc(final long bytes) {
        final MemorySegment ptr;
        try {
            ptr = (MemorySegment) CALLOC.invokeExact(1L, bytes);
        } catch (final Throwable t) {
            throw new IllegalStateException("Native calloc(" + bytes + ") invocation failed", t);
        }
        final long addr = ptr.address();
        if (addr == 0L) {
            throw new OutOfMemoryError("Native calloc(" + bytes + ") returned NULL");
        }
        return addr;
    }

    private static void callFree(final long rawAddr) {
        if (rawAddr == 0L) {
            return;
        }
        try {
            FREE.invokeExact(MemorySegment.ofAddress(rawAddr));
        } catch (final Throwable t) {
            throw new IllegalStateException("Native free(0x" + Long.toHexString(rawAddr) + ") invocation failed", t);
        }
    }

    private static int callMallocTrim(final long padBytes) {
        final MethodHandle handle = MALLOC_TRIM;
        if (handle == null) {
            return 0;
        }
        try {
            return (int) handle.invokeExact(padBytes);
        } catch (final Throwable t) {
            throw new IllegalStateException("Native malloc_trim(" + padBytes + ") invocation failed", t);
        }
    }

    private static final class FreeAction implements Runnable {
        private final long rawAddress;
        private final long allocatedBytes;
        private final AtomicBoolean freed;

        FreeAction(final long rawAddress, final long allocatedBytes, final AtomicBoolean freed) {
            this.rawAddress = rawAddress;
            this.allocatedBytes = allocatedBytes;
            this.freed = freed;
        }

        @Override
        public void run() {
            if (this.freed.compareAndSet(false, true)) {
                LIVE_ALLOCATED_BYTES.addAndGet(-this.allocatedBytes);
                RESERVED_OFFHEAP_BYTES.addAndGet(-this.allocatedBytes);
                TOTAL_FREES.incrementAndGet();
                FREED_BYTES_SINCE_TRIM.addAndGet(this.allocatedBytes);
                callFree(this.rawAddress);
            }
        }
    }

    private static final class PoolReleaseAction implements Runnable {
        private final NativeBlock block;
        private final @Nullable SegmentPool pool;
        private final AtomicBoolean releasedGuard;

        PoolReleaseAction(
            final NativeBlock block,
            final @Nullable SegmentPool pool,
            final AtomicBoolean releasedGuard
        ) {
            this.block = block;
            this.pool = pool;
            this.releasedGuard = releasedGuard;
        }

        @Override
        public void run() {
            if (this.releasedGuard.compareAndSet(false, true)) {
                if (this.pool != null) {
                    this.pool.release(this.block);
                } else {
                    this.block.freeNow();
                }
            }
        }
    }

    /**
     * A single off-heap native allocation with an {@link AtomicBoolean} exactly-once free guard.
     */
    public static final class NativeBlock implements AutoCloseable {
        private final long rawAddress;
        private final long allocatedBytes;
        private final MemorySegment segment;
        private final AtomicBoolean freed = new AtomicBoolean(false);
        private final Cleaner.@Nullable Cleanable cleanable;

        private NativeBlock(
            final long rawAddress,
            final long allocatedBytes,
            final MemorySegment segment,
            final boolean registerCleaner
        ) {
            this.rawAddress = rawAddress;
            this.allocatedBytes = allocatedBytes;
            this.segment = segment;
            this.cleanable = registerCleaner
                ? CLEANER.register(this, new FreeAction(rawAddress, allocatedBytes, this.freed))
                : null;
        }

        public MemorySegment segment() {
            return this.segment;
        }

        public long capacityBytes() {
            return this.segment.byteSize();
        }

        public long allocatedBytes() {
            return this.allocatedBytes;
        }

        public boolean isFreed() {
            return this.freed.get();
        }

        /**
         * Returns a little-endian direct {@link ByteBuffer} view over the full block without
         * touching JVM {@code Bits.reserveMemory} or registering a {@code Deallocator}.
         */
        public ByteBuffer asByteBuffer() {
            final long len = this.segment.byteSize();
            if (len <= Integer.MAX_VALUE) {
                final ByteBuffer jniBuf = dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.wrapNativeAddress(
                    this.segment.address(),
                    (int) len
                );
                if (jniBuf != null) {
                    return jniBuf.order(ByteOrder.LITTLE_ENDIAN);
                }
            }
            return this.segment.asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
        }

        /**
         * Returns a little-endian direct {@link ByteBuffer} view over {@code [0, lengthBytes)}.
         */
        public ByteBuffer asByteBufferSlice(final int lengthBytes) {
            if (lengthBytes < 0 || lengthBytes > this.segment.byteSize()) {
                throw new IllegalArgumentException(
                    "lengthBytes (" + lengthBytes + ") out of range [0, " + this.segment.byteSize() + "]"
                );
            }
            final ByteBuffer jniBuf = dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.wrapNativeAddress(
                this.segment.address(),
                lengthBytes
            );
            if (jniBuf != null) {
                return jniBuf.order(ByteOrder.LITTLE_ENDIAN);
            }
            return this.segment.asSlice(0L, lengthBytes).asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
        }

        /**
         * Deterministically frees the backing native memory exactly once ({@code S-002}).
         */
        public void freeNow() {
            if (this.freed.compareAndSet(false, true)) {
                LIVE_ALLOCATED_BYTES.addAndGet(-this.allocatedBytes);
                RESERVED_OFFHEAP_BYTES.addAndGet(-this.allocatedBytes);
                TOTAL_FREES.incrementAndGet();
                FREED_BYTES_SINCE_TRIM.addAndGet(this.allocatedBytes);
                callFree(this.rawAddress);
            }
            if (this.cleanable != null) {
                this.cleanable.clean();
            }
        }

        @Override
        public void close() {
            freeNow();
        }
    }

    /**
     * Lock-free bounded power-of-two pool of reusable {@link NativeBlock}s ({@code S-002}).
     *
     * <p>Acquires and releases operate in O(1) without syscalls or JVM safepoint/handshake stalls.
     * Excess or oversized blocks are freed deterministically via {@code free()} upon release.</p>
     */
    public static final class SegmentPool {
        private final int minShift;
        private final int maxShift;
        private final long minBucketBytes;
        private final long maxBucketBytes;
        private final int maxRetainedPerBucket;
        private final long maxPooledBytes;
        private final long alignment;
        private final ConcurrentLinkedDeque<NativeBlock>[] buckets;
        private final AtomicLong pooledBytes = new AtomicLong();

        @SuppressWarnings("unchecked")
        public SegmentPool(
            final long minBucketBytes,
            final long maxBucketBytes,
            final int maxRetainedPerBucket,
            final long maxPooledBytes,
            final long alignment
        ) {
            if (minBucketBytes <= 0L || (minBucketBytes & (minBucketBytes - 1L)) != 0L) {
                throw new IllegalArgumentException("minBucketBytes must be a positive power of two");
            }
            if (maxBucketBytes < minBucketBytes || (maxBucketBytes & (maxBucketBytes - 1L)) != 0L) {
                throw new IllegalArgumentException("maxBucketBytes must be a power of two >= minBucketBytes");
            }
            if (maxRetainedPerBucket <= 0 || maxPooledBytes <= 0L) {
                throw new IllegalArgumentException("maxRetainedPerBucket and maxPooledBytes must be > 0");
            }
            if (alignment <= 0L || (alignment & (alignment - 1L)) != 0L) {
                throw new IllegalArgumentException("alignment must be a positive power of two");
            }
            this.minShift = Long.numberOfTrailingZeros(minBucketBytes);
            this.maxShift = Long.numberOfTrailingZeros(maxBucketBytes);
            this.minBucketBytes = minBucketBytes;
            this.maxBucketBytes = maxBucketBytes;
            this.maxRetainedPerBucket = maxRetainedPerBucket;
            this.maxPooledBytes = maxPooledBytes;
            this.alignment = alignment;
            final int bucketCount = (this.maxShift - this.minShift) + 1;
            this.buckets = new ConcurrentLinkedDeque[bucketCount];
            for (int i = 0; i < bucketCount; i++) {
                this.buckets[i] = new ConcurrentLinkedDeque<>();
            }
        }

        public long pooledBytes() {
            return this.pooledBytes.get();
        }

        /**
         * Acquires a reusable {@link NativeBlock} of at least {@code minBytes}.
         */
        public NativeBlock acquire(final long minBytes) {
            if (minBytes <= 0L) {
                throw new IllegalArgumentException("minBytes must be > 0, got " + minBytes);
            }
            if (minBytes > this.maxBucketBytes) {
                return allocateZeroed(minBytes, this.alignment, false);
            }
            final int idx = bucketIndexForSize(minBytes);
            final long bucketCap = 1L << (this.minShift + idx);
            final NativeBlock recycled = this.buckets[idx].pollFirst();
            if (recycled != null) {
                this.pooledBytes.addAndGet(-recycled.capacityBytes());
                if (!recycled.isFreed()) {
                    return recycled;
                }
            }
            return allocateZeroed(bucketCap, this.alignment, false);
        }

        /**
         * Hard-budgeted pool acquisition using this pool's default alignment: recycles an idle
         * pooled block first ({@code 0} additional bytes reserved), otherwise allocates via
         * {@link NativeOffHeapAllocator#tryAllocateZeroed(long, long, boolean)} and returns
         * {@code null} if the Global CAS Ledger is saturated ({@code S-004}).
         */
        public @Nullable NativeBlock tryAcquireBudgeted(final long minBytes) {
            return tryAcquireBudgeted(minBytes, this.alignment);
        }

        /**
         * Hard-budgeted pool acquisition with explicit alignment: recycles an idle pooled block
         * first when eligible ({@code 0} additional bytes reserved), otherwise allocates via
         * {@link NativeOffHeapAllocator#tryAllocateZeroed(long, long, boolean)}.
         */
        public @Nullable NativeBlock tryAcquireBudgeted(final long sizeBytes, final long alignment) {
            if (sizeBytes <= 0L) {
                throw new IllegalArgumentException("sizeBytes must be > 0, got " + sizeBytes);
            }
            if (alignment <= 0L || (alignment & (alignment - 1L)) != 0L) {
                throw new IllegalArgumentException("alignment must be a positive power of two, got " + alignment);
            }
            if (sizeBytes > this.maxBucketBytes || alignment > this.alignment) {
                return tryAllocateZeroed(sizeBytes, alignment, false);
            }
            final int idx = bucketIndexForSize(sizeBytes);
            final long bucketCap = 1L << (this.minShift + idx);
            while (true) {
                final NativeBlock recycled = this.buckets[idx].pollFirst();
                if (recycled == null) {
                    break;
                }
                this.pooledBytes.addAndGet(-recycled.capacityBytes());
                if (!recycled.isFreed()) {
                    return recycled;
                }
            }
            return tryAllocateZeroed(bucketCap, alignment, false);
        }

        /**
         * Frees idle pooled blocks (largest buckets first) until at least {@code targetBytes} have
         * been returned to the OS and the Global CAS Ledger, or all buckets are empty ({@code S-002}).
         */
        public long trimIdleBytes(final long targetBytes) {
            if (targetBytes <= 0L) {
                return 0L;
            }
            long freed = 0L;
            for (int i = this.buckets.length - 1; i >= 0 && freed < targetBytes; i--) {
                final ConcurrentLinkedDeque<NativeBlock> deque = this.buckets[i];
                while (freed < targetBytes) {
                    final NativeBlock block = deque.pollLast();
                    if (block == null) {
                        break;
                    }
                    this.pooledBytes.addAndGet(-block.capacityBytes());
                    final long blockBytes = block.allocatedBytes();
                    block.freeNow();
                    freed += blockBytes;
                }
            }
            return freed;
        }

        /**
         * Returns {@code block} to the pool if within bucket/byte caps, or frees it immediately.
         */
        public void release(final @Nullable NativeBlock block) {
            if (block == null || block.isFreed()) {
                return;
            }
            final long cap = block.capacityBytes();
            if (cap < this.minBucketBytes || cap > this.maxBucketBytes || (cap & (cap - 1L)) != 0L) {
                block.freeNow();
                return;
            }
            final int idx = Long.numberOfTrailingZeros(cap) - this.minShift;
            if (idx < 0 || idx >= this.buckets.length) {
                block.freeNow();
                return;
            }
            final ConcurrentLinkedDeque<NativeBlock> deque = this.buckets[idx];
            if (deque.size() >= this.maxRetainedPerBucket) {
                block.freeNow();
                return;
            }
            while (true) {
                final long cur = this.pooledBytes.get();
                if (cur + cap > this.maxPooledBytes) {
                    block.freeNow();
                    return;
                }
                if (this.pooledBytes.compareAndSet(cur, cur + cap)) {
                    deque.offerFirst(block);
                    return;
                }
            }
        }

        /**
         * Deterministically frees all currently pooled blocks ({@code S-002}).
         */
        public void drainAll() {
            for (final ConcurrentLinkedDeque<NativeBlock> deque : this.buckets) {
                NativeBlock block;
                while ((block = deque.pollFirst()) != null) {
                    this.pooledBytes.addAndGet(-block.capacityBytes());
                    block.freeNow();
                }
            }
        }

        private int bucketIndexForSize(final long sizeBytes) {
            if (sizeBytes <= this.minBucketBytes) {
                return 0;
            }
            final int ceilLog2 = 64 - Long.numberOfLeadingZeros(sizeBytes - 1L);
            return Math.max(0, Math.min(this.buckets.length - 1, ceilLog2 - this.minShift));
        }
    }
}
