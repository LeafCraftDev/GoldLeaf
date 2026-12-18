package dev.leafcraft.goldleaf.nativeaccel;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.spi.TickThreadQuiescentSpi;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Hybrid Quiescent-State-Based Reclamation ({@code QSBR}) and chunk-granularity async lease
 * epoch-pinning reclaimer for off-heap {@link NativeOffHeapAllocator.NativeBlock} lifetimes
 * ({@code goldleaf-ADR-045}, {@code S-002}, {@code S-004}).
 *
 * <p>Provides zero-lock, zero-{@code refCnt} read-side protection for registered Folia
 * {@code TickThread}s and {@code RegionReadOnlyFanOut} workers, transparent ad-hoc fallback for
 * unregistered threads (Starlight, plugins), and allocation-free {@link EpochPinCounter} async
 * lease pins for queued cross-thread chunk wire / GPU / autosave snapshots.</p>
 *
 * @governedBy goldleaf-ADR-045, goldleaf-ADR-028
 * @trace REQ-RTP-S-002, REQ-RTP-S-004, REQ-RTP-S-005, F-001
 */
public final class QsbrReclaimer {

    private static final Logger LOGGER = LogUtils.getClassLogger();

    /** Epoch sentinel denoting an offline (quiescent) thread slot. */
    public static final long EPOCH_OFFLINE = 0L;

    /** Default per-tick bounded retirement drain cap to keep tail latency flat. */
    public static final int DEFAULT_DRAIN_BUDGET = 64;

    /**
     * Off-tick opportunistic drain thresholds preventing background worker bursts (e.g., GPU
     * worldgen {@code OffHeapDirtyOverlay} resizes) from outrunning 20 Hz {@code TickThread}
     * draining and starving {@code SegmentPool} reuse ({@code goldleaf-ADR-045}, {@code S-002}).
     */
    private static final long OPPORTUNISTIC_DRAIN_HIGH_WATER = 256L;
    private static final long OPPORTUNISTIC_ADVANCE_HIGH_WATER = 512L;
    private static final int OPPORTUNISTIC_DRAIN_BATCH = 64;
    private static final long OPPORTUNISTIC_ADVANCE_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(1L);

    /** Stalled async lease warning threshold ({@code S-004}). */
    private static final long STALLED_LEASE_WARN_NANOS = TimeUnit.MILLISECONDS.toNanos(5_000L);
    private static final long WATCHDOG_RATE_LIMIT_NANOS = TimeUnit.MILLISECONDS.toNanos(5_000L);

    private static final VarHandle GLOBAL_EPOCH_VH;
    private static final VarHandle CACHED_SAFE_EPOCH_VH;
    private static final VarHandle CURRENT_BUCKET_VH;
    private static final VarHandle SLOT_EPOCH_VH;

    static {
        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();
            GLOBAL_EPOCH_VH = lookup.findStaticVarHandle(QsbrReclaimer.class, "globalEpoch", long.class);
            CACHED_SAFE_EPOCH_VH = lookup.findStaticVarHandle(QsbrReclaimer.class, "cachedSafeEpoch", long.class);
            CURRENT_BUCKET_VH = lookup.findStaticVarHandle(QsbrReclaimer.class, "currentBucket", EpochPinCounter.class);
            SLOT_EPOCH_VH = lookup.findVarHandle(ReaderSlot.class, "epoch", long.class);
        } catch (final ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Allocation-free FIFO epoch bucket shared by all async leases pinned during a single epoch.
     * Initialized with {@code activePins == 1} for the reclaimer's current-bucket sentinel.
     */
    public static final class EpochPinCounter {
        private final long epoch;
        private final long createdNanos;
        private volatile long firstPinNanos;
        private volatile long sealedNanos;
        final AtomicInteger activePins = new AtomicInteger(1);

        EpochPinCounter(final long epoch, final long createdNanos) {
            this.epoch = epoch;
            this.createdNanos = createdNanos;
        }

        public long epoch() {
            return this.epoch;
        }

        boolean tryIncrementIfPositive() {
            while (true) {
                final int cur = this.activePins.get();
                if (cur <= 0) {
                    return false;
                }
                if (this.activePins.compareAndSet(cur, cur + 1)) {
                    if (cur == 1) {
                        this.firstPinNanos = System.nanoTime();
                    }
                    return true;
                }
            }
        }
    }

    private record RetiredBlock(
        NativeOffHeapAllocator.@Nullable NativeBlock block,
        NativeOffHeapAllocator.@Nullable SegmentPool pool,
        @Nullable Runnable action,
        long retireEpoch
    ) {
    }

    /**
     * Cache-line-padded per-thread QSBR reader slot published into a lock-free copy-on-write array.
     */
    @SuppressWarnings("unused")
    static final class ReaderSlot {
        long p0, p1, p2, p3, p4, p5, p6;
        volatile long epoch = EPOCH_OFFLINE;
        long p8, p9, p10, p11, p12, p13, p14;

        int depth;
        final WeakReference<Thread> ownerThread;
        final ConcurrentLinkedQueue<RetiredBlock> retireQueue = new ConcurrentLinkedQueue<>();

        ReaderSlot(final Thread owner) {
            this.ownerThread = new WeakReference<>(owner);
        }

        boolean isOwnerDead() {
            final Thread t = this.ownerThread.get();
            return t == null || !t.isAlive();
        }
    }

    private static volatile long globalEpoch = 1L;
    private static volatile long cachedSafeEpoch = 1L;
    private static volatile EpochPinCounter currentBucket;
    private static final ConcurrentLinkedQueue<EpochPinCounter> ACTIVE_BUCKETS = new ConcurrentLinkedQueue<>();

    static {
        final EpochPinCounter initial = new EpochPinCounter(1L, System.nanoTime());
        ACTIVE_BUCKETS.offer(initial);
        currentBucket = initial;
    }

    private static final Object REGISTRATION_LOCK = new Object();
    private static volatile ReaderSlot[] readerSlots = new ReaderSlot[0];
    private static final ThreadLocal<@Nullable ReaderSlot> THREAD_SLOT = new ThreadLocal<>();

    private static final ConcurrentLinkedQueue<RetiredBlock> SHARED_FALLBACK_RETIRE_QUEUE =
        new ConcurrentLinkedQueue<>();
    private static final AtomicLong RETIRED_PENDING_COUNT = new AtomicLong();
    private static final AtomicBoolean ASYNC_LEASE_ADVANCE_NEEDED = new AtomicBoolean(false);
    private static final AtomicBoolean ADVANCING = new AtomicBoolean(false);
    private static final AtomicBoolean SHUTTING_DOWN = new AtomicBoolean(false);
    private static final AtomicLong LAST_WATCHDOG_WARN_NANOS = new AtomicLong(0L);
    private static final AtomicLong LAST_OPPORTUNISTIC_ADVANCE_NANOS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_RETIRED = new AtomicLong();
    private static final AtomicLong TOTAL_RECLAIMED = new AtomicLong();
    private static final AtomicLong TOTAL_STALLED_LEASE_WARNINGS = new AtomicLong();

    private static final TickThreadQuiescentSpi.Provider TICK_THREAD_PROVIDER = new TickThreadQuiescentSpi.Provider() {
        @Override
        public void enterOnline() {
            QsbrReclaimer.enterOnline();
        }

        @Override
        public void exitToQuiescentAndReclaim() {
            QsbrReclaimer.exitToQuiescent();
            QsbrReclaimer.tryAdvanceAndDrain(DEFAULT_DRAIN_BUDGET);
        }
    };

    private QsbrReclaimer() {
    }

    /**
     * Returns the Layer 1 {@link TickThreadQuiescentSpi.Provider} backed by this reclaimer.
     */
    public static TickThreadQuiescentSpi.Provider tickThreadProvider() {
        return TICK_THREAD_PROVIDER;
    }

    /**
     * Fast plain TLS check (zero fences, zero atomics) returning {@code true} when the calling
     * thread is already inside an active {@link #enterOnline()} frame.
     */
    public static boolean isCurrentThreadOnline() {
        final ReaderSlot slot = THREAD_SLOT.get();
        return slot != null && slot.depth > 0;
    }

    /**
     * Enters a re-entrant QSBR read-side critical section on the calling thread.
     *
     * <p>Cold first-time callers register their {@link ReaderSlot} into {@link #readerSlots}
     * strictly before publishing {@code slot.epoch = globalEpoch} via {@code setVolatile}
     * ({@code StoreLoad} barrier).</p>
     */
    public static void enterOnline() {
        ReaderSlot slot = THREAD_SLOT.get();
        if (slot == null) {
            slot = registerCurrentThreadSlot();
        }
        final int nextDepth = slot.depth + 1;
        slot.depth = nextDepth;
        if (nextDepth == 1) {
            final long e = (long) GLOBAL_EPOCH_VH.getVolatile();
            SLOT_EPOCH_VH.setVolatile(slot, e);
        }
    }

    /**
     * Exits one re-entrant QSBR read-side frame on the calling thread, publishing
     * {@link #EPOCH_OFFLINE} once nesting depth reaches zero.
     */
    public static void exitToQuiescent() {
        final ReaderSlot slot = THREAD_SLOT.get();
        if (slot == null || slot.depth <= 0) {
            return;
        }
        final int nextDepth = slot.depth - 1;
        slot.depth = nextDepth;
        if (nextDepth == 0) {
            SLOT_EPOCH_VH.setRelease(slot, EPOCH_OFFLINE);
        }
    }

    /**
     * Ad-hoc read entry for unregistered threads (Starlight, plugins): zero-fence no-op when
     * already online, otherwise enters a scoped online frame that must be balanced by
     * {@link #exitAdHocRead(boolean)}.
     *
     * @return {@code true} if this call entered an online frame and the caller must exit it
     */
    public static boolean enterAdHocRead() {
        if (isCurrentThreadOnline()) {
            return false;
        }
        enterOnline();
        return true;
    }

    /**
     * Balances {@link #enterAdHocRead()}.
     */
    public static void exitAdHocRead(final boolean entered) {
        if (entered) {
            exitToQuiescent();
        }
    }

    /**
     * Acquires one allocation-free chunk-granularity async lease pin on the current epoch bucket
     * ({@code StoreLoad} barrier via CAS). Must be balanced by {@link #releaseAsyncLease(EpochPinCounter)}
     * in a {@code finally} block.
     */
    public static EpochPinCounter pinAsyncLease() {
        while (true) {
            final EpochPinCounter bucket = (EpochPinCounter) CURRENT_BUCKET_VH.getVolatile();
            if (bucket.tryIncrementIfPositive()) {
                ASYNC_LEASE_ADVANCE_NEEDED.set(true);
                return bucket;
            }
            Thread.onSpinWait();
        }
    }

    /**
     * Releases an async lease pin acquired via {@link #pinAsyncLease()}.
     */
    public static void releaseAsyncLease(final @Nullable EpochPinCounter token) {
        if (token == null) {
            return;
        }
        final int remaining = token.activePins.decrementAndGet();
        if (remaining < 0) {
            token.activePins.compareAndSet(remaining, 0);
            LOGGER.warn("[GoldLeaf-QSBR S-002/S-004] Double release detected on EpochPinCounter epoch={}", token.epoch);
        } else {
            ASYNC_LEASE_ADVANCE_NEEDED.set(true);
        }
    }

    /**
     * Returns the latest published safe reclamation epoch ({@code getAcquire}). Any block retired
     * at {@code retireEpoch < cachedSafeEpoch()} and any {@code frozenEpoch < cachedSafeEpoch()} is
     * guaranteed unobserved by all active synchronous readers and unreleased async leases.
     */
    public static long cachedSafeEpoch() {
        return (long) CACHED_SAFE_EPOCH_VH.getAcquire();
    }

    /**
     * Returns the current global epoch ({@code getVolatile}).
     */
    public static long currentEpoch() {
        return (long) GLOBAL_EPOCH_VH.getVolatile();
    }

    /**
     * Retires a detached {@link NativeOffHeapAllocator.NativeBlock} for deferred reclamation once
     * all concurrent readers and active async leases from the current epoch have finished.
     *
     * <p>Executes a full {@link VarHandle#fullFence()} strictly before sampling {@code globalEpoch}
     * so callers who published replacement pointers via release/volatile stores never violate
     * Dekker {@code StoreLoad} ordering ({@code S-002}).</p>
     */
    public static void retire(
        final NativeOffHeapAllocator.@Nullable NativeBlock block,
        final NativeOffHeapAllocator.@Nullable SegmentPool pool
    ) {
        if (block == null || block.isFreed()) {
            return;
        }
        VarHandle.fullFence();
        final long retireEpoch = (long) GLOBAL_EPOCH_VH.getVolatile();
        enqueueRetired(new RetiredBlock(block, pool, null, retireEpoch));
    }

    /**
     * Retires a non-block off-heap reclamation callback (such as an {@code ActiveSlab} slice
     * refcount decrement) to execute deterministically once all online {@code TickThread}s and
     * active async leases advance past the retirement epoch ({@code goldleaf-ADR-053}, {@code S-002}).
     */
    public static void retireAction(final @Nullable Runnable action) {
        if (action == null) {
            return;
        }
        VarHandle.fullFence();
        final long retireEpoch = (long) GLOBAL_EPOCH_VH.getVolatile();
        enqueueRetired(new RetiredBlock(null, null, action, retireEpoch));
    }

    private static void enqueueRetired(final RetiredBlock entry) {
        final ReaderSlot slot = THREAD_SLOT.get();
        final ConcurrentLinkedQueue<RetiredBlock> targetQueue = slot != null
            ? slot.retireQueue
            : SHARED_FALLBACK_RETIRE_QUEUE;
        targetQueue.offer(entry);
        final long pending = RETIRED_PENDING_COUNT.incrementAndGet();
        TOTAL_RETIRED.incrementAndGet();

        // Off-tick self-drain under high retirement pressure (e.g., GPU worldgen worker bursts):
        // strictly respects retireEpoch < cachedSafeEpoch() and never runs on online TickThreads (S-002, S-005).
        if (pending >= OPPORTUNISTIC_DRAIN_HIGH_WATER && (slot == null || slot.depth <= 0)) {
            long safe = cachedSafeEpoch();
            final RetiredBlock head = targetQueue.peek();
            if (pending >= OPPORTUNISTIC_ADVANCE_HIGH_WATER && (head == null || head.retireEpoch >= safe)) {
                final long nowNanos = System.nanoTime();
                final long lastAdvance = LAST_OPPORTUNISTIC_ADVANCE_NANOS.get();
                if ((lastAdvance == 0L || (nowNanos - lastAdvance) >= OPPORTUNISTIC_ADVANCE_INTERVAL_NANOS)
                    && LAST_OPPORTUNISTIC_ADVANCE_NANOS.compareAndSet(lastAdvance, nowNanos)) {
                    tryAdvanceEpoch();
                    safe = cachedSafeEpoch();
                }
            }
            final int drained = drainQueueBounded(targetQueue, safe, false, OPPORTUNISTIC_DRAIN_BATCH);
            if (drained == 0 && targetQueue != SHARED_FALLBACK_RETIRE_QUEUE) {
                drainQueueBounded(SHARED_FALLBACK_RETIRE_QUEUE, safe, false, OPPORTUNISTIC_DRAIN_BATCH);
            }
        }
    }

    /**
     * Attempts to advance the global epoch (when pending retirements or async-lease rotations exist)
     * and drains up to {@code maxDrain} eligible retired blocks.
     *
     * <p>Callers on {@code TickThread}s MUST invoke {@link #exitToQuiescent()} strictly before
     * calling this method so they never pin their own retirement epoch.</p>
     */
    public static int tryAdvanceAndDrain(final int maxDrain) {
        tryAdvanceEpoch();
        return drainRetired(maxDrain);
    }

    /**
     * Advances the global epoch and recomputes {@code cachedSafeEpoch} strictly in the normative
     * {@code goldleaf-ADR-045} §3.1.1 order, serialized by a non-blocking {@link AtomicBoolean} CAS.
     */
    public static void tryAdvanceEpoch() {
        if (RETIRED_PENDING_COUNT.get() <= 0L && !ASYNC_LEASE_ADVANCE_NEEDED.get()) {
            return;
        }
        if (!ADVANCING.compareAndSet(false, true)) {
            return;
        }
        try {
            final long pendingBefore = RETIRED_PENDING_COUNT.get();
            final boolean asyncNeeded = ASYNC_LEASE_ADVANCE_NEEDED.get();
            if (pendingBefore <= 0L && !asyncNeeded) {
                return;
            }
            final EpochPinCounter oldBucket = (EpochPinCounter) CURRENT_BUCKET_VH.getVolatile();
            final long nextEpoch = oldBucket.epoch + 1L;
            final long nowNanos = System.nanoTime();

            // Mandatory order:
            // 1. Offer nextBucket(E+1, activePins=1) into FIFO activeBuckets
            // 2. Publish globalEpoch = E+1 (setVolatile) strictly first
            // 3. Publish currentBucket = nextBucket (setVolatile) strictly second
            // 4. Release oldBucket's current-bucket sentinel pin
            final EpochPinCounter nextBucket = new EpochPinCounter(nextEpoch, nowNanos);
            ACTIVE_BUCKETS.offer(nextBucket);
            GLOBAL_EPOCH_VH.setVolatile(nextEpoch);
            CURRENT_BUCKET_VH.setVolatile(nextBucket);
            oldBucket.sealedNanos = nowNanos;
            oldBucket.activePins.decrementAndGet();

            // 5. Pop drained head buckets (never popping nextBucket, keeping safeEpoch <= nextEpoch)
            while (true) {
                final EpochPinCounter head = ACTIVE_BUCKETS.peek();
                if (head == null || head == nextBucket) {
                    break;
                }
                if (head.activePins.get() <= 0) {
                    ACTIVE_BUCKETS.poll();
                    continue;
                }
                checkStalledLeaseWatchdog(head, nowNanos);
                break;
            }

            final EpochPinCounter oldestActive = ACTIVE_BUCKETS.peek();
            long safe = oldestActive != null ? oldestActive.epoch : nextEpoch;
            if (safe > nextEpoch) {
                safe = nextEpoch;
            }
            if (oldestActive == nextBucket) {
                ASYNC_LEASE_ADVANCE_NEEDED.set(false);
                if (nextBucket.activePins.get() > 1) {
                    ASYNC_LEASE_ADVANCE_NEEDED.set(true);
                }
            }

            // 6. Scan registered ReaderSlots (getAcquire) and prune exited threads
            final ReaderSlot[] snapshot = readerSlots;
            boolean needsPrune = false;
            for (final ReaderSlot slot : snapshot) {
                if (slot.isOwnerDead()) {
                    needsPrune = true;
                    continue;
                }
                final long slotEpoch = (long) SLOT_EPOCH_VH.getAcquire(slot);
                if (slotEpoch != EPOCH_OFFLINE && slotEpoch < safe) {
                    safe = slotEpoch;
                }
            }
            if (needsPrune) {
                pruneDeadReaderSlots();
            }

            // 7. Publish cachedSafeEpoch (strictly <= nextEpoch == currentBucket.epoch)
            CACHED_SAFE_EPOCH_VH.setRelease(safe);
        } finally {
            ADVANCING.set(false);
        }
    }

    /**
     * Drains up to {@code maxBlocks} retired blocks whose {@code retireEpoch < cachedSafeEpoch()}
     * across the shared fallback queue and every registered {@link ReaderSlot} queue.
     *
     * @return number of blocks reclaimed in this call
     */
    public static int drainRetired(final int maxBlocks) {
        if (maxBlocks <= 0 || RETIRED_PENDING_COUNT.get() <= 0L) {
            return 0;
        }
        final long safe = cachedSafeEpoch();
        final boolean forceFree = SHUTTING_DOWN.get();
        int reclaimed = 0;

        final ReaderSlot ownSlot = THREAD_SLOT.get();
        if (ownSlot != null) {
            reclaimed += drainQueueBounded(ownSlot.retireQueue, safe, forceFree, maxBlocks - reclaimed);
            if (reclaimed >= maxBlocks) {
                return reclaimed;
            }
        }
        reclaimed += drainQueueBounded(SHARED_FALLBACK_RETIRE_QUEUE, safe, forceFree, maxBlocks - reclaimed);
        if (reclaimed >= maxBlocks) {
            return reclaimed;
        }
        final ReaderSlot[] snapshot = readerSlots;
        for (final ReaderSlot slot : snapshot) {
            if (slot == ownSlot) {
                continue;
            }
            reclaimed += drainQueueBounded(slot.retireQueue, safe, forceFree, maxBlocks - reclaimed);
            if (reclaimed >= maxBlocks) {
                break;
            }
        }
        return reclaimed;
    }

    /**
     * Deterministically reclaims all eligible retired blocks and flushes any pooled blocks on
     * server shutdown ({@code S-002}).
     */
    public static void drainAllOnShutdown() {
        SHUTTING_DOWN.set(true);
        try {
            drainQuiescentInternal(true);
        } finally {
            SHUTTING_DOWN.set(false);
        }
    }

    /**
     * Deterministically advances the epoch and drains all eligible retired blocks for tests
     * ({@code Gate 1A}).
     */
    public static int drainQuiescentForTests() {
        return drainQuiescentInternal(false);
    }

    public static long pendingRetiredCount() {
        return RETIRED_PENDING_COUNT.get();
    }

    public static long totalRetiredCount() {
        return TOTAL_RETIRED.get();
    }

    public static long totalReclaimedCount() {
        return TOTAL_RECLAIMED.get();
    }

    public static long stalledLeaseWarningCount() {
        return TOTAL_STALLED_LEASE_WARNINGS.get();
    }

    public static int registeredReaderSlotCount() {
        return readerSlots.length;
    }

    static int activeBucketCountForTests() {
        return ACTIVE_BUCKETS.size();
    }

    private static int drainQuiescentInternal(final boolean forceFree) {
        int total = 0;
        for (int pass = 0; pass < 4; pass++) {
            tryAdvanceEpoch();
            final long safe = cachedSafeEpoch();
            final int drained = drainAllEligible(safe, forceFree);
            total += drained;
            if (RETIRED_PENDING_COUNT.get() <= 0L && drained == 0) {
                break;
            }
        }
        return total;
    }

    private static int drainAllEligible(final long safe, final boolean forceFree) {
        int reclaimed = drainQueueBounded(SHARED_FALLBACK_RETIRE_QUEUE, safe, forceFree, Integer.MAX_VALUE);
        final ReaderSlot[] snapshot = readerSlots;
        for (final ReaderSlot slot : snapshot) {
            reclaimed += drainQueueBounded(slot.retireQueue, safe, forceFree, Integer.MAX_VALUE);
        }
        return reclaimed;
    }

    private static int drainQueueBounded(
        final ConcurrentLinkedQueue<RetiredBlock> queue,
        final long safeEpoch,
        final boolean forceFree,
        final int budget
    ) {
        int reclaimed = 0;
        while (reclaimed < budget) {
            final RetiredBlock head = queue.peek();
            if (head == null || head.retireEpoch >= safeEpoch) {
                break;
            }
            // Only remove if this exact head is still eligible (another thread may concurrently drain)
            if (!queue.remove(head)) {
                continue;
            }
            RETIRED_PENDING_COUNT.decrementAndGet();
            reclaimBlock(head, forceFree);
            TOTAL_RECLAIMED.incrementAndGet();
            reclaimed++;
        }
        return reclaimed;
    }

    private static void reclaimBlock(final RetiredBlock entry, final boolean forceFree) {
        if (entry.action != null) {
            try {
                entry.action.run();
            } catch (final Throwable t) {
                LOGGER.warn("QSBR retired action failed", t);
            }
            return;
        }
        if (entry.block == null) {
            return;
        }
        if (forceFree || entry.pool == null) {
            entry.block.freeNow();
        } else {
            entry.pool.release(entry.block);
        }
    }

    private static ReaderSlot registerCurrentThreadSlot() {
        final Thread current = Thread.currentThread();
        final ReaderSlot slot = new ReaderSlot(current);
        synchronized (REGISTRATION_LOCK) {
            final ReaderSlot[] prev = readerSlots;
            int liveCount = 0;
            for (final ReaderSlot existing : prev) {
                if (!existing.isOwnerDead()) {
                    liveCount++;
                }
            }
            final ReaderSlot[] next = new ReaderSlot[liveCount + 1];
            int w = 0;
            for (final ReaderSlot existing : prev) {
                if (existing.isOwnerDead()) {
                    migrateRetireQueueToFallback(existing);
                } else {
                    next[w++] = existing;
                }
            }
            next[w] = slot;
            readerSlots = next;
        }
        THREAD_SLOT.set(slot);
        return slot;
    }

    /**
     * Detaches the calling thread's QSBR {@link ReaderSlot}, migrating any pending retired blocks
     * to the shared fallback queue and clearing the {@link ThreadLocal} binding ({@code S-002}).
     */
    public static void unregisterCurrentThread() {
        final ReaderSlot slot = THREAD_SLOT.get();
        THREAD_SLOT.remove();
        if (slot == null) {
            return;
        }
        slot.depth = 0;
        SLOT_EPOCH_VH.setRelease(slot, EPOCH_OFFLINE);
        synchronized (REGISTRATION_LOCK) {
            final ReaderSlot[] prev = readerSlots;
            int remaining = 0;
            for (final ReaderSlot existing : prev) {
                if (existing != slot && !existing.isOwnerDead()) {
                    remaining++;
                }
            }
            final ReaderSlot[] next = new ReaderSlot[remaining];
            int w = 0;
            for (final ReaderSlot existing : prev) {
                if (existing == slot || existing.isOwnerDead()) {
                    migrateRetireQueueToFallback(existing);
                } else {
                    next[w++] = existing;
                }
            }
            readerSlots = w == next.length ? next : Arrays.copyOf(next, w);
        }
    }

    private static void pruneDeadReaderSlots() {
        synchronized (REGISTRATION_LOCK) {
            final ReaderSlot[] prev = readerSlots;
            int deadCount = 0;
            for (final ReaderSlot slot : prev) {
                if (slot.isOwnerDead()) {
                    deadCount++;
                }
            }
            if (deadCount == 0) {
                return;
            }
            final ReaderSlot[] next = new ReaderSlot[prev.length - deadCount];
            int w = 0;
            for (final ReaderSlot slot : prev) {
                if (slot.isOwnerDead()) {
                    migrateRetireQueueToFallback(slot);
                } else {
                    next[w++] = slot;
                }
            }
            readerSlots = w == next.length ? next : Arrays.copyOf(next, w);
        }
    }

    private static void migrateRetireQueueToFallback(final ReaderSlot deadSlot) {
        RetiredBlock item;
        while ((item = deadSlot.retireQueue.poll()) != null) {
            SHARED_FALLBACK_RETIRE_QUEUE.offer(item);
        }
    }

    private static void checkStalledLeaseWatchdog(final EpochPinCounter head, final long nowNanos) {
        final long pinStartNanos = head.firstPinNanos;
        final long refNanos = pinStartNanos != 0L ? pinStartNanos : head.sealedNanos;
        if (refNanos == 0L) {
            return;
        }
        final long ageNanos = nowNanos - refNanos;
        if (ageNanos < STALLED_LEASE_WARN_NANOS) {
            return;
        }
        final long prevWarn = LAST_WATCHDOG_WARN_NANOS.get();
        if (prevWarn != 0L && (nowNanos - prevWarn) < WATCHDOG_RATE_LIMIT_NANOS) {
            return;
        }
        if (LAST_WATCHDOG_WARN_NANOS.compareAndSet(prevWarn, nowNanos)) {
            TOTAL_STALLED_LEASE_WARNINGS.incrementAndGet();
            LOGGER.warn(
                "[GoldLeaf-QSBR S-004] Async lease bucket epoch={} still pinned (activePins={}) after {} ms; pendingRetired={}",
                head.epoch,
                head.activePins.get(),
                TimeUnit.NANOSECONDS.toMillis(ageNanos),
                RETIRED_PENDING_COUNT.get()
            );
        }
    }
}
