package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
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
 * to DMA variable-length compacted `.lca` streams directly into {@code activeSlab + bumpCursor},
 * advancing {@code bumpCursor} only by the exact compressed byte count transferred. Live chunk
 * sections activate zero-copy off-heap slices on the slab and reclaim leases via {@link Cleaner}
 * safe memory reclamation (preventing use-after-free against concurrent lock-free Folia readers).</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-017, goldleaf-ADR-030, goldleaf-ADR-031, goldleaf-ADR-040
 * @trace S-002, S-004, S-005, F-001
 */
public final class GoldLeafActivePinnedArena {

    public static final int DEFAULT_SLAB_BYTES = resolveDefaultSlabBytes();
    private static final int CPU_RESIDENCY_SLAB_BYTES = 2 * 1024 * 1024;
    public static final long DEFAULT_MAX_PINNED_BYTES = Long.getLong("goldleaf.pinnedArenaMaxBytes", 512L * 1024L * 1024L);
    public static final int DEFAULT_MAX_POOLED_SLABS_PER_DEVICE = resolveDefaultMaxPooledSlabs();
    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;

    /**
     * A/B-selectable sparse-slab evacuation tracking mode ({@code -Dgoldleaf.arena.evac-registry=weak-chunked|offheap-slot},
     * {@code goldleaf-ADR-053}).
     */
    public enum EvacRegistryMode {
        WEAK_CHUNKED,
        OFFHEAP_SLOT;

        static EvacRegistryMode parse(final @Nullable String raw) {
            if (raw != null && "offheap-slot".equalsIgnoreCase(raw.trim())) {
                return OFFHEAP_SLOT;
            }
            return WEAK_CHUNKED;
        }
    }

    private static volatile EvacRegistryMode defaultEvacRegistryMode =
        EvacRegistryMode.parse(System.getProperty("goldleaf.arena.evac-registry"));

    public static EvacRegistryMode evacRegistryMode() {
        return defaultEvacRegistryMode;
    }

    static void setEvacRegistryModeForTests(final EvacRegistryMode mode) {
        defaultEvacRegistryMode = Objects.requireNonNull(mode, "mode");
    }

    static int offHeapEvacHandleLiveCount() {
        return OFFHEAP_EVAC_HANDLE_TABLE.liveCount();
    }

    private static final VarHandle INT_LE_VH =
        ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN).varHandle();
    private static final VarHandle REF_ARRAY_VH =
        MethodHandles.arrayElementVarHandle(GoldLeafOffHeapBlockSectionBacking[].class);

    static final OffHeapEvacHandleTable OFFHEAP_EVAC_HANDLE_TABLE = new OffHeapEvacHandleTable();

    /**
     * Striped, chunked handle table mapping compact 32-bit off-heap slot IDs back to live
     * {@link GoldLeafOffHeapBlockSectionBacking} instances without allocating any
     * {@link WeakReference} objects or resizing giant Old-Gen arrays ({@code goldleaf-ADR-053}, {@code S-002}).
     */
    static final class OffHeapEvacHandleTable {
        private static final int STRIPE_COUNT = 16;
        private static final int STRIPE_MASK = STRIPE_COUNT - 1;
        private static final int PAGE_SHIFT = 10;
        private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
        private static final int PAGE_MASK = PAGE_SIZE - 1;
        private static final int LOCAL_IDX_MASK = 0x00FF_FFFF;

        private final Stripe[] stripes = new Stripe[STRIPE_COUNT];

        OffHeapEvacHandleTable() {
            for (int i = 0; i < STRIPE_COUNT; i++) {
                this.stripes[i] = new Stripe(i);
            }
        }

        int allocateSlot(final GoldLeafOffHeapBlockSectionBacking backing) {
            final int stripeIdx = (System.identityHashCode(backing) >>> 4) & STRIPE_MASK;
            return this.stripes[stripeIdx].allocate(backing);
        }

        @Nullable GoldLeafOffHeapBlockSectionBacking get(final int slotId) {
            if (slotId < 0) {
                return null;
            }
            final int stripeIdx = (slotId >>> 24) & STRIPE_MASK;
            final int localIdx = slotId & LOCAL_IDX_MASK;
            return this.stripes[stripeIdx].get(localIdx);
        }

        void freeSlot(final int slotId, final GoldLeafOffHeapBlockSectionBacking expected) {
            if (slotId < 0) {
                return;
            }
            final int stripeIdx = (slotId >>> 24) & STRIPE_MASK;
            final int localIdx = slotId & LOCAL_IDX_MASK;
            this.stripes[stripeIdx].free(localIdx, expected);
        }

        int liveCount() {
            int total = 0;
            for (int i = 0; i < STRIPE_COUNT; i++) {
                total += this.stripes[i].liveCount.get();
            }
            return total;
        }

        private static final class Stripe {
            private final int stripeIdx;
            private final Object lock = new Object();
            private final ArrayList<GoldLeafOffHeapBlockSectionBacking[]> pages = new ArrayList<>(4);
            private volatile GoldLeafOffHeapBlockSectionBacking[][] pagesSnapshot =
                new GoldLeafOffHeapBlockSectionBacking[0][];
            private int nextFresh;
            private int[] freeStack = new int[256];
            private int freeTop;
            private final AtomicInteger liveCount = new AtomicInteger();

            Stripe(final int stripeIdx) {
                this.stripeIdx = stripeIdx;
            }

            int allocate(final GoldLeafOffHeapBlockSectionBacking backing) {
                synchronized (this.lock) {
                    final int localIdx;
                    if (this.freeTop > 0) {
                        localIdx = this.freeStack[--this.freeTop];
                    } else {
                        if (this.nextFresh > LOCAL_IDX_MASK) {
                            throw new IllegalStateException("OffHeapEvacHandleTable stripe capacity exhausted");
                        }
                        localIdx = this.nextFresh++;
                        final int pageIdx = localIdx >>> PAGE_SHIFT;
                        if (pageIdx >= this.pages.size()) {
                            this.pages.add(new GoldLeafOffHeapBlockSectionBacking[PAGE_SIZE]);
                            this.pagesSnapshot = this.pages.toArray(new GoldLeafOffHeapBlockSectionBacking[0][]);
                        }
                    }
                    final GoldLeafOffHeapBlockSectionBacking[] page = this.pages.get(localIdx >>> PAGE_SHIFT);
                    REF_ARRAY_VH.setRelease(page, localIdx & PAGE_MASK, backing);
                    this.liveCount.incrementAndGet();
                    return (this.stripeIdx << 24) | localIdx;
                }
            }

            @Nullable GoldLeafOffHeapBlockSectionBacking get(final int localIdx) {
                final GoldLeafOffHeapBlockSectionBacking[][] snap = this.pagesSnapshot;
                final int pageIdx = localIdx >>> PAGE_SHIFT;
                if (pageIdx >= snap.length) {
                    return null;
                }
                return (GoldLeafOffHeapBlockSectionBacking) REF_ARRAY_VH.getAcquire(snap[pageIdx], localIdx & PAGE_MASK);
            }

            void free(final int localIdx, final GoldLeafOffHeapBlockSectionBacking expected) {
                synchronized (this.lock) {
                    final int pageIdx = localIdx >>> PAGE_SHIFT;
                    if (pageIdx >= this.pages.size()) {
                        return;
                    }
                    final GoldLeafOffHeapBlockSectionBacking[] page = this.pages.get(pageIdx);
                    final int off = localIdx & PAGE_MASK;
                    if (page[off] != expected) {
                        return;
                    }
                    REF_ARRAY_VH.setRelease(page, off, null);
                    this.liveCount.decrementAndGet();
                    if (this.freeTop == this.freeStack.length) {
                        this.freeStack = Arrays.copyOf(this.freeStack, this.freeStack.length << 1);
                    }
                    this.freeStack[this.freeTop++] = localIdx;
                }
            }
        }
    }

    static int resolveDefaultSlabBytesForHeap(final long maxHeapBytes) {
        if (maxHeapBytes > 0L && maxHeapBytes <= GIB) {
            return 4 * 1024 * 1024;
        }
        // Cap default granularity at 8 MiB (still > max 64-chunk GPU wave) so multi-GPU hosts
        // halve active/retired slab fragmentation inside the Global CAS Off-Heap Budget.
        return 8 * 1024 * 1024;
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
            return 384L * MIB;
        }
        return 1280L * MIB;
    }

    private static final org.slf4j.Logger LOGGER =
        org.slf4j.LoggerFactory.getLogger(GoldLeafActivePinnedArena.class);
    private static final boolean ZGC_ACTIVE = detectZgcActive();

    private static boolean detectZgcActive() {
        try {
            for (final GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                final String name = bean.getName();
                if (name != null && name.contains("ZGC")) {
                    return true;
                }
            }
        } catch (final RuntimeException e) {
            LOGGER.warn("Failed to inspect GarbageCollectorMXBeans for ZGC detection; defaulting to non-ZGC RAM budget", e);
        }
        return false;
    }

    /**
     * Resolves the dynamic C off-heap byte cap inside a shared total-server RAM limit
     * ({@code goldleaf-ADR-053}, {@code REQ-GL-MEM-009}). When {@code totalRamLimitMb >= 1024} and
     * {@code configuredOffheapMb != 0}, computes {@code total - fixedJvmOverhead - gpuDriver - committedHeap}
     * clamped to {@code [floorBytes, min(max(floorBytes, (total - fixedOverhead) / 2), 2048 MiB)]}
     * so C absorbs bursts while Java heap is uncommitted and contracts cleanly as Java commits upward.
     */
    public static long resolveDynamicOffHeapBudgetBytes(
        final int configuredOffheapMb,
        final int totalRamLimitMb,
        final long maxHeapBytes,
        final long committedHeapBytes,
        final boolean gpuHost,
        final boolean zgcActive
    ) {
        if (configuredOffheapMb == 0) {
            return Long.MAX_VALUE;
        }
        if (totalRamLimitMb < 1024) {
            return resolveMaxTotalOffHeapBytesForConfig(configuredOffheapMb, maxHeapBytes);
        }
        final int jvmOverheadMb;
        final int defaultFloorMb;
        if (totalRamLimitMb <= 2048) {
            jvmOverheadMb = zgcActive ? 1216 : 640;
            defaultFloorMb = 96;
        } else if (totalRamLimitMb <= 4096) {
            jvmOverheadMb = zgcActive ? 1920 : 1280;
            defaultFloorMb = zgcActive ? 256 : 384;
        } else if (totalRamLimitMb <= 6144) {
            jvmOverheadMb = zgcActive ? 2176 : 1408;
            defaultFloorMb = zgcActive ? 384 : 512;
        } else if (totalRamLimitMb <= 8192) {
            jvmOverheadMb = zgcActive ? 2432 : 1600;
            defaultFloorMb = zgcActive ? 384 : 1280;
        } else {
            jvmOverheadMb = zgcActive ? 2816 : 1920;
            defaultFloorMb = zgcActive ? 512 : 1536;
        }
        final long totalBytes = (long) totalRamLimitMb * MIB;
        final long fixedOverheadBytes = ((long) jvmOverheadMb + (gpuHost ? 384L : 0L)) * MIB;
        final long floorBytes = configuredOffheapMb >= 16
            ? (long) configuredOffheapMb * MIB
            : (long) defaultFloorMb * MIB;
        final long halfUsable = Math.max(0L, totalBytes - fixedOverheadBytes) / 2L;
        final long ceilingBytes = Math.min(Math.max(floorBytes, halfUsable), 2048L * MIB);
        final long availBytes = totalBytes - fixedOverheadBytes - Math.max(0L, committedHeapBytes);
        final long clamped = Math.max(floorBytes, Math.min(availBytes, ceilingBytes));
        final long aligned = (clamped / MIB) * MIB;
        return Math.max(16L * MIB, aligned);
    }

    /**
     * Resolves the dedicated GPU writer-slab headroom band inside {@code totalBudgetBytes}
     * ({@code goldleaf-ADR-053}). Returns {@code 0} for unbounded budgets, explicitly disabled
     * configs ({@code 0}), or CPU-only hosts ({@code gpuDeviceCount <= 0}), and clamps to at most
     * half of {@code totalBudgetBytes} so CPU {@code .lca} residency retains at least 50%.
     */
    public static long resolveGpuWriterHeadroomBytesForConfig(
        final int configuredHeadroomMb,
        final long totalBudgetBytes,
        final int gpuDeviceCount
    ) {
        if (totalBudgetBytes == Long.MAX_VALUE || totalBudgetBytes <= 0L) {
            return 0L;
        }
        final long maxAllowed = totalBudgetBytes / 2L;
        if (configuredHeadroomMb == 0) {
            return 0L;
        }
        if (configuredHeadroomMb >= 8) {
            return Math.min(configuredHeadroomMb * MIB, maxAllowed);
        }
        if (gpuDeviceCount <= 0) {
            return 0L;
        }
        final int clampedDevices = Math.min(4, gpuDeviceCount);
        final long perDeviceFloor = 32L * MIB * clampedDevices;
        final long proportional = totalBudgetBytes / 6L;
        final long autoCap = Math.min(128L * MIB, totalBudgetBytes / 3L);
        final long raw = Math.min(Math.max(perDeviceFloor, proportional), autoCap);
        final long aligned = (raw / MIB) * MIB;
        return Math.min(aligned, maxAllowed);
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

    static {
        NativeOffHeapAllocator.setDefaultGlobalBudgetSupplier(GLOBAL::effectiveMaxTotalOffHeapBytes);
        NativeOffHeapAllocator.setDefaultGpuWriterHeadroomSupplier(GLOBAL::effectiveGpuWriterHeadroomBytes);
        NativeOffHeapAllocator.registerReclaimHook(targetBytes -> {
            QsbrReclaimer.tryAdvanceAndDrain(8192);
            final boolean forGpu = NativeOffHeapAllocator.isCurrentReclaimForGpuWriter();
            final long freed = GLOBAL.trimPooledSlabs(targetBytes, forGpu);
            if (freed < targetBytes && !forGpu) {
                GLOBAL.evacuateSparseSlabs(0.75D, 0L, 4096, System.nanoTime());
                QsbrReclaimer.tryAdvanceAndDrain(8192);
                GLOBAL.trimPooledSlabs(targetBytes - freed, false);
            }
        });
    }

    private final int defaultSlabBytes;
    private final long maxPinnedBytes;
    private final int maxPooledSlabsPerDevice;
    private final long maxTotalOffHeapBytesOverride;
    private final long gpuWriterHeadroomBytesOverride;
    private final EvacRegistryMode evacMode;

    private static final int MAX_RETAINED_PARTIAL_WRITERS = 8;
    private static final int MIN_RETAINED_PARTIAL_WRITER_BYTES = 64 * 1024;

    private static final class DeviceWriterPool {
        private final Object lock = new Object();
        private final ArrayList<ActiveSlab> slabs = new ArrayList<>(MAX_RETAINED_PARTIAL_WRITERS);

        @Nullable ActiveSlab pollEligible(final int minRequiredBytes) {
            List<ActiveSlab> toRetire = null;
            ActiveSlab best = null;
            synchronized (this.lock) {
                int bestIdx = -1;
                int bestRem = Integer.MAX_VALUE;
                for (int i = this.slabs.size() - 1; i >= 0; i--) {
                    final ActiveSlab candidate = this.slabs.get(i);
                    if (candidate.isFreed() || candidate.isRetired()) {
                        this.slabs.remove(i);
                        continue;
                    }
                    final int rem = candidate.remaining();
                    if (rem < MIN_RETAINED_PARTIAL_WRITER_BYTES) {
                        this.slabs.remove(i);
                        if (toRetire == null) {
                            toRetire = new ArrayList<>(2);
                        }
                        toRetire.add(candidate);
                        continue;
                    }
                    // Best-fit selection drains the tightest eligible partial tail first instead of
                    // burying partially filled slabs behind fresher slabs (goldleaf-ADR-053).
                    if (rem >= minRequiredBytes && rem < bestRem) {
                        bestRem = rem;
                        bestIdx = i;
                    }
                }
                if (bestIdx >= 0) {
                    best = this.slabs.remove(bestIdx);
                }
                while (this.slabs.size() > MAX_RETAINED_PARTIAL_WRITERS) {
                    final ActiveSlab victim = removeSmallestRemainingLocked();
                    if (toRetire == null) {
                        toRetire = new ArrayList<>(2);
                    }
                    toRetire.add(victim);
                }
            }
            if (toRetire != null) {
                for (int i = 0; i < toRetire.size(); i++) {
                    toRetire.get(i).retire();
                }
            }
            return best;
        }

        void returnSlab(final ActiveSlab slab) {
            ActiveSlab overflowVictim = null;
            synchronized (this.lock) {
                this.slabs.add(slab);
                if (this.slabs.size() > MAX_RETAINED_PARTIAL_WRITERS) {
                    overflowVictim = removeSmallestRemainingLocked();
                }
            }
            if (overflowVictim != null) {
                overflowVictim.retire();
            }
        }

        private ActiveSlab removeSmallestRemainingLocked() {
            int smallestIdx = 0;
            int smallestRem = this.slabs.get(0).remaining();
            for (int i = 1; i < this.slabs.size(); i++) {
                final int rem = this.slabs.get(i).remaining();
                if (rem < smallestRem) {
                    smallestRem = rem;
                    smallestIdx = i;
                }
            }
            return this.slabs.remove(smallestIdx);
        }
    }

    private final ConcurrentHashMap<Integer, DeviceWriterPool> writerSlabsByDevice = new ConcurrentHashMap<>();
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
    private final AtomicBoolean inEvacuation = new AtomicBoolean(false);

    public GoldLeafActivePinnedArena(
        final int defaultSlabBytes,
        final long maxPinnedBytes,
        final int maxPooledSlabsPerDevice
    ) {
        this(defaultSlabBytes, maxPinnedBytes, maxPooledSlabsPerDevice, -1L, -1L);
    }

    public GoldLeafActivePinnedArena(
        final int defaultSlabBytes,
        final long maxPinnedBytes,
        final int maxPooledSlabsPerDevice,
        final long maxTotalOffHeapBytesOverride
    ) {
        this(
            defaultSlabBytes,
            maxPinnedBytes,
            maxPooledSlabsPerDevice,
            maxTotalOffHeapBytesOverride,
            maxTotalOffHeapBytesOverride > 0L ? 0L : -1L
        );
    }

    GoldLeafActivePinnedArena(
        final int defaultSlabBytes,
        final long maxPinnedBytes,
        final int maxPooledSlabsPerDevice,
        final long maxTotalOffHeapBytesOverride,
        final long gpuWriterHeadroomBytesOverride
    ) {
        this(
            defaultSlabBytes,
            maxPinnedBytes,
            maxPooledSlabsPerDevice,
            maxTotalOffHeapBytesOverride,
            gpuWriterHeadroomBytesOverride,
            defaultEvacRegistryMode
        );
    }

    GoldLeafActivePinnedArena(
        final int defaultSlabBytes,
        final long maxPinnedBytes,
        final int maxPooledSlabsPerDevice,
        final long maxTotalOffHeapBytesOverride,
        final long gpuWriterHeadroomBytesOverride,
        final EvacRegistryMode evacMode
    ) {
        if (defaultSlabBytes <= 0) {
            throw new IllegalArgumentException("defaultSlabBytes must be > 0");
        }
        this.defaultSlabBytes = defaultSlabBytes;
        this.maxPinnedBytes = Math.max(defaultSlabBytes, maxPinnedBytes);
        this.maxPooledSlabsPerDevice = Math.max(1, maxPooledSlabsPerDevice);
        this.maxTotalOffHeapBytesOverride = maxTotalOffHeapBytesOverride;
        this.gpuWriterHeadroomBytesOverride = gpuWriterHeadroomBytesOverride;
        this.evacMode = Objects.requireNonNull(evacMode, "evacMode");
    }

    public EvacRegistryMode arenaEvacRegistryMode() {
        return this.evacMode;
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
        final DeviceWriterPool writers = this.writerSlabsByDevice.computeIfAbsent(
            deviceIndex, ignored -> new DeviceWriterPool()
        );
        final ActiveSlab existing = writers.pollEligible(minRequiredBytes);
        if (existing != null) {
            return existing;
        }
        return acquireFreshSlab(deviceIndex, minRequiredBytes);
    }

    /**
     * Hard-budgeted variant of {@link #checkoutWriterSlab(int, int)} backed by the Global CAS
     * Ledger ({@link NativeOffHeapAllocator}). Reuses existing/pooled slabs first ({@code 0} new
     * bytes), runs QSBR + slab reclaim on saturation, and returns {@code null} (fail-closed)
     * rather than exceeding the configured off-heap ceiling ({@code S-002}, {@code S-004}).
     */
    public @Nullable ActiveSlab tryCheckoutWriterSlab(final int deviceIndex, final int minRequiredBytes) {
        if (minRequiredBytes <= 0) {
            throw new IllegalArgumentException("minRequiredBytes must be > 0");
        }
        final DeviceWriterPool writers = this.writerSlabsByDevice.computeIfAbsent(
            deviceIndex, ignored -> new DeviceWriterPool()
        );
        final ActiveSlab existing = writers.pollEligible(minRequiredBytes);
        if (existing != null) {
            return existing;
        }
        return tryAcquireFreshSlab(deviceIndex, minRequiredBytes);
    }

    /**
     * Returns an exclusively owned writer slab back to the per-device writer pool (or retires it if
     * exhausted).
     */
    public void returnWriterSlab(final @Nullable ActiveSlab slab) {
        if (slab == null || slab.isFreed()) {
            return;
        }
        if (slab.isRetired() || slab.remaining() < MIN_RETAINED_PARTIAL_WRITER_BYTES) {
            slab.retire();
            return;
        }
        final DeviceWriterPool writers = this.writerSlabsByDevice.computeIfAbsent(
            slab.deviceIndex(), ignored -> new DeviceWriterPool()
        );
        writers.returnSlab(slab);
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
        final Integer ramLimitProp = Integer.getInteger("goldleaf.ramLimitMb");
        final int totalRamLimitMb = (ramLimitProp != null && ramLimitProp >= 1024)
            ? ramLimitProp
            : ((cfg != null && cfg.storage != null) ? cfg.storage.totalRamLimitMb : 0);
        final Runtime rt = Runtime.getRuntime();
        if (totalRamLimitMb >= 1024) {
            final boolean gpuEnabled = cfg == null || cfg.worldgen == null || cfg.worldgen.openclGpuEnabled;
            final boolean gpuHost = gpuEnabled && GoldLeafOpenClBridge.isInitializedAndAvailable();
            return resolveDynamicOffHeapBudgetBytes(
                configuredMb,
                totalRamLimitMb,
                rt.maxMemory(),
                rt.totalMemory(),
                gpuHost,
                ZGC_ACTIVE
            );
        }
        return resolveMaxTotalOffHeapBytesForConfig(configuredMb, rt.maxMemory());
    }

    public long effectiveGpuWriterHeadroomBytes() {
        final long total = effectiveMaxTotalOffHeapBytes();
        if (total == Long.MAX_VALUE || total <= 0L) {
            return 0L;
        }
        if (this.gpuWriterHeadroomBytesOverride >= 0L) {
            return Math.min(this.gpuWriterHeadroomBytesOverride, total / 2L);
        }
        final Long prop = Long.getLong("goldleaf.pinnedArenaGpuHeadroomBytes");
        if (prop != null && prop >= 0L) {
            return Math.min(prop, total / 2L);
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int configuredMb = (cfg != null && cfg.storage != null) ? cfg.storage.gpuWriterSlabHeadroomMb : -1;
        final boolean gpuEnabled = cfg == null || cfg.worldgen == null || cfg.worldgen.openclGpuEnabled;
        final int gpuDevices = (gpuEnabled && GoldLeafOpenClBridge.isInitializedAndAvailable())
            ? Math.max(1, GoldLeafOpenClBridge.deviceCount())
            : 0;
        return resolveGpuWriterHeadroomBytesForConfig(configuredMb, total, gpuDevices);
    }

    public long effectiveStandardMaxTotalOffHeapBytes() {
        final long total = effectiveMaxTotalOffHeapBytes();
        if (total == Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return Math.max(0L, total - effectiveGpuWriterHeadroomBytes());
    }

    public boolean isOverOffHeapBudget() {
        if (this.maxTotalOffHeapBytesOverride > 0L) {
            return this.liveOffHeapBytes.get() >= effectiveStandardMaxTotalOffHeapBytes()
                || NativeOffHeapAllocator.isOverStandardBudget();
        }
        return NativeOffHeapAllocator.isOverStandardBudget();
    }

    public boolean isOverGlobalOffHeapBudget() {
        if (this.maxTotalOffHeapBytesOverride > 0L) {
            return this.liveOffHeapBytes.get() >= this.maxTotalOffHeapBytesOverride
                || NativeOffHeapAllocator.isOverGlobalBudget();
        }
        return NativeOffHeapAllocator.isOverGlobalBudget();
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
     * Trims pooled slabs across all devices (CPU pools first, then GPU pools) until at least
     * {@code targetReleaseBytes} are freed or all free pools are empty.
     */
    public long trimPooledSlabs(final long targetReleaseBytes) {
        return trimPooledSlabs(targetReleaseBytes, true);
    }

    /**
     * Trims pooled slabs starting with CPU ({@code deviceIndex < 0}) pools; GPU ({@code deviceIndex >= 0})
     * pools are only trimmed when {@code includeGpuDevices} is {@code true} so CPU residency pressure
     * cannot cannibalize recycled OpenCL-pinned GPU writer slabs ({@code goldleaf-ADR-053}, {@code S-002}).
     */
    public long trimPooledSlabs(final long targetReleaseBytes, final boolean includeGpuDevices) {
        if (targetReleaseBytes <= 0L) {
            return 0L;
        }
        long freed = 0L;
        for (final var entry : this.freeSlabsByDevice.entrySet()) {
            if (entry.getKey() >= 0) {
                continue;
            }
            freed = trimSingleFreePool(entry.getValue(), targetReleaseBytes, freed);
            if (freed >= targetReleaseBytes) {
                return freed;
            }
        }
        if (!includeGpuDevices) {
            return freed;
        }
        for (final var entry : this.freeSlabsByDevice.entrySet()) {
            if (entry.getKey() < 0) {
                continue;
            }
            freed = trimSingleFreePool(entry.getValue(), targetReleaseBytes, freed);
            if (freed >= targetReleaseBytes) {
                return freed;
            }
        }
        return freed;
    }

    private long trimSingleFreePool(
        final ConcurrentLinkedDeque<ActiveSlab> freePool,
        final long targetReleaseBytes,
        long freed
    ) {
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
        return freed;
    }

    /**
     * Lock-free off-tick sparse-slab evacuation (defrag): scans retired slabs whose live-slice
     * occupancy ratio is strictly below {@code maxOccupancyRatio} and whose retired age is at least
     * {@code minRetiredAgeNanos}, copies surviving `.lca` slices direct-to-direct into a fresh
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
        if (!this.inEvacuation.compareAndSet(false, true)) {
            return 0;
        }
        int evacuated = 0;
        ActiveSlab dest = null;
        boolean usedEmergencySlab = false;
        try {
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
                final List<GoldLeafOffHeapBlockSectionBacking> candidates = sparse.snapshotEvacuableBackings();
                if (candidates.isEmpty()) {
                    continue;
                }
                // Surviving slices live on CPU; evacuate into CPU residency slabs (-1) so pinned GPU
                // slabs return directly to DMA pools and a single bounded 2 MiB destination slab can
                // pack multiple sparse retired slabs without deadlocking at the off-heap ceiling.
                final int destDevice = -1;
                if (dest != null && (dest.deviceIndex() != destDevice || dest == sparse)) {
                    returnWriterSlab(dest);
                    dest = null;
                }
                int evacuatedFromSlab = 0;
                for (final GoldLeafOffHeapBlockSectionBacking backing : candidates) {
                    if (evacuated >= maxSectionsPerPass) {
                        break;
                    }
                    final int needed = align16(backing.payloadLength());
                    if (needed <= 0) {
                        continue;
                    }
                    if (dest == null || dest.remaining() < needed) {
                        if (dest != null) {
                            returnWriterSlab(dest);
                            dest = null;
                            QsbrReclaimer.tryAdvanceAndDrain(8192);
                        }
                        final boolean allowEmergency = !usedEmergencySlab;
                        final long allocsBefore = this.totalSlabsAllocated.get();
                        dest = tryCheckoutEvacuationDestSlab(destDevice, Math.max(4096, needed), allowEmergency);
                        if (dest == null) {
                            break;
                        }
                        if (allowEmergency && this.totalSlabsAllocated.get() > allocsBefore && isOverOffHeapBudget()) {
                            usedEmergencySlab = true;
                        }
                        if (dest == sparse) {
                            returnWriterSlab(dest);
                            dest = null;
                            break;
                        }
                    }
                    if (backing.tryEvacuateFromSlab(sparse, dest)) {
                        evacuated++;
                        evacuatedFromSlab++;
                        this.totalSlicesEvacuated.incrementAndGet();
                    }
                }
                if (evacuatedFromSlab > 0) {
                    QsbrReclaimer.tryAdvanceAndDrain(8192);
                }
                if (dest == null) {
                    break;
                }
            }
        } finally {
            if (dest != null) {
                returnWriterSlab(dest);
            }
            this.inEvacuation.set(false);
        }
        return evacuated;
    }

    private @Nullable ActiveSlab tryCheckoutEvacuationDestSlab(
        final int deviceIndex,
        final int minRequiredBytes,
        final boolean allowEmergencyOverCeiling
    ) {
        final DeviceWriterPool writers = this.writerSlabsByDevice.computeIfAbsent(
            deviceIndex, ignored -> new DeviceWriterPool()
        );
        final ActiveSlab existing = writers.pollEligible(minRequiredBytes);
        if (existing != null) {
            return existing;
        }
        final ActiveSlab reused = pollReusablePooledSlab(deviceIndex, minRequiredBytes);
        if (reused != null) {
            return reused;
        }
        if (!isOverOffHeapBudget()) {
            final ActiveSlab fresh = tryAcquireFreshSlab(deviceIndex, minRequiredBytes);
            if (fresh != null) {
                return fresh;
            }
        }
        if (!allowEmergencyOverCeiling || deviceIndex >= 0) {
            return null;
        }
        // Bounded 1-slab emergency evacuation checkout breaks ceiling deadlock so sparse retired
        // slabs can be compacted and immediately recycled back under budget (S-002, S-004).
        final int allocBytes = Math.max(targetSlabBytesForDevice(deviceIndex), align4K(minRequiredBytes));
        final NativeOffHeapAllocator.NativeBlock nativeBlock =
            NativeOffHeapAllocator.allocateZeroed(allocBytes, 4096L, true);
        boolean blockCommitted = false;
        try {
            final ByteBuffer directBuf = nativeBlock.asByteBuffer();
            final ActiveSlab slab = new ActiveSlab(this, deviceIndex, directBuf, 0L, nativeBlock, null);
            this.liveOffHeapBytes.addAndGet(allocBytes);
            this.totalSlabsAllocated.incrementAndGet();
            blockCommitted = true;
            return slab;
        } finally {
            if (!blockCommitted) {
                nativeBlock.freeNow();
            }
        }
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

    private @Nullable ActiveSlab tryAcquireFreshSlab(final int deviceIndex, final int minRequiredBytes) {
        final ActiveSlab reused = pollReusablePooledSlab(deviceIndex, minRequiredBytes);
        if (reused != null) {
            return reused;
        }

        final boolean gpuWriter = deviceIndex >= 0;
        final int allocBytes = Math.max(targetSlabBytesForDevice(deviceIndex), align4K(minRequiredBytes));
        final boolean arenaLocalCapped = this.maxTotalOffHeapBytesOverride > 0L;
        if (arenaLocalCapped && !tryReserveArenaLocalOffHeapBytes(allocBytes, gpuWriter)) {
            return null;
        }

        boolean committed = false;
        try {
            if (gpuWriter && GoldLeafOpenClBridge.isInitializedAndAvailable() && tryReservePinnedBudget(allocBytes)) {
                final NativeOffHeapAllocator.ExternalReservation extToken =
                    NativeOffHeapAllocator.tryReserveExternalBytesForGpuWriter(allocBytes);
                if (extToken == null) {
                    this.livePinnedBytes.addAndGet(-allocBytes);
                    return null;
                }
                long pinnedHandle = 0L;
                boolean pinnedCommitted = false;
                try {
                    final GoldLeafOpenClBridge.PinnedHostSlab pinned =
                        GoldLeafOpenClBridge.allocPinnedSlab(deviceIndex, allocBytes);
                    if (pinned != null) {
                        pinnedHandle = pinned.nativeHandle();
                        final ByteBuffer pinnedBuf = pinned.buffer().order(ByteOrder.LITTLE_ENDIAN);
                        final ActiveSlab slab = new ActiveSlab(
                            this, deviceIndex, pinnedBuf, pinnedHandle, null, extToken
                        );
                        if (!arenaLocalCapped) {
                            this.liveOffHeapBytes.addAndGet(allocBytes);
                        }
                        this.totalSlabsAllocated.incrementAndGet();
                        pinnedCommitted = true;
                        committed = true;
                        return slab;
                    }
                } finally {
                    if (!pinnedCommitted) {
                        if (pinnedHandle != 0L) {
                            GoldLeafOpenClBridge.releasePinnedSlab(pinnedHandle);
                        }
                        extToken.close();
                        this.livePinnedBytes.addAndGet(-allocBytes);
                    }
                }
            }

            final NativeOffHeapAllocator.NativeBlock nativeBlock = gpuWriter
                ? NativeOffHeapAllocator.tryAllocateZeroedForGpuWriter(allocBytes, 4096L, true)
                : NativeOffHeapAllocator.tryAllocateZeroed(allocBytes, 4096L, true);
            if (nativeBlock == null) {
                return null;
            }
            boolean blockCommitted = false;
            try {
                final ByteBuffer directBuf = nativeBlock.asByteBuffer();
                final ActiveSlab slab = new ActiveSlab(this, deviceIndex, directBuf, 0L, nativeBlock, null);
                if (!arenaLocalCapped) {
                    this.liveOffHeapBytes.addAndGet(allocBytes);
                }
                this.totalSlabsAllocated.incrementAndGet();
                blockCommitted = true;
                committed = true;
                return slab;
            } finally {
                if (!blockCommitted) {
                    nativeBlock.freeNow();
                }
            }
        } finally {
            if (arenaLocalCapped && !committed) {
                this.liveOffHeapBytes.addAndGet(-allocBytes);
            }
        }
    }

    private boolean tryReserveArenaLocalOffHeapBytes(final int allocBytes, final boolean gpuWriter) {
        final long cap = gpuWriter
            ? this.maxTotalOffHeapBytesOverride
            : effectiveStandardMaxTotalOffHeapBytes();
        if (tryCasArenaLocalBytes(allocBytes, cap)) {
            return true;
        }
        QsbrReclaimer.tryAdvanceAndDrain(2048);
        trimPooledSlabs(allocBytes, gpuWriter);
        return tryCasArenaLocalBytes(allocBytes, cap);
    }

    private boolean tryCasArenaLocalBytes(final int allocBytes, final long cap) {
        while (true) {
            final long cur = this.liveOffHeapBytes.get();
            if (cur > cap - allocBytes) {
                return false;
            }
            if (this.liveOffHeapBytes.compareAndSet(cur, cur + allocBytes)) {
                return true;
            }
        }
    }

    private @Nullable ActiveSlab pollReusablePooledSlab(final int deviceIndex, final int minRequiredBytes) {
        final ConcurrentLinkedDeque<ActiveSlab> freePool = this.freeSlabsByDevice.computeIfAbsent(
            deviceIndex, ignored -> new ConcurrentLinkedDeque<>()
        );
        while (true) {
            final ActiveSlab pooled = freePool.pollFirst();
            if (pooled == null) {
                return null;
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
    }

    private ActiveSlab acquireFreshSlab(final int deviceIndex, final int minRequiredBytes) {
        final ActiveSlab reused = pollReusablePooledSlab(deviceIndex, minRequiredBytes);
        if (reused != null) {
            return reused;
        }

        final int allocBytes = Math.max(targetSlabBytesForDevice(deviceIndex), align4K(minRequiredBytes));
        final long maxTotalBytes = effectiveMaxTotalOffHeapBytes();
        if (this.liveOffHeapBytes.get() + allocBytes > maxTotalBytes) {
            trimPooledSlabs(allocBytes);
        }
        if (deviceIndex >= 0 && GoldLeafOpenClBridge.isInitializedAndAvailable() && tryReservePinnedBudget(allocBytes)) {
            final NativeOffHeapAllocator.ExternalReservation extToken =
                NativeOffHeapAllocator.reserveExternalBytesUnbounded(allocBytes);
            long pinnedHandle = 0L;
            boolean pinnedCommitted = false;
            try {
                final GoldLeafOpenClBridge.PinnedHostSlab pinned =
                    GoldLeafOpenClBridge.allocPinnedSlab(deviceIndex, allocBytes);
                if (pinned != null) {
                    pinnedHandle = pinned.nativeHandle();
                    final ByteBuffer directBuf = pinned.buffer().order(ByteOrder.LITTLE_ENDIAN);
                    final ActiveSlab slab = new ActiveSlab(
                        this, deviceIndex, directBuf, pinnedHandle, null, extToken
                    );
                    this.liveOffHeapBytes.addAndGet(allocBytes);
                    this.totalSlabsAllocated.incrementAndGet();
                    pinnedCommitted = true;
                    return slab;
                }
            } finally {
                if (!pinnedCommitted) {
                    if (pinnedHandle != 0L) {
                        GoldLeafOpenClBridge.releasePinnedSlab(pinnedHandle);
                    }
                    extToken.close();
                    this.livePinnedBytes.addAndGet(-allocBytes);
                }
            }
        }
        final NativeOffHeapAllocator.NativeBlock nativeBlock =
            NativeOffHeapAllocator.allocateZeroed(allocBytes, 4096L, true);
        boolean blockCommitted = false;
        try {
            final ByteBuffer directBuf = nativeBlock.asByteBuffer();
            final ActiveSlab slab = new ActiveSlab(this, deviceIndex, directBuf, 0L, nativeBlock, null);
            this.liveOffHeapBytes.addAndGet(allocBytes);
            this.totalSlabsAllocated.incrementAndGet();
            blockCommitted = true;
            return slab;
        } finally {
            if (!blockCommitted) {
                nativeBlock.freeNow();
            }
        }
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

    private int targetSlabBytesForDevice(final int deviceIndex) {
        return deviceIndex >= 0
            ? this.defaultSlabBytes
            : Math.min(this.defaultSlabBytes, CPU_RESIDENCY_SLAB_BYTES);
    }

    private void onSlabReclaimable(final ActiveSlab slab) {
        if (!slab.tryClaimForReclaim()) {
            return;
        }
        this.retiredLiveSlabs.remove(slab);
        final ConcurrentLinkedDeque<ActiveSlab> freePool = this.freeSlabsByDevice.computeIfAbsent(
            slab.deviceIndex(), ignored -> new ConcurrentLinkedDeque<>()
        );
        if (slab.capacity() == targetSlabBytesForDevice(slab.deviceIndex()) && this.maxPooledSlabsPerDevice > 0) {
            final long nowNanos = System.nanoTime();
            slab.markPooled(nowNanos);
            this.pooledOffHeapBytes.addAndGet(slab.capacity());
            if (slab.isPinned()) {
                this.pooledPinnedBytes.addAndGet(slab.capacity());
            }
            this.totalSlabsRecycled.incrementAndGet();
            // FIFO enqueue: newly emptied slabs stay mapped while oldest idle slabs recycle/evict first.
            freePool.offerLast(slab);
            final boolean gpuSlab = slab.deviceIndex() >= 0;
            final long arenaCap = gpuSlab
                ? effectiveMaxTotalOffHeapBytes()
                : effectiveStandardMaxTotalOffHeapBytes();
            final long globalCap = gpuSlab
                ? NativeOffHeapAllocator.effectiveGlobalOffHeapBudgetBytes()
                : NativeOffHeapAllocator.effectiveStandardOffHeapBudgetBytes();
            while (freePool.size() > this.maxPooledSlabsPerDevice
                || this.liveOffHeapBytes.get() > arenaCap
                || NativeOffHeapAllocator.totalReservedOffHeapBytes() > globalCap) {
                final ActiveSlab oldest = freePool.pollFirst();
                if (oldest == null) {
                    break;
                }
                if (oldest == slab
                    && freePool.isEmpty()
                    && this.liveOffHeapBytes.get() <= arenaCap
                    && NativeOffHeapAllocator.totalReservedOffHeapBytes() <= globalCap) {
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
     * GPU PCIe DMA and sliced zero-copy by live {@link GoldLeafOffHeapBlockSectionBacking}
     * instances.
     */
    public static final class ActiveSlab {
        private final GoldLeafActivePinnedArena ownerArena;
        private final int deviceIndex;
        private final ByteBuffer buffer;
        private final long nativeHandle;
        private final NativeOffHeapAllocator.@Nullable NativeBlock nativeBlock;
        private final NativeOffHeapAllocator.@Nullable ExternalReservation externalReservation;
        private final AtomicBoolean pinnedReleased;
        private final Cleaner.@Nullable Cleanable pinnedFallbackCleanable;
        private final int capacity;
        private int bumpCursor;
        private static final int STATE_ACTIVE = 0;
        private static final int STATE_RETIRED = 1;
        private static final int STATE_RECLAIMING = 2;
        private static final int STATE_POOLED = 3;
        private static final int STATE_FREED = 4;

        private static final int EVAC_WEAK_CHUNK_SHIFT = 9;
        private static final int EVAC_WEAK_CHUNK_SIZE = 1 << EVAC_WEAK_CHUNK_SHIFT; // 512 slots/chunk
        private static final int EVAC_WEAK_CHUNK_MASK = EVAC_WEAK_CHUNK_SIZE - 1;

        private static final int EVAC_OFFHEAP_CHUNK_SHIFT = 10;
        private static final int EVAC_OFFHEAP_CHUNK_INTS = 1 << EVAC_OFFHEAP_CHUNK_SHIFT; // 1024 ints = 4 KiB/chunk
        private static final int EVAC_OFFHEAP_CHUNK_MASK = EVAC_OFFHEAP_CHUNK_INTS - 1;
        private static final long EVAC_OFFHEAP_CHUNK_BYTES = (long) EVAC_OFFHEAP_CHUNK_INTS << 2;

        private final AtomicInteger liveRefs = new AtomicInteger();
        private final AtomicInteger liveSliceBytes = new AtomicInteger();
        private final AtomicInteger gatherWritePins = new AtomicInteger();
        private final AtomicInteger state = new AtomicInteger(STATE_ACTIVE);
        private volatile long retiredAtNanos;
        private volatile long pooledAtNanos;
        private final EvacRegistryMode evacMode;
        private final Object evacRefsLock = new Object();
        private @Nullable ArrayList<WeakReference<GoldLeafOffHeapBlockSectionBacking>[]> evacWeakChunks;
        private @Nullable ArrayList<NativeOffHeapAllocator.NativeBlock> evacOffHeapChunks;
        private int evacRefCount;

        ActiveSlab(
            final GoldLeafActivePinnedArena ownerArena,
            final int deviceIndex,
            final ByteBuffer buffer,
            final long nativeHandle,
            final NativeOffHeapAllocator.@Nullable NativeBlock nativeBlock,
            final NativeOffHeapAllocator.@Nullable ExternalReservation externalReservation
        ) {
            this.ownerArena = Objects.requireNonNull(ownerArena, "ownerArena");
            this.evacMode = ownerArena.evacMode;
            this.deviceIndex = deviceIndex;
            this.buffer = Objects.requireNonNull(buffer, "buffer");
            this.nativeHandle = nativeHandle;
            this.nativeBlock = nativeBlock;
            this.externalReservation = externalReservation;
            this.capacity = buffer.capacity();
            if (nativeHandle != 0L) {
                this.pinnedReleased = new AtomicBoolean(false);
                this.pinnedFallbackCleanable = SLAB_CLEANER.register(
                    this,
                    new PinnedSlabCleanupAction(
                        this.ownerArena,
                        nativeHandle,
                        this.capacity,
                        externalReservation,
                        this.pinnedReleased
                    )
                );
            } else {
                this.pinnedReleased = new AtomicBoolean(true);
                this.pinnedFallbackCleanable = null;
            }
        }

        private static final class PinnedSlabCleanupAction implements Runnable {
            private final GoldLeafActivePinnedArena ownerArena;
            private final long nativeHandle;
            private final int capacity;
            private final NativeOffHeapAllocator.@Nullable ExternalReservation externalReservation;
            private final AtomicBoolean pinnedReleased;

            PinnedSlabCleanupAction(
                final GoldLeafActivePinnedArena ownerArena,
                final long nativeHandle,
                final int capacity,
                final NativeOffHeapAllocator.@Nullable ExternalReservation externalReservation,
                final AtomicBoolean pinnedReleased
            ) {
                this.ownerArena = ownerArena;
                this.nativeHandle = nativeHandle;
                this.capacity = capacity;
                this.externalReservation = externalReservation;
                this.pinnedReleased = pinnedReleased;
            }

            @Override
            public void run() {
                if (this.pinnedReleased.compareAndSet(false, true)) {
                    GoldLeafOpenClBridge.releasePinnedSlab(this.nativeHandle);
                    this.ownerArena.livePinnedBytes.addAndGet(-this.capacity);
                    this.ownerArena.liveOffHeapBytes.addAndGet(-this.capacity);
                    if (this.externalReservation != null) {
                        this.externalReservation.close();
                    }
                }
            }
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
         * {@link #registerEvacuableBacking(GoldLeafOffHeapBlockSectionBacking)} strictly after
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

        /**
         * Retains a slice refcount without registering a per-section {@link Cleaner}
         * ({@code goldleaf-ADR-053}, {@code S-002}). Callers MUST pair every successful retain with
         * exactly one {@link #releaseSliceManual(int)} call (either synchronously on chunk unload or
         * via {@link dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer#retireAction(Runnable)}).
         */
        void retainSliceManual(final int sliceBytes) {
            final int trackedBytes = Math.max(0, sliceBytes);
            this.liveRefs.incrementAndGet();
            if (trackedBytes > 0) {
                this.liveSliceBytes.addAndGet(trackedBytes);
            }
        }

        /**
         * Fail-closed slice retain for {@code snapshotCopy()} over an already-published slab:
         * succeeds only while this slab is {@code STATE_ACTIVE} or {@code STATE_RETIRED} with live
         * references, preventing resurrection of a reclaiming or pooled slab ({@code S-002}).
         */
        boolean tryRetainExistingSlice(final int sliceBytes) {
            final int trackedBytes = Math.max(0, sliceBytes);
            while (true) {
                final int st = this.state.get();
                if (st == STATE_FREED || st == STATE_RECLAIMING) {
                    return false;
                }
                final int refs = this.liveRefs.get();
                if (refs <= 0 && st != STATE_ACTIVE && this.gatherWritePins.get() == 0) {
                    return false;
                }
                if (this.liveRefs.compareAndSet(refs, refs + 1)) {
                    final int postSt = this.state.get();
                    if (postSt == STATE_FREED || postSt == STATE_RECLAIMING) {
                        this.liveRefs.decrementAndGet();
                        return false;
                    }
                    if (trackedBytes > 0) {
                        this.liveSliceBytes.addAndGet(trackedBytes);
                    }
                    return true;
                }
            }
        }

        void releaseSliceManual(final int sliceBytes) {
            final int trackedBytes = Math.max(0, sliceBytes);
            if (trackedBytes > 0) {
                this.liveSliceBytes.addAndGet(-trackedBytes);
            }
            releaseOne();
        }

        @SuppressWarnings("unchecked")
        void registerEvacuableBacking(final GoldLeafOffHeapBlockSectionBacking backing) {
            if (backing == null || backing.isLeaseReleased()) {
                return;
            }
            if (this.evacMode == EvacRegistryMode.OFFHEAP_SLOT) {
                final int slotId = backing.ensureEvacHandleSlot();
                if (slotId < 0) {
                    return;
                }
                synchronized (this.evacRefsLock) {
                    if (this.evacOffHeapChunks == null) {
                        this.evacOffHeapChunks = new ArrayList<>(4);
                    }
                    if (this.evacRefCount > 0 && (this.evacRefCount & EVAC_OFFHEAP_CHUNK_MASK) == 0
                        && this.liveRefs.get() < (this.evacRefCount >>> 1)) {
                        compactOffHeapSlotsLocked(null);
                    }
                    final int chunkIdx = this.evacRefCount >>> EVAC_OFFHEAP_CHUNK_SHIFT;
                    final int slotIdx = this.evacRefCount & EVAC_OFFHEAP_CHUNK_MASK;
                    if (chunkIdx >= this.evacOffHeapChunks.size()) {
                        this.evacOffHeapChunks.add(
                            NativeOffHeapAllocator.allocateZeroed(EVAC_OFFHEAP_CHUNK_BYTES, 64L, false)
                        );
                    }
                    final MemorySegment seg = this.evacOffHeapChunks.get(chunkIdx).segment();
                    INT_LE_VH.set(seg, (long) slotIdx << 2, slotId);
                    this.evacRefCount++;
                }
                return;
            }
            synchronized (this.evacRefsLock) {
                if (this.evacWeakChunks == null) {
                    this.evacWeakChunks = new ArrayList<>(4);
                }
                if (this.evacRefCount > 0 && (this.evacRefCount & EVAC_WEAK_CHUNK_MASK) == 0
                    && this.liveRefs.get() < (this.evacRefCount >>> 1)) {
                    compactWeakChunksLocked(null);
                }
                final int chunkIdx = this.evacRefCount >>> EVAC_WEAK_CHUNK_SHIFT;
                final int slotIdx = this.evacRefCount & EVAC_WEAK_CHUNK_MASK;
                if (chunkIdx >= this.evacWeakChunks.size()) {
                    this.evacWeakChunks.add(
                        (WeakReference<GoldLeafOffHeapBlockSectionBacking>[]) new WeakReference<?>[EVAC_WEAK_CHUNK_SIZE]
                    );
                }
                this.evacWeakChunks.get(chunkIdx)[slotIdx] = new WeakReference<>(backing);
                this.evacRefCount++;
            }
        }

        List<GoldLeafOffHeapBlockSectionBacking> snapshotEvacuableBackings() {
            synchronized (this.evacRefsLock) {
                if (this.evacRefCount == 0) {
                    return List.of();
                }
                final List<GoldLeafOffHeapBlockSectionBacking> live =
                    new ArrayList<>(Math.min(this.evacRefCount, Math.max(16, this.liveRefs.get())));
                if (this.evacMode == EvacRegistryMode.OFFHEAP_SLOT) {
                    if (this.evacOffHeapChunks == null) {
                        return List.of();
                    }
                    compactOffHeapSlotsLocked(live);
                    return live;
                }
                if (this.evacWeakChunks == null) {
                    return List.of();
                }
                compactWeakChunksLocked(live);
                return live;
            }
        }

        private void compactWeakChunksLocked(final @Nullable List<GoldLeafOffHeapBlockSectionBacking> outLive) {
            final ArrayList<WeakReference<GoldLeafOffHeapBlockSectionBacking>[]> chunks = this.evacWeakChunks;
            if (chunks == null || this.evacRefCount == 0) {
                return;
            }
            int writeIdx = 0;
            final int total = this.evacRefCount;
            for (int i = 0; i < total; i++) {
                final WeakReference<GoldLeafOffHeapBlockSectionBacking> ref =
                    chunks.get(i >>> EVAC_WEAK_CHUNK_SHIFT)[i & EVAC_WEAK_CHUNK_MASK];
                final GoldLeafOffHeapBlockSectionBacking b = ref != null ? ref.get() : null;
                if (b != null && !b.isLeaseReleased() && b.activeSlab() == this) {
                    if (outLive != null) {
                        outLive.add(b);
                    }
                    chunks.get(writeIdx >>> EVAC_WEAK_CHUNK_SHIFT)[writeIdx & EVAC_WEAK_CHUNK_MASK] = ref;
                    writeIdx++;
                }
            }
            final int keepChunks = writeIdx == 0 ? 1 : ((writeIdx + EVAC_WEAK_CHUNK_MASK) >>> EVAC_WEAK_CHUNK_SHIFT);
            final int clearEnd = Math.min(total, keepChunks << EVAC_WEAK_CHUNK_SHIFT);
            for (int i = writeIdx; i < clearEnd; i++) {
                chunks.get(i >>> EVAC_WEAK_CHUNK_SHIFT)[i & EVAC_WEAK_CHUNK_MASK] = null;
            }
            while (chunks.size() > keepChunks) {
                chunks.remove(chunks.size() - 1);
            }
            this.evacRefCount = writeIdx;
        }

        private void compactOffHeapSlotsLocked(final @Nullable List<GoldLeafOffHeapBlockSectionBacking> outLive) {
            final ArrayList<NativeOffHeapAllocator.NativeBlock> chunks = this.evacOffHeapChunks;
            if (chunks == null || this.evacRefCount == 0) {
                return;
            }
            int writeIdx = 0;
            final int total = this.evacRefCount;
            for (int i = 0; i < total; i++) {
                final MemorySegment srcSeg = chunks.get(i >>> EVAC_OFFHEAP_CHUNK_SHIFT).segment();
                final int slotId = (int) INT_LE_VH.get(srcSeg, (long) (i & EVAC_OFFHEAP_CHUNK_MASK) << 2);
                final GoldLeafOffHeapBlockSectionBacking b = OFFHEAP_EVAC_HANDLE_TABLE.get(slotId);
                if (b != null && !b.isLeaseReleased() && b.activeSlab() == this) {
                    if (outLive != null) {
                        outLive.add(b);
                    }
                    if (writeIdx != i) {
                        final MemorySegment dstSeg = chunks.get(writeIdx >>> EVAC_OFFHEAP_CHUNK_SHIFT).segment();
                        INT_LE_VH.set(dstSeg, (long) (writeIdx & EVAC_OFFHEAP_CHUNK_MASK) << 2, slotId);
                    }
                    writeIdx++;
                }
            }
            final int keepChunks = writeIdx == 0 ? 0 : ((writeIdx + EVAC_OFFHEAP_CHUNK_MASK) >>> EVAC_OFFHEAP_CHUNK_SHIFT);
            while (chunks.size() > keepChunks) {
                final NativeOffHeapAllocator.NativeBlock dropped = chunks.remove(chunks.size() - 1);
                dropped.freeNow();
            }
            this.evacRefCount = writeIdx;
        }

        private void clearEvacRefs() {
            synchronized (this.evacRefsLock) {
                this.evacWeakChunks = null;
                if (this.evacOffHeapChunks != null) {
                    for (int i = 0; i < this.evacOffHeapChunks.size(); i++) {
                        this.evacOffHeapChunks.get(i).freeNow();
                    }
                    this.evacOffHeapChunks = null;
                }
                this.evacRefCount = 0;
            }
        }

        int evacOffHeapChunkCount() {
            synchronized (this.evacRefsLock) {
                return this.evacOffHeapChunks != null ? this.evacOffHeapChunks.size() : 0;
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
            if (this.nativeHandle != 0L) {
                if (this.pinnedReleased.compareAndSet(false, true)) {
                    GoldLeafOpenClBridge.releasePinnedSlab(this.nativeHandle);
                    this.ownerArena.livePinnedBytes.addAndGet(-this.capacity);
                    this.ownerArena.liveOffHeapBytes.addAndGet(-this.capacity);
                    if (this.externalReservation != null) {
                        this.externalReservation.close();
                    }
                }
                if (this.pinnedFallbackCleanable != null) {
                    this.pinnedFallbackCleanable.clean();
                }
            } else {
                this.ownerArena.liveOffHeapBytes.addAndGet(-this.capacity);
                if (this.nativeBlock != null) {
                    this.nativeBlock.freeNow();
                }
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
