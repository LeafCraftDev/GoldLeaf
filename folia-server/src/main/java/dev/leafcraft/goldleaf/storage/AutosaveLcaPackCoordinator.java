package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.compute.GoldLeafComputeServiceImpl;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaSectionPackKernel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.papermc.paper.compute.ComputeService;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code P2_STEADY_STATE_IO_NET} batch coordinator for autosave {@code .lca} section
 * packing ({@code goldleaf-ADR-027} §3.1).
 *
 * <p>Slices eligible dirty {@code 2..16}-state section snapshots into bounded micro-batches
 * ({@code <= 64} sections per GPU dispatch to stay within {@code compute.arbiter.p2-max-dispatch-ms}),
 * acquires a single {@link GoldLeafWorkloadArbiter.PriorityLane#P2_STEADY_STATE_IO_NET} lease per
 * micro-batch, dispatches {@link LcaSectionPackKernel} via
 * {@link GoldLeafComputeServiceImpl#dispatchPreAdmittedSync}, validates every GPU payload through
 * {@link LcaBlockSection#fromPreEncodedDeltaRoaring}, and spills seamlessly to CPU
 * {@link LcaBlockSection#encodeFromRuntimeVoxels} on sub-threshold batches, preemption,
 * flat-preferred overflow, or OpenCL faults ({@code S-002}, {@code S-004}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-005, goldleaf-ADR-004, goldleaf-ADR-017
 * @trace S-002, S-004, S-005
 */
@NullMarked
public final class AutosaveLcaPackCoordinator {

    private static final Logger LOGGER = LoggerFactory.getLogger(AutosaveLcaPackCoordinator.class);
    private static final String OWNER_ID = "goldleaf:autosave_lca_pack";

    private static final AtomicReference<ComputeService.@Nullable ComputeKernelHandle> CACHED_KERNEL_HANDLE =
        new AtomicReference<>();
    private static final AtomicLong TOTAL_GPU_PACKED_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_CPU_FALLBACK_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_MICRO_BATCHES = new AtomicLong();
    private static final AtomicLong TOTAL_DIRECT_SLAB_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_COALESCED_DISK_FLUSHES = new AtomicLong();

    public static final int DISK_COALESCE_MAX_SECTIONS = LcaSectionPackKernel.MAX_SECTIONS_PER_MICRO_BATCH;
    public static final long DISK_COALESCE_DEADLINE_MS = 2L;

    private record PendingDiskSave(
        List<LcaSectionPackKernel.SectionInput> inputs,
        SectionPackSink sink,
        CompletableFuture<List<SlabSliceHandle>> future
    ) {
    }

    private static final Object DISK_COALESCE_LOCK = new Object();
    private static final List<PendingDiskSave> PENDING_DISK_SAVES = new ArrayList<>();
    private static int pendingDiskSaveSections;
    private static @Nullable ScheduledFuture<?> pendingDiskFlushFuture;
    private static final ScheduledExecutorService DISK_COALESCE_TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread t = new Thread(r, "GoldLeaf-LcaDiskCoalesce");
        t.setDaemon(true);
        return t;
    });

    public static long totalGpuPackedSections() {
        return TOTAL_GPU_PACKED_SECTIONS.get();
    }

    public static long totalCpuFallbackSections() {
        return TOTAL_CPU_FALLBACK_SECTIONS.get();
    }

    public static long totalMicroBatches() {
        return TOTAL_MICRO_BATCHES.get();
    }

    public static long totalDirectSlabSections() {
        return TOTAL_DIRECT_SLAB_SECTIONS.get();
    }

    public static long totalCoalescedDiskFlushes() {
        return TOTAL_COALESCED_DISK_FLUSHES.get();
    }

    /**
     * Zero-heap-copy handle to a validated `.lca` section packed directly into an
     * {@link GoldLeafActivePinnedArena.ActiveSlab} ({@code goldleaf-ADR-031} §2.1–2.2).
     *
     * <p>Carries independent, idempotent pin release for gather-write I/O ({@code FLUSH_DISK}) and
     * transient attach handoff ({@code ATTACH_RAM}) so both consumers can share one off-heap slice
     * with zero copies and zero slab leaks ({@code S-002}).</p>
     */
    public static final class SlabSliceHandle {
        private final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab;
        private final @Nullable ByteBuffer slabBuf;
        private final int payloadOffset;
        private final int payloadLength;
        private final int curveId;
        private final int blockMode;
        private final int flatBits;
        private final long octreeMask64;
        private final int[] paletteRuntimeIds;
        private final int outMode;
        private final int uniformStateId;
        private final AtomicBoolean gatherPinHeld;
        private final AtomicBoolean attachPinHeld;

        private SlabSliceHandle(
            final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
            final @Nullable ByteBuffer slabBuf,
            final int payloadOffset,
            final int payloadLength,
            final int curveId,
            final int blockMode,
            final int flatBits,
            final long octreeMask64,
            final int[] paletteRuntimeIds,
            final int outMode,
            final int uniformStateId,
            final boolean gatherPinHeld,
            final boolean attachPinHeld
        ) {
            this.slab = slab;
            this.slabBuf = slabBuf;
            this.payloadOffset = payloadOffset;
            this.payloadLength = payloadLength;
            this.curveId = curveId;
            this.blockMode = blockMode;
            this.flatBits = flatBits;
            this.octreeMask64 = octreeMask64;
            this.paletteRuntimeIds = paletteRuntimeIds;
            this.outMode = outMode;
            this.uniformStateId = uniformStateId;
            this.gatherPinHeld = new AtomicBoolean(gatherPinHeld);
            this.attachPinHeld = new AtomicBoolean(attachPinHeld);
        }

        public static SlabSliceHandle uniform(final int uniformStateId) {
            return new SlabSliceHandle(
                null, null, 0, 0, 0, 0, 0, 0L, new int[] {uniformStateId},
                LcaSectionPackKernel.OUT_MODE_UNIFORM, uniformStateId, false, false
            );
        }

        public GoldLeafActivePinnedArena.@Nullable ActiveSlab slab() {
            return this.slab;
        }

        public @Nullable ByteBuffer slabBuf() {
            return this.slabBuf;
        }

        public int payloadOffset() {
            return this.payloadOffset;
        }

        public int payloadLength() {
            return this.payloadLength;
        }

        public int curveId() {
            return this.curveId;
        }

        public int blockMode() {
            return this.blockMode;
        }

        public int flatBits() {
            return this.flatBits;
        }

        public long octreeMask64() {
            return this.octreeMask64;
        }

        public int[] paletteRuntimeIds() {
            return this.paletteRuntimeIds;
        }

        public int outMode() {
            return this.outMode;
        }

        public int uniformStateId() {
            return this.uniformStateId;
        }

        public boolean isUniform() {
            return this.outMode == LcaSectionPackKernel.OUT_MODE_UNIFORM;
        }

        public boolean hasOffHeapSlice() {
            return this.slab != null && this.slabBuf != null && this.payloadLength > 0;
        }

        /**
         * Returns a zero-copy {@link LcaBlockSection.DirectSectionRef} for vectored
         * {@code FileChannel.write(ByteBuffer[])} gather-writes ({@code goldleaf-ADR-030},
         * {@code goldleaf-ADR-031} §2.1).
         */
        public LcaBlockSection.@Nullable DirectSectionRef toDirectSectionRef() {
            if (!hasOffHeapSlice()) {
                return null;
            }
            return new LcaBlockSection.DirectSectionRef(
                this.curveId & 3,
                this.blockMode & 3,
                this.flatBits & 0xFF,
                this.octreeMask64,
                this.paletteRuntimeIds.length,
                this.slabBuf,
                this.payloadOffset,
                this.payloadLength
            );
        }

        /**
         * Activates a live zero-copy {@link GoldLeafOffHeapBlockSectionBacking} directly over
         * this slab slice (retaining a {@link java.lang.ref.Cleaner}-managed SMR lease on
         * {@link #slab()}).
         */
        // Defensive null guard for unmapped Block.stateById runtime IDs.
        @SuppressWarnings("java:S2583")
        public @Nullable GoldLeafOffHeapBlockSectionBacking tryActivateOffHeap(final @Nullable String worldId) {
            if (!hasOffHeapSlice() || this.paletteRuntimeIds.length < 2) {
                return null;
            }
            final BlockState[] pal = new BlockState[this.paletteRuntimeIds.length];
            for (int i = 0; i < this.paletteRuntimeIds.length; i++) {
                final BlockState st = Block.stateById(this.paletteRuntimeIds[i]);
                if (st == null) {
                    return null;
                }
                pal[i] = st;
            }
            if ((this.blockMode & 3) == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK) {
                return GoldLeafOffHeapBlockSectionBacking.tryActivateFlatBitpackFromOffHeap(
                    this.slab,
                    this.slabBuf,
                    this.payloadOffset,
                    this.payloadLength,
                    this.flatBits,
                    this.octreeMask64,
                    pal,
                    this.paletteRuntimeIds,
                    worldId
                );
            }
            return GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                this.slab,
                this.slabBuf,
                this.payloadOffset,
                this.payloadLength,
                this.curveId,
                this.blockMode,
                this.octreeMask64,
                pal,
                this.paletteRuntimeIds,
                worldId
            );
        }

        public void releaseGatherWritePin() {
            if (this.slab != null && this.gatherPinHeld.compareAndSet(true, false)) {
                this.slab.releaseGatherWritePin();
            }
        }

        public void releaseAttachPin() {
            if (this.slab != null && this.attachPinHeld.compareAndSet(true, false)) {
                this.slab.endWaveRead();
            }
        }

        public void releaseAllPins() {
            releaseGatherWritePin();
            releaseAttachPin();
        }
    }

    /**
     * Aggregated result for direct {@link GoldLeafActivePinnedArena.ActiveSlab} packing
     * ({@code goldleaf-ADR-031} §2.1).
     */
    public record SlabBatchResult(
        List<SlabSliceHandle> slices,
        int gpuPackedCount,
        int cpuFallbackCount,
        int microBatchDispatches,
        GoldLeafWorkloadArbiter.SpillReason lastSpillReason
    ) {
        public boolean usedGpu() {
            return this.gpuPackedCount > 0;
        }
    }

    /**
     * Aggregated result for a batch of packed autosave sections.
     */
    public record BatchResult(
        List<LcaSectionPackKernel.DecodedSection> sections,
        int gpuPackedCount,
        int cpuFallbackCount,
        int microBatchDispatches,
        GoldLeafWorkloadArbiter.SpillReason lastSpillReason
    ) {
        public boolean usedGpu() {
            return this.gpuPackedCount > 0;
        }
    }

    private AutosaveLcaPackCoordinator() {
    }

    /**
     * Returns {@code true} when batched GPU {@code .lca} autosave/compaction packing is
     * enabled by configuration and backed by an available OpenCL GPU device.
     *
     * <p>CPU-only hosts short-circuit via cached volatile reads with zero allocation and zero
     * coalescing delay ({@code goldleaf-ADR-027} §3.1, {@code S-005}).
     */
    public static boolean isGpuPackingActive() {
        return isGpuPackingActive(GoldLeafWorkloadArbiter.global(), GoldLeafComputeServiceImpl.global());
    }

    static boolean isGpuPackingActive(
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable GoldLeafComputeServiceImpl computeService
    ) {
        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = arbiter.currentPolicy();
        return policy.enabled()
            && policy.autosaveLcaPackEnabled()
            && computeService != null
            && computeService.isEnabled()
            && computeService.isGpuInitializedAndAvailable();
    }

    /**
     * Packs a batch of immutable section snapshots using the global arbiter and compute service.
     */
    public static BatchResult packBatch(final List<LcaSectionPackKernel.SectionInput> sections) {
        final GoldLeafWorkloadArbiter arbiter = GoldLeafWorkloadArbiter.global();
        final GoldLeafComputeServiceImpl compute = GoldLeafComputeServiceImpl.global();
        final ComputeService.ComputeKernelHandle handle = arbiter.currentPolicy().autosaveLcaPackEnabled()
            ? getOrAcquireKernelHandle(compute)
            : null;
        return packBatch(sections, arbiter, compute, handle, System.nanoTime());
    }

    /**
     * Packs a batch of immutable section snapshots with explicit arbiter, compute service, kernel
     * handle, and deterministic timestamp (for Gate 1 tests and benchmarks).
     */
    public static BatchResult packBatch(
        final List<LcaSectionPackKernel.SectionInput> sections,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final ComputeService.@Nullable ComputeKernelHandle kernelHandle,
        final long nowNanos
    ) {
        Objects.requireNonNull(sections, "sections");
        Objects.requireNonNull(arbiter, "arbiter");

        final int total = sections.size();
        if (total == 0) {
            return new BatchResult(List.of(), 0, 0, 0, GoldLeafWorkloadArbiter.SpillReason.NONE);
        }

        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = arbiter.currentPolicy();
        if (!policy.autosaveLcaPackEnabled()
            || computeService == null
            || kernelHandle == null
            || kernelHandle.isClosed()) {
            return encodeAllCpu(sections, GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED);
        }

        final int minBatch = policy.autosaveLcaPackMinSections();
        if (total < minBatch) {
            // Record the sub-threshold spill via arbiter telemetry for observability.
            final GoldLeafWorkloadArbiter.DispatchAdmission probe = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
                0L,
                total,
                minBatch,
                computeService.gpuCircuitBreaker(),
                nowNanos
            );
            if (probe.lease() != null) {
                probe.lease().close();
            }
            return encodeAllCpu(sections, GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD);
        }

        final List<LcaSectionPackKernel.DecodedSection> results = new ArrayList<>(total);
        int gpuPacked = 0;
        int cpuFallback = 0;
        int microDispatches = 0;
        GoldLeafWorkloadArbiter.SpillReason lastSpill = GoldLeafWorkloadArbiter.SpillReason.NONE;

        for (int offset = 0; offset < total; offset += LcaSectionPackKernel.MAX_SECTIONS_PER_MICRO_BATCH) {
            final int end = Math.min(total, offset + LcaSectionPackKernel.MAX_SECTIONS_PER_MICRO_BATCH);
            final List<LcaSectionPackKernel.SectionInput> slice = sections.subList(offset, end);
            final int sliceSize = slice.size();
            final long estVram = (long) sliceSize * LcaSectionPackKernel.SECTION_VOXELS * 2L;

            final GoldLeafWorkloadArbiter.DispatchAdmission admission = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
                estVram,
                total,
                minBatch,
                computeService.gpuCircuitBreaker(),
                nowNanos
            );
            if (!admission.admittedGpu() || admission.lease() == null) {
                lastSpill = admission.spillReason();
                for (int i = 0; i < sliceSize; i++) {
                    results.add(encodeSingleCpu(slice.get(i)));
                    cpuFallback++;
                }
                continue;
            }

            try (GoldLeafWorkloadArbiter.Lease ignored = admission.lease();
                 LcaSectionPackKernel.PooledPackedBatch pooled = LcaSectionPackKernel.packBatchPooled(slice)) {
                final LcaSectionPackKernel.PackedBatch packed = pooled.batch();
                final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(
                    kernelHandle,
                    packed.toDispatchRequest()
                );
                microDispatches++;
                final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
                for (int i = 0; i < sliceSize; i++) {
                    final LcaSectionPackKernel.SectionInput sec = slice.get(i);
                    final LcaSectionPackKernel.DecodedSection decoded = LcaSectionPackKernel.decodeSection(
                        packed.outputBuffer(),
                        i,
                        sec.paletteRuntimeIds()
                    );
                    if (decoded.outMode() == LcaSectionPackKernel.OUT_MODE_DELTA_ROARING
                        || decoded.outMode() == LcaSectionPackKernel.OUT_MODE_UNIFORM) {
                        results.add(decoded);
                        if (executedOnGpu) {
                            gpuPacked++;
                        } else {
                            cpuFallback++;
                        }
                    } else {
                        // Flat-preferred overflow or non-256 workgroup device: encode cleanly on CPU.
                        results.add(encodeSingleCpu(sec));
                        cpuFallback++;
                    }
                }
            } catch (final RuntimeException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Arbiter S-004] Autosave `.lca` GPU pack failed for micro-batch ({} sections); falling back to CPU",
                    sliceSize,
                    ex
                );
                lastSpill = GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN;
                for (int i = 0; i < sliceSize; i++) {
                    results.add(encodeSingleCpu(slice.get(i)));
                    cpuFallback++;
                }
            }
        }

        if (gpuPacked > 0) {
            TOTAL_GPU_PACKED_SECTIONS.addAndGet(gpuPacked);
        }
        if (cpuFallback > 0) {
            TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(cpuFallback);
        }
        if (microDispatches > 0) {
            TOTAL_MICRO_BATCHES.addAndGet(microDispatches);
        }
        return new BatchResult(List.copyOf(results), gpuPacked, cpuFallback, microDispatches, lastSpill);
    }

    /**
     * Packs a batch of immutable section snapshots directly into {@link GoldLeafActivePinnedArena.ActiveSlab}
     * slices according to {@code sink} with zero Java heap {@code LcaBlockSection} staging
     * copies on the GPU path ({@code goldleaf-ADR-031} §2.1).
     */
    public static SlabBatchResult packBatchToSlab(
        final List<LcaSectionPackKernel.SectionInput> sections,
        final SectionPackSink sink
    ) {
        final GoldLeafWorkloadArbiter arbiter = GoldLeafWorkloadArbiter.global();
        final GoldLeafComputeServiceImpl compute = GoldLeafComputeServiceImpl.global();
        final ComputeService.ComputeKernelHandle handle = arbiter.currentPolicy().autosaveLcaPackEnabled()
            ? getOrAcquireKernelHandle(compute)
            : null;
        return packBatchToSlab(
            sections,
            sink,
            arbiter,
            compute,
            handle,
            GoldLeafActivePinnedArena.global(),
            System.nanoTime()
        );
    }

    /**
     * Packs a batch of immutable section snapshots directly into {@code arena} with explicit
     * arbiter, compute service, kernel handle, and deterministic timestamp (for Gate 1 tests).
     */
    public static SlabBatchResult packBatchToSlab(
        final List<LcaSectionPackKernel.SectionInput> sections,
        final SectionPackSink sink,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final ComputeService.@Nullable ComputeKernelHandle kernelHandle,
        final GoldLeafActivePinnedArena arena,
        final long nowNanos
    ) {
        Objects.requireNonNull(sections, "sections");
        Objects.requireNonNull(sink, "sink");
        Objects.requireNonNull(arbiter, "arbiter");
        Objects.requireNonNull(arena, "arena");

        final int total = sections.size();
        if (total == 0) {
            return new SlabBatchResult(List.of(), 0, 0, 0, GoldLeafWorkloadArbiter.SpillReason.NONE);
        }

        final boolean needGatherPin = sink == SectionPackSink.FLUSH_DISK || sink == SectionPackSink.ATTACH_RAM_AND_FLUSH_DISK;
        final boolean needAttachPin = sink == SectionPackSink.ATTACH_RAM || sink == SectionPackSink.ATTACH_RAM_AND_FLUSH_DISK;
        // Direct slab writes here are CPU ByteBuffer copies (either from LcaSectionPackKernel's
        // pooled host output buffer or CPU encoding), never OpenCL DMA targets. Always check out
        // unpinned CPU (-1) slabs so autosave compaction neither cannibalizes gpu0's pinned
        // DeviceWriterPool nor invades the dedicated GPU worldgen headroom band (goldleaf-ADR-053, S-002).
        final int deviceIndex = -1;
        final int requiredBytes = Math.max(65536, total * LcaSectionPackKernel.SECTION_VOXELS);

        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = arbiter.currentPolicy();
        final boolean canTryGpu = policy.autosaveLcaPackEnabled()
            && computeService != null
            && kernelHandle != null
            && !kernelHandle.isClosed();
        final int minBatch = policy.autosaveLcaPackMinSections();

        final List<SlabSliceHandle> results = new ArrayList<>(total);
        int gpuPacked = 0;
        int cpuFallback = 0;
        int microDispatches = 0;
        GoldLeafWorkloadArbiter.SpillReason lastSpill = GoldLeafWorkloadArbiter.SpillReason.NONE;

        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(deviceIndex, requiredBytes);
        if (slab == null) {
            return new SlabBatchResult(
                List.of(),
                0,
                0,
                0,
                GoldLeafWorkloadArbiter.SpillReason.OFFHEAP_BUDGET_EXHAUSTED
            );
        }
        try {
            if (!canTryGpu) {
                lastSpill = GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED;
                for (final LcaSectionPackKernel.SectionInput sec : sections) {
                    results.add(encodeSingleCpuToSlab(sec, slab, needGatherPin, needAttachPin));
                    cpuFallback++;
                }
            } else if (total < minBatch) {
                final GoldLeafWorkloadArbiter.DispatchAdmission probe = arbiter.tryAcquireGpuDispatch(
                    GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
                    0L,
                    total,
                    minBatch,
                    computeService.gpuCircuitBreaker(),
                    nowNanos
                );
                if (probe.lease() != null) {
                    probe.lease().close();
                }
                lastSpill = GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD;
                for (final LcaSectionPackKernel.SectionInput sec : sections) {
                    results.add(encodeSingleCpuToSlab(sec, slab, needGatherPin, needAttachPin));
                    cpuFallback++;
                }
            } else {
                for (int offset = 0; offset < total; offset += LcaSectionPackKernel.MAX_SECTIONS_PER_MICRO_BATCH) {
                    final int end = Math.min(total, offset + LcaSectionPackKernel.MAX_SECTIONS_PER_MICRO_BATCH);
                    final List<LcaSectionPackKernel.SectionInput> slice = sections.subList(offset, end);
                    final int sliceSize = slice.size();
                    final long estVram = (long) sliceSize * LcaSectionPackKernel.SECTION_VOXELS * 2L;

                    final GoldLeafWorkloadArbiter.DispatchAdmission admission = arbiter.tryAcquireGpuDispatch(
                        GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
                        estVram,
                        total,
                        minBatch,
                        computeService.gpuCircuitBreaker(),
                        nowNanos
                    );
                    if (!admission.admittedGpu() || admission.lease() == null) {
                        lastSpill = admission.spillReason();
                        for (int i = 0; i < sliceSize; i++) {
                            results.add(encodeSingleCpuToSlab(slice.get(i), slab, needGatherPin, needAttachPin));
                            cpuFallback++;
                        }
                        continue;
                    }

                    try (GoldLeafWorkloadArbiter.Lease ignored = admission.lease();
                         LcaSectionPackKernel.PooledPackedBatch pooled = LcaSectionPackKernel.packBatchPooled(slice)) {
                        final LcaSectionPackKernel.PackedBatch packed = pooled.batch();
                        final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(
                            kernelHandle,
                            packed.toDispatchRequest()
                        );
                        microDispatches++;
                        final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
                        for (int i = 0; i < sliceSize; i++) {
                            final LcaSectionPackKernel.SectionInput sec = slice.get(i);
                            final LcaSectionPackKernel.DirectSlotHeader hdr = LcaSectionPackKernel.readSlotHeader(
                                packed.outputBuffer(),
                                i,
                                sec.paletteRuntimeIds()
                            );
                            if (hdr.outMode() == LcaSectionPackKernel.OUT_MODE_UNIFORM) {
                                results.add(SlabSliceHandle.uniform(hdr.uniformStateId()));
                                if (executedOnGpu) {
                                    gpuPacked++;
                                } else {
                                    cpuFallback++;
                                }
                            } else if (hdr.outMode() == LcaSectionPackKernel.OUT_MODE_DELTA_ROARING) {
                                final SlabSliceHandle handle = writeDirectSlotToSlab(
                                    packed.outputBuffer(),
                                    hdr,
                                    slab,
                                    needGatherPin,
                                    needAttachPin
                                );
                                if (handle != null) {
                                    results.add(handle);
                                    if (executedOnGpu) {
                                        gpuPacked++;
                                    } else {
                                        cpuFallback++;
                                    }
                                } else {
                                    results.add(encodeSingleCpuToSlab(sec, slab, needGatherPin, needAttachPin));
                                    cpuFallback++;
                                }
                            } else {
                                results.add(encodeSingleCpuToSlab(sec, slab, needGatherPin, needAttachPin));
                                cpuFallback++;
                            }
                        }
                    } catch (final RuntimeException ex) {
                        LOGGER.warn(
                            "[GoldLeaf-Arbiter S-004] Direct ActiveSlab `.lca` GPU pack failed for micro-batch ({} sections); falling back to CPU",
                            sliceSize,
                            ex
                        );
                        lastSpill = GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN;
                        for (int i = 0; i < sliceSize; i++) {
                            results.add(encodeSingleCpuToSlab(slice.get(i), slab, needGatherPin, needAttachPin));
                            cpuFallback++;
                        }
                    }
                }
            }
        } catch (final Throwable t) {
            for (final SlabSliceHandle h : results) {
                h.releaseAllPins();
            }
            throw t;
        } finally {
            arena.returnWriterSlab(slab);
        }

        TOTAL_DIRECT_SLAB_SECTIONS.addAndGet(total);
        if (gpuPacked > 0) {
            TOTAL_GPU_PACKED_SECTIONS.addAndGet(gpuPacked);
        }
        if (cpuFallback > 0) {
            TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(cpuFallback);
        }
        if (microDispatches > 0) {
            TOTAL_MICRO_BATCHES.addAndGet(microDispatches);
        }
        return new SlabBatchResult(List.copyOf(results), gpuPacked, cpuFallback, microDispatches, lastSpill);
    }

    /**
     * Submits dirty sections from a chunk save for cross-chunk GPU coalescing into {@link GoldLeafActivePinnedArena.ActiveSlab}
     * ({@code goldleaf-ADR-031} §2.3).
     *
     * <p>On CPU-only hosts ({@code !isGpuPackingActive()}) or when coalescing is disabled,
     * short-circuits immediately via cached volatile reads with zero queuing delay ({@code S-005}).</p>
     */
    public static CompletableFuture<List<SlabSliceHandle>> submitCoalescedDiskSave(
        final List<LcaSectionPackKernel.SectionInput> sections,
        final SectionPackSink sink
    ) {
        Objects.requireNonNull(sections, "sections");
        Objects.requireNonNull(sink, "sink");
        if (sections.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        if (!isGpuPackingActive() || !GoldLeafConfig.get().compute.arbiter.autosaveLcaPackCoalesceDiskSaves) {
            return CompletableFuture.completedFuture(packBatchToSlab(sections, sink).slices());
        }
        final CompletableFuture<List<SlabSliceHandle>> future = new CompletableFuture<>();
        final boolean flushNow;
        synchronized (DISK_COALESCE_LOCK) {
            PENDING_DISK_SAVES.add(new PendingDiskSave(sections, sink, future));
            pendingDiskSaveSections += sections.size();
            if (pendingDiskSaveSections >= DISK_COALESCE_MAX_SECTIONS) {
                flushNow = true;
            } else {
                flushNow = false;
                if (pendingDiskFlushFuture == null || pendingDiskFlushFuture.isDone()) {
                    pendingDiskFlushFuture = DISK_COALESCE_TIMER.schedule(
                        AutosaveLcaPackCoordinator::flushCoalescedDiskSaves,
                        DISK_COALESCE_DEADLINE_MS,
                        TimeUnit.MILLISECONDS
                    );
                }
            }
        }
        if (flushNow) {
            flushCoalescedDiskSaves();
        }
        return future;
    }

    /**
     * Immediately drains and flushes any queued cross-chunk disk-save sections (for {@code save-all flush},
     * shutdown, or deadline expiry; {@code goldleaf-ADR-031} §2.3).
     */
    public static void flushCoalescedDiskSaves() {
        final List<PendingDiskSave> drained;
        synchronized (DISK_COALESCE_LOCK) {
            final ScheduledFuture<?> scheduled = pendingDiskFlushFuture;
            pendingDiskFlushFuture = null;
            if (scheduled != null && !scheduled.isDone()) {
                scheduled.cancel(false);
            }
            if (PENDING_DISK_SAVES.isEmpty()) {
                return;
            }
            drained = new ArrayList<>(PENDING_DISK_SAVES);
            PENDING_DISK_SAVES.clear();
            pendingDiskSaveSections = 0;
        }

        final Map<SectionPackSink, List<PendingDiskSave>> bySink = new EnumMap<>(SectionPackSink.class);
        for (final PendingDiskSave item : drained) {
            bySink.computeIfAbsent(item.sink(), ignored -> new ArrayList<>()).add(item);
        }

        for (final Map.Entry<SectionPackSink, List<PendingDiskSave>> entry : bySink.entrySet()) {
            final SectionPackSink sink = entry.getKey();
            final List<PendingDiskSave> group = entry.getValue();
            final List<LcaSectionPackKernel.SectionInput> combined = new ArrayList<>();
            for (final PendingDiskSave item : group) {
                combined.addAll(item.inputs());
            }
            try {
                final SlabBatchResult batch = packBatchToSlab(combined, sink);
                TOTAL_COALESCED_DISK_FLUSHES.incrementAndGet();
                final List<SlabSliceHandle> allSlices = batch.slices();
                if (allSlices.size() < combined.size()) {
                    for (final SlabSliceHandle slice : allSlices) {
                        slice.releaseGatherWritePin();
                        slice.releaseAttachPin();
                    }
                    for (final PendingDiskSave item : group) {
                        item.future().complete(List.of());
                    }
                    continue;
                }
                int cursor = 0;
                for (final PendingDiskSave item : group) {
                    final int count = item.inputs().size();
                    final List<SlabSliceHandle> sub = List.copyOf(allSlices.subList(cursor, cursor + count));
                    cursor += count;
                    item.future().complete(sub);
                }
            } catch (final Throwable t) {
                LOGGER.warn(
                    "[GoldLeaf-Arbiter S-004] Coalesced disk-save batch failed ({} sections, sink={})",
                    combined.size(),
                    sink,
                    t
                );
                for (final PendingDiskSave item : group) {
                    item.future().completeExceptionally(t);
                }
            }
        }
    }

    private static @Nullable SlabSliceHandle writeDirectSlotToSlab(
        final ByteBuffer outBuf,
        final LcaSectionPackKernel.DirectSlotHeader hdr,
        final GoldLeafActivePinnedArena.ActiveSlab slab,
        final boolean needGatherPin,
        final boolean needAttachPin
    ) {
        final int len = hdr.payloadLength();
        if (len <= 0 || slab.remaining() < len) {
            return null;
        }
        final int off = slab.commitBytes(len);
        final ByteBuffer slabBuf = slab.buffer();
        // Direct-to-direct copy into ActiveSlab with zero Java heap byte[] allocation
        slabBuf.put(off, outBuf, hdr.payloadOffsetInOutBuf(), len);
        boolean gatherPinned = false;
        boolean attachPinned = false;
        if (needGatherPin) {
            gatherPinned = slab.acquireGatherWritePin();
            if (!gatherPinned) {
                return null;
            }
        }
        if (needAttachPin) {
            slab.beginWaveRead();
            attachPinned = true;
        }
        return new SlabSliceHandle(
            slab,
            slabBuf,
            off,
            len,
            hdr.curveId(),
            hdr.blockMode(),
            0,
            hdr.octreeMask64(),
            hdr.paletteRuntimeIds(),
            LcaSectionPackKernel.OUT_MODE_DELTA_ROARING,
            -1,
            gatherPinned,
            attachPinned
        );
    }

    private static final int MAX_POOLED_CPU_SLAB_SCRATCH = 64;
    private static final ConcurrentLinkedQueue<CpuSlabScratch> CPU_SLAB_SCRATCH_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger CPU_SLAB_SCRATCH_POOL_SIZE = new AtomicInteger();

    private static final class CpuSlabScratch {
        final int[] runtimeVoxels = new int[LcaSectionPackKernel.SECTION_VOXELS];
        final LcaBlockSection.EncodeScratch encodeScratch = new LcaBlockSection.EncodeScratch();
        final LcaBlockSection.EncodedPayloadResult payloadResult = new LcaBlockSection.EncodedPayloadResult();
    }

    private static CpuSlabScratch acquireCpuSlabScratch() {
        final CpuSlabScratch pooled = CPU_SLAB_SCRATCH_POOL.poll();
        if (pooled != null) {
            CPU_SLAB_SCRATCH_POOL_SIZE.decrementAndGet();
            return pooled;
        }
        return new CpuSlabScratch();
    }

    private static void releaseCpuSlabScratch(final CpuSlabScratch scratch) {
        scratch.payloadResult.reset();
        if (CPU_SLAB_SCRATCH_POOL_SIZE.incrementAndGet() <= MAX_POOLED_CPU_SLAB_SCRATCH) {
            CPU_SLAB_SCRATCH_POOL.offer(scratch);
        } else {
            CPU_SLAB_SCRATCH_POOL_SIZE.decrementAndGet();
        }
    }

    private static SlabSliceHandle encodeSingleCpuToSlab(
        final LcaSectionPackKernel.SectionInput sec,
        final GoldLeafActivePinnedArena.ActiveSlab slab,
        final boolean needGatherPin,
        final boolean needAttachPin
    ) {
        final CpuSlabScratch ws = acquireCpuSlabScratch();
        try {
            sec.writeRuntimeVoxels4096To(ws.runtimeVoxels);
            final LcaBlockSection.EncodedPayloadResult out = ws.payloadResult;
            if (!LcaBlockSection.encodeFromRuntimeVoxelsToScratch(ws.runtimeVoxels, ws.encodeScratch, out)) {
                return SlabSliceHandle.uniform(ws.runtimeVoxels[0]);
            }
            final int payLen = out.payloadLength;
            final int off = slab.commitBytes(payLen);
            final ByteBuffer slabBuf = slab.buffer();
            slabBuf.put(off, out.payloadBuf, out.payloadOffset, payLen);
            boolean gatherPinned = false;
            boolean attachPinned = false;
            if (needGatherPin) {
                gatherPinned = slab.acquireGatherWritePin();
                if (!gatherPinned) {
                    throw new IllegalStateException("Failed to acquire gather-write pin on active writer slab");
                }
            }
            if (needAttachPin) {
                slab.beginWaveRead();
                attachPinned = true;
            }
            return new SlabSliceHandle(
                slab,
                slabBuf,
                off,
                payLen,
                out.curveId,
                out.blockMode,
                out.flatBits,
                out.octreeMask64,
                out.paletteRuntimeIds,
                LcaSectionPackKernel.OUT_MODE_DELTA_ROARING,
                -1,
                gatherPinned,
                attachPinned
            );
        } finally {
            releaseCpuSlabScratch(ws);
        }
    }

    private static final VarHandle SEG_LONG_LE_VH =
        ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN).varHandle();
    private static final ThreadLocal<byte[]> CPU_FALLBACK_ORDINAL_SCRATCH =
        ThreadLocal.withInitial(() -> new byte[LcaSectionPackKernel.SECTION_VOXELS]);

    /**
     * Releases the calling thread's cached CPU fallback ordinal scratch and pooled CPU slab workspaces ({@code S-002}).
     */
    public static void clearThreadLocalScratch() {
        CPU_FALLBACK_ORDINAL_SCRATCH.remove();
        while (CPU_SLAB_SCRATCH_POOL.poll() != null) {
            CPU_SLAB_SCRATCH_POOL_SIZE.decrementAndGet();
        }
    }
    private static final int[][] CURVE_TO_YZX = new int[4][LcaSectionPackKernel.SECTION_VOXELS];

    static {
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int yzx = (y << 8) | (z << 4) | x;
                    CURVE_TO_YZX[GoldLeafOffHeapBlockSectionBacking.CURVE_YZX][yzx] = yzx;
                    CURVE_TO_YZX[GoldLeafOffHeapBlockSectionBacking.CURVE_Y_H2][(y << 8) | xyToHilbert2D16(x, z)] = yzx;
                    CURVE_TO_YZX[GoldLeafOffHeapBlockSectionBacking.CURVE_XZY][(x << 8) | (z << 4) | y] = yzx;
                    CURVE_TO_YZX[GoldLeafOffHeapBlockSectionBacking.CURVE_H3][xyzToOctreeHilbert12(x, y, z)] = yzx;
                }
            }
        }
    }

    /**
     * Wraps a {@code HOT_MUTABLE} 4-bit {@code SimpleBitStorage} {@code long[256]} directly into a
     * {@link LcaSectionPackKernel.SectionInput} without allocating a heap {@code byte[4096]}
     * snapshot ({@code goldleaf-ADR-045} ZCR-07).
     */
    public static LcaSectionPackKernel.@Nullable SectionInput fromHot4BitLongs(
        final long[] rawWords256,
        final int[] paletteRuntimeIds
    ) {
        if (rawWords256 == null || rawWords256.length != 256
            || paletteRuntimeIds == null
            || paletteRuntimeIds.length < 2
            || paletteRuntimeIds.length > LcaSectionPackKernel.MAX_PALETTE_SIZE) {
            return null;
        }
        return LcaSectionPackKernel.SectionInput.fromPacked4BitLongs(rawWords256, paletteRuntimeIds);
    }

    /**
     * Captures a zero-{@code byte[4096]}, zero-{@code int[4096]} off-heap
     * {@link LcaSectionPackKernel.SectionInput} directly over a live
     * {@link GoldLeafOffHeapBlockSectionBacking} (pinned {@code ActiveSlab} slice + frozen 8-byte
     * {@code OffHeapDirtyOverlay} under one {@link QsbrReclaimer.EpochPinCounter};
     * {@code goldleaf-ADR-045} ZCR-07, {@code S-002}).
     *
     * <p>Returns {@code null} (and immediately releases pins) if the section has {@code < 2} or
     * {@code > 16} distinct runtime block states or cannot be pinned. Callers MUST invoke
     * {@link LcaSectionPackKernel.SectionInput#releaseOffHeap()} (or {@code try-with-resources})
     * once packing finishes or aborts ({@code S-002}).</p>
     */
    public static LcaSectionPackKernel.@Nullable SectionInput tryLeaseFromOffHeapBacking(
        final @Nullable GoldLeafOffHeapBlockSectionBacking offHeap
    ) {
        if (offHeap == null) {
            return null;
        }
        final QsbrReclaimer.EpochPinCounter epochPin = QsbrReclaimer.pinAsyncLease();
        GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot = null;
        boolean handedOff = false;
        try {
            slot = offHeap.tryCaptureWireLeaseSlot(epochPin.epoch());
            if (slot == null || slot.payloadAddr == 0L || slot.payloadLen <= 0) {
                return null;
            }
            final int mode = slot.blockMode & 3;
            if (mode == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK) {
                final int bpv = slot.flatBits;
                if (bpv < 1 || bpv > 12) {
                    return null;
                }
            } else if (mode != GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_DELTA_ROARING
                && mode != GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_DELTA_ROARING_FULL_MASK) {
                return null;
            }

            final int[] basePal = slot.paletteRuntimeIds;
            if (basePal == null || basePal.length == 0 || basePal.length > LcaSectionPackKernel.MAX_PALETTE_SIZE) {
                return null;
            }
            final int[] compactPal = new int[LcaSectionPackKernel.MAX_PALETTE_SIZE];
            final byte[] baseToCompact = new byte[basePal.length];
            int palLen = 0;
            for (int i = 0; i < basePal.length; i++) {
                final int id = basePal[i];
                int found = findStateIndex(compactPal, palLen, id);
                if (found < 0) {
                    if (palLen >= LcaSectionPackKernel.MAX_PALETTE_SIZE) {
                        return null;
                    }
                    found = palLen++;
                    compactPal[found] = id;
                }
                baseToCompact[i] = (byte) found;
            }
            if (slot.dirtyEntriesAddr != 0L && slot.dirtySlotCap > 0) {
                final int cap = slot.dirtySlotCap;
                final MemorySegment dirtySeg = MemorySegment.ofAddress(slot.dirtyEntriesAddr)
                    .reinterpret((long) cap << 3);
                for (int i = 0; i < cap; i++) {
                    final long entry = (long) SEG_LONG_LE_VH.getAcquire(dirtySeg, (long) i << 3);
                    final int pos12 = (int) (entry >>> GoldLeafOffHeapBlockSectionBacking.DIRTY64_POS_SHIFT) - 1;
                    if (pos12 >= 0 && pos12 < LcaSectionPackKernel.SECTION_VOXELS) {
                        final int stateId = (int) entry;
                        if (findStateIndex(compactPal, palLen, stateId) < 0) {
                            if (palLen >= LcaSectionPackKernel.MAX_PALETTE_SIZE) {
                                return null;
                            }
                            compactPal[palLen++] = stateId;
                        }
                    }
                }
            }
            if (palLen < 2) {
                return null;
            }
            final int[] exactPal = Arrays.copyOf(compactPal, palLen);
            final OffHeapBackingOrdinalSource source = new OffHeapBackingOrdinalSource(
                slot,
                epochPin,
                exactPal,
                baseToCompact
            );
            handedOff = true;
            return LcaSectionPackKernel.SectionInput.fromOffHeapSource(source, exactPal);
        } finally {
            if (!handedOff) {
                if (slot != null) {
                    try {
                        slot.release();
                    } catch (final Throwable t) {
                        LOGGER.warn("[GoldLeaf-AutosavePack S-002] Failed to release off-heap slot on abort", t);
                    }
                }
                try {
                    QsbrReclaimer.releaseAsyncLease(epochPin);
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-AutosavePack S-002] Failed to release QSBR epoch pin on abort", t);
                }
            }
        }
    }

    private static int findStateIndex(final int[] palette, final int palLen, final int stateId) {
        for (int k = 0; k < palLen; k++) {
            if (palette[k] == stateId) {
                return k;
            }
        }
        return -1;
    }

    /**
     * Synchronized read-pin / deferred-release off-heap ordinal stream over a pinned
     * {@code ActiveSlab} slice and frozen 8-byte {@code OffHeapDirtyOverlay} ({@code S-002},
     * {@code goldleaf-ADR-045} ZCR-07). Prevents both double-release and concurrent UAF if
     * {@link #close()} races {@link #writeOrdinals4096To}.
     */
    private static final class OffHeapBackingOrdinalSource implements LcaSectionPackKernel.OffHeapOrdinalSource {
        private final Object leaseLock = new Object();
        private final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot;
        private final QsbrReclaimer.EpochPinCounter epochPin;
        private final int[] compactPalette;
        private final byte[] baseToCompact;
        private int activeReaders;
        private boolean closeRequested;
        private boolean resourcesReleased;

        OffHeapBackingOrdinalSource(
            final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot,
            final QsbrReclaimer.EpochPinCounter epochPin,
            final int[] compactPalette,
            final byte[] baseToCompact
        ) {
            this.slot = slot;
            this.epochPin = epochPin;
            this.compactPalette = compactPalette;
            this.baseToCompact = baseToCompact;
        }

        private void acquireReadPin() {
            synchronized (this.leaseLock) {
                if (this.closeRequested || this.resourcesReleased) {
                    throw new IllegalStateException("OffHeapBackingOrdinalSource already closed");
                }
                this.activeReaders++;
            }
        }

        private void releaseReadPin() {
            final boolean doRelease;
            synchronized (this.leaseLock) {
                this.activeReaders--;
                doRelease = this.closeRequested && !this.resourcesReleased && this.activeReaders == 0;
                if (doRelease) {
                    this.resourcesReleased = true;
                }
            }
            if (doRelease) {
                releasePinsNow();
            }
        }

        @Override
        public void close() {
            final boolean doRelease;
            synchronized (this.leaseLock) {
                this.closeRequested = true;
                doRelease = !this.resourcesReleased && this.activeReaders == 0;
                if (doRelease) {
                    this.resourcesReleased = true;
                }
            }
            if (doRelease) {
                releasePinsNow();
            }
        }

        private void releasePinsNow() {
            try {
                this.slot.release();
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AutosavePack S-002] Failed to release off-heap ActiveSlab slot", t);
            }
            try {
                QsbrReclaimer.releaseAsyncLease(this.epochPin);
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-AutosavePack S-002] Failed to release QSBR EpochPinCounter", t);
            }
        }

        @Override
        public void writeOrdinals4096To(final MemorySegment dst, final long dstByteOffset) {
            acquireReadPin();
            try {
                writeBaseOrdinalsToSegment(this.slot, this.baseToCompact, dst, dstByteOffset);
                applyDirtyOverlayToSegment(this.slot, this.compactPalette, dst, dstByteOffset);
            } finally {
                releaseReadPin();
            }
        }

        @Override
        public void writeRuntimeVoxels4096To(final int[] dstRuntimeVoxels4096, final int[] paletteRuntimeIds) {
            acquireReadPin();
            try {
                final int palLen = paletteRuntimeIds.length;
                final byte[] tmp = CPU_FALLBACK_ORDINAL_SCRATCH.get();
                final MemorySegment seg = MemorySegment.ofArray(tmp);
                writeBaseOrdinalsToSegment(this.slot, this.baseToCompact, seg, 0L);
                applyDirtyOverlayToSegment(this.slot, this.compactPalette, seg, 0L);
                for (int i = 0; i < LcaSectionPackKernel.SECTION_VOXELS; i++) {
                    final int o = Byte.toUnsignedInt(tmp[i]);
                    dstRuntimeVoxels4096[i] = paletteRuntimeIds[o < palLen ? o : 0];
                }
            } finally {
                releaseReadPin();
            }
        }
    }

    private static void writeBaseOrdinalsToSegment(
        final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot,
        final byte[] baseToCompact,
        final MemorySegment dst,
        final long dstOff
    ) {
        final MemorySegment payload = MemorySegment.ofAddress(slot.payloadAddr).reinterpret(slot.payloadLen);
        final int mode = slot.blockMode & 3;
        final int basePalLen = baseToCompact.length;
        if (mode == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK) {
            final int bits = slot.flatBits;
            final int payLen = slot.payloadLen;
            if (bits == 4) {
                for (int i = 0; i < 2048; i++) {
                    final int b = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, i));
                    final int o0 = b & 0x0F;
                    final int o1 = b >>> 4;
                    dst.set(ValueLayout.JAVA_BYTE, dstOff + (i << 1), o0 < basePalLen ? baseToCompact[o0] : baseToCompact[0]);
                    dst.set(ValueLayout.JAVA_BYTE, dstOff + (i << 1) + 1L, o1 < basePalLen ? baseToCompact[o1] : baseToCompact[0]);
                }
                return;
            }
            if (bits == 2) {
                for (int i = 0; i < 1024; i++) {
                    final int b = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, i));
                    final long base = dstOff + ((long) i << 2);
                    for (int k = 0; k < 4; k++) {
                        final int o = (b >>> (k << 1)) & 3;
                        dst.set(ValueLayout.JAVA_BYTE, base + k, o < basePalLen ? baseToCompact[o] : baseToCompact[0]);
                    }
                }
                return;
            }
            if (bits == 1) {
                for (int i = 0; i < 512; i++) {
                    final int b = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, i));
                    final long base = dstOff + ((long) i << 3);
                    for (int k = 0; k < 8; k++) {
                        final int o = (b >>> k) & 1;
                        dst.set(ValueLayout.JAVA_BYTE, base + k, o < basePalLen ? baseToCompact[o] : baseToCompact[0]);
                    }
                }
                return;
            }
            if (bits == 8) {
                for (int i = 0; i < LcaSectionPackKernel.SECTION_VOXELS; i++) {
                    final int o = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, i));
                    dst.set(ValueLayout.JAVA_BYTE, dstOff + i, o < basePalLen ? baseToCompact[o] : baseToCompact[0]);
                }
                return;
            }
            final int mask = (1 << bits) - 1;
            for (int idx = 0; idx < LcaSectionPackKernel.SECTION_VOXELS; idx++) {
                final int bitPos = idx * bits;
                final int byteIdx = bitPos >>> 3;
                final int bitOff = bitPos & 7;
                int word = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, byteIdx));
                if (byteIdx + 1 < payLen) {
                    word |= Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, byteIdx + 1)) << 8;
                }
                if (byteIdx + 2 < payLen) {
                    word |= Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, byteIdx + 2)) << 16;
                }
                final int o = (word >>> bitOff) & mask;
                dst.set(ValueLayout.JAVA_BYTE, dstOff + idx, o < basePalLen ? baseToCompact[o] : baseToCompact[0]);
            }
            return;
        }

        // BLOCK_MODE_DELTA_ROARING / BLOCK_MODE_DELTA_ROARING_FULL_MASK
        dst.asSlice(dstOff, LcaSectionPackKernel.SECTION_VOXELS).fill(baseToCompact[0]);
        final int cId = slot.curveId & 3;
        final int[] curveToYzx = CURVE_TO_YZX[cId];
        final int[] chunkBase = fillChunkBase(cId, slot.octreeMask64);
        final int chunkShift = (cId == GoldLeafOffHeapBlockSectionBacking.CURVE_H3) ? 6 : 10;
        final int chunkMask = (1 << chunkShift) - 1;
        final short[] offsets = slot.containerOffsets;
        final int limit = slot.payloadLen;
        for (int i = 0; i < offsets.length; i++) {
            final int baseOrd = i + 1;
            final byte mappedOrd = baseOrd < basePalLen ? baseToCompact[baseOrd] : baseToCompact[0];
            emitContainerToSegment(
                payload,
                offsets[i] & 0x7FFF,
                limit,
                curveToYzx,
                chunkBase,
                chunkShift,
                chunkMask,
                dst,
                dstOff,
                mappedOrd
            );
        }
    }

    private static void applyDirtyOverlayToSegment(
        final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot,
        final int[] compactPalette,
        final MemorySegment dst,
        final long dstOff
    ) {
        if (slot.dirtyEntriesAddr == 0L || slot.dirtySlotCap <= 0) {
            return;
        }
        final int cap = slot.dirtySlotCap;
        final int palLen = compactPalette.length;
        final MemorySegment dirtySeg = MemorySegment.ofAddress(slot.dirtyEntriesAddr).reinterpret((long) cap << 3);
        for (int i = 0; i < cap; i++) {
            final long entry = (long) SEG_LONG_LE_VH.getAcquire(dirtySeg, (long) i << 3);
            final int pos12 = (int) (entry >>> GoldLeafOffHeapBlockSectionBacking.DIRTY64_POS_SHIFT) - 1;
            if (pos12 >= 0 && pos12 < LcaSectionPackKernel.SECTION_VOXELS) {
                final int idx = findStateIndex(compactPalette, palLen, (int) entry);
                if (idx >= 0) {
                    dst.set(ValueLayout.JAVA_BYTE, dstOff + pos12, (byte) idx);
                }
            }
        }
    }

    private static int @Nullable [] fillChunkBase(final int curveId, final long octreeMask64) {
        if (octreeMask64 == -1L || octreeMask64 == 0L) {
            return null;
        }
        if (curveId == GoldLeafOffHeapBlockSectionBacking.CURVE_H3) {
            final int[] base = new int[Long.bitCount(octreeMask64)];
            long m = octreeMask64;
            int idx = 0;
            while (m != 0L) {
                base[idx++] = Long.numberOfTrailingZeros(m) << 6;
                m &= (m - 1L);
            }
            return base;
        }
        if (curveId == GoldLeafOffHeapBlockSectionBacking.CURVE_YZX
            || curveId == GoldLeafOffHeapBlockSectionBacking.CURVE_Y_H2) {
            final int[] base = new int[4];
            int sCount = 0;
            for (int octY = 0; octY < 4; octY++) {
                if (((octreeMask64 >>> (octY << 4)) & 0xFFFFL) != 0L) {
                    base[sCount++] = octY << 10;
                }
            }
            if (sCount < 4) {
                return base;
            }
        }
        return null;
    }

    private static void emitContainerToSegment(
        final MemorySegment payload,
        int pos,
        final int limit,
        final int[] curveToYzx,
        final int @Nullable [] chunkBase,
        final int chunkShift,
        final int chunkMask,
        final MemorySegment dst,
        final long dstOff,
        final byte ord
    ) {
        final int word16 = (Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos)) << 8)
            | Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos + 1));
        pos += 2;
        final int tag = (word16 >>> 14) & 3;
        final int countOrIdx = word16 & 0x3FFF;
        if (tag == GoldLeafOffHeapBlockSectionBacking.TAG_SINGLETON) {
            final int subTag = (countOrIdx >>> 12) & 3;
            final int idx12 = countOrIdx & 0x0FFF;
            if (subTag == 0) {
                final int h = chunkBase != null ? (chunkBase[idx12 >>> chunkShift] | (idx12 & chunkMask)) : idx12;
                dst.set(ValueLayout.JAVA_BYTE, dstOff + curveToYzx[h], ord);
            } else if (subTag == 1 || subTag == 2) {
                final int runLen = (subTag == 1)
                    ? (Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos)) + 2)
                    : (((Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos)) << 8)
                        | Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos + 1))) + 2);
                emitRunToSegment(idx12, idx12 + runLen, curveToYzx, chunkBase, chunkShift, chunkMask, dst, dstOff, ord);
            } else {
                final int lens = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos++));
                final int runLen0 = (lens >>> 4) + 1;
                final int runLen1 = (lens & 0x0F) + 1;
                int adjGap = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos++));
                if (adjGap >= 240) {
                    adjGap = ((adjGap & 0x0F) << 8) | Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos));
                }
                final int end0 = idx12 + runLen0;
                emitRunToSegment(idx12, end0, curveToYzx, chunkBase, chunkShift, chunkMask, dst, dstOff, ord);
                final int start1 = end0 + 1 + adjGap;
                emitRunToSegment(start1, start1 + runLen1, curveToYzx, chunkBase, chunkShift, chunkMask, dst, dstOff, ord);
            }
            return;
        }
        if (tag == GoldLeafOffHeapBlockSectionBacking.TAG_BITMAP) {
            if (countOrIdx == 512 || (countOrIdx & 0x1000) != 0) {
                final int byteLen = (countOrIdx == 512) ? 512 : (countOrIdx & 0x0FFF);
                final int wordCount = byteLen >>> 3;
                for (int w = 0; w < wordCount; w++) {
                    long bits64 = readLongBeSeg(payload, pos);
                    pos += 8;
                    if (bits64 == 0L) {
                        continue;
                    }
                    final int baseC = w << 6;
                    final int baseH = chunkBase != null ? (chunkBase[baseC >>> chunkShift] | (baseC & chunkMask)) : baseC;
                    while (bits64 != 0L) {
                        final int bit = Long.numberOfTrailingZeros(bits64);
                        bits64 &= (bits64 - 1L);
                        dst.set(ValueLayout.JAVA_BYTE, dstOff + curveToYzx[baseH + bit], ord);
                    }
                }
            } else {
                long wordMask64 = readLongBeSeg(payload, pos);
                pos += 8;
                while (wordMask64 != 0L) {
                    final int w = Long.numberOfTrailingZeros(wordMask64);
                    wordMask64 &= (wordMask64 - 1L);
                    long bits64 = readLongBeSeg(payload, pos);
                    pos += 8;
                    final int baseC = w << 6;
                    final int baseH = chunkBase != null ? (chunkBase[baseC >>> chunkShift] | (baseC & chunkMask)) : baseC;
                    while (bits64 != 0L) {
                        final int bit = Long.numberOfTrailingZeros(bits64);
                        bits64 &= (bits64 - 1L);
                        dst.set(ValueLayout.JAVA_BYTE, dstOff + curveToYzx[baseH + bit], ord);
                    }
                }
            }
            return;
        }
        if (tag == GoldLeafOffHeapBlockSectionBacking.TAG_DELTA_ARRAY) {
            int cursor = 0;
            for (int r = 0; r < countOrIdx; r++) {
                int adjGap = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos++));
                if (adjGap >= 240) {
                    adjGap = ((adjGap & 0x0F) << 8) | Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos++));
                }
                cursor += (r == 0) ? adjGap : (adjGap + 1);
                final int c = cursor++;
                final int h = chunkBase != null ? (chunkBase[c >>> chunkShift] | (c & chunkMask)) : c;
                dst.set(ValueLayout.JAVA_BYTE, dstOff + curveToYzx[h], ord);
            }
            return;
        }
        final int subMode = (countOrIdx >>> 12) & 3;
        final int runCount = countOrIdx & 0x0FFF;
        final int lBits = 4 - subMode;
        final int gMax = (1 << (4 + subMode)) - 1;
        final int lMax = (1 << lBits) - 1;
        int cursor = 0;
        for (int r = 0; r < runCount; r++) {
            final int tok = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos++));
            int adjGap = (tok >>> lBits) & gMax;
            int lenM1 = tok & lMax;
            if (adjGap == gMax) {
                final int b0 = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos++));
                if (b0 < 240) {
                    adjGap += b0;
                } else {
                    adjGap += ((b0 & 0x0F) << 8) | Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos++));
                }
            }
            if (lenM1 == lMax) {
                int extra = 0;
                int shift = 0;
                while (pos < limit) {
                    final int b = Byte.toUnsignedInt(payload.get(ValueLayout.JAVA_BYTE, pos++));
                    extra |= (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) {
                        break;
                    }
                    shift += 7;
                }
                lenM1 += extra;
            }
            cursor += (r == 0) ? adjGap : (adjGap + 1);
            final int runEnd = cursor + lenM1 + 1;
            emitRunToSegment(cursor, runEnd, curveToYzx, chunkBase, chunkShift, chunkMask, dst, dstOff, ord);
            cursor = runEnd;
        }
    }

    private static void emitRunToSegment(
        final int start,
        final int end,
        final int[] curveToYzx,
        final int @Nullable [] chunkBase,
        final int chunkShift,
        final int chunkMask,
        final MemorySegment dst,
        final long dstOff,
        final byte ord
    ) {
        if (chunkBase == null) {
            if (curveToYzx == CURVE_TO_YZX[GoldLeafOffHeapBlockSectionBacking.CURVE_YZX]) {
                dst.asSlice(dstOff + start, end - start).fill(ord);
                return;
            }
            for (int c = start; c < end; c++) {
                dst.set(ValueLayout.JAVA_BYTE, dstOff + curveToYzx[c], ord);
            }
            return;
        }
        int c = start;
        while (c < end) {
            final int blockBase = chunkBase[c >>> chunkShift];
            final int inBlock = c & chunkMask;
            final int blockEnd = Math.min(end, (c & ~chunkMask) + chunkMask + 1);
            final int count = blockEnd - c;
            final int h = blockBase | inBlock;
            for (int k = 0; k < count; k++) {
                dst.set(ValueLayout.JAVA_BYTE, dstOff + curveToYzx[h + k], ord);
            }
            c = blockEnd;
        }
    }

    private static long readLongBeSeg(final MemorySegment seg, final int pos) {
        return seg.get(ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN), pos);
    }

    private static int xyToHilbert2D16(int x, int z) {
        int d = 0;
        for (int s = 8; s > 0; s >>= 1) {
            final int rx = (x & s) != 0 ? 1 : 0;
            final int rz = (z & s) != 0 ? 1 : 0;
            d += s * s * ((3 * rx) ^ rz);
            if (rz == 0) {
                if (rx == 1) {
                    x = s - 1 - x;
                    z = s - 1 - z;
                }
                final int t = x;
                x = z;
                z = t;
            }
        }
        return d;
    }

    private static int xyzToOctreeHilbert12(final int x, final int y, final int z) {
        final int octX = (x >>> 2) & 3;
        final int octY = (y >>> 2) & 3;
        final int octZ = (z >>> 2) & 3;
        final int octant6 = (octY << 4) | xyToHilbert2D4(octX, octZ);
        final int local6 = ((y & 3) << 4) | xyToHilbert2D4(x & 3, z & 3);
        return (octant6 << 6) | local6;
    }

    private static int xyToHilbert2D4(int x, int z) {
        int d = 0;
        for (int s = 2; s > 0; s >>= 1) {
            final int rx = (x & s) != 0 ? 1 : 0;
            final int rz = (z & s) != 0 ? 1 : 0;
            d += s * s * ((3 * rx) ^ rz);
            if (rz == 0) {
                if (rx == 1) {
                    x = s - 1 - x;
                    z = s - 1 - z;
                }
                final int t = x;
                x = z;
                z = t;
            }
        }
        return d;
    }

    /**
     * Converts a 4,096-voxel runtime state ID array into a {@link LcaSectionPackKernel.SectionInput}
     * if it contains between {@code 2} and {@code 16} distinct runtime block states. Returns
     * {@code null} if uniform or {@code > 16} distinct states (caller handles via uniform/CPU path).
     */
    public static LcaSectionPackKernel.@Nullable SectionInput trySnapshotFromRuntimeVoxels(final int[] runtimeVoxels4096) {
        if (runtimeVoxels4096 == null || runtimeVoxels4096.length < LcaSectionPackKernel.SECTION_VOXELS) {
            return null;
        }
        final int[] palette = new int[LcaSectionPackKernel.MAX_PALETTE_SIZE];
        int palLen = 0;
        final byte[] ordinals = new byte[LcaSectionPackKernel.SECTION_VOXELS];
        for (int i = 0; i < LcaSectionPackKernel.SECTION_VOXELS; i++) {
            final int id = runtimeVoxels4096[i];
            int found = -1;
            for (int k = 0; k < palLen; k++) {
                if (palette[k] == id) {
                    found = k;
                    break;
                }
            }
            if (found < 0) {
                if (palLen >= LcaSectionPackKernel.MAX_PALETTE_SIZE) {
                    return null;
                }
                found = palLen++;
                palette[found] = id;
            }
            ordinals[i] = (byte) found;
        }
        if (palLen < 2) {
            return null;
        }
        final int[] exactPalette = java.util.Arrays.copyOf(palette, palLen);
        return new LcaSectionPackKernel.SectionInput(ordinals, exactPalette);
    }

    private static BatchResult encodeAllCpu(
        final List<LcaSectionPackKernel.SectionInput> sections,
        final GoldLeafWorkloadArbiter.SpillReason reason
    ) {
        final List<LcaSectionPackKernel.DecodedSection> out = new ArrayList<>(sections.size());
        for (final LcaSectionPackKernel.SectionInput sec : sections) {
            out.add(encodeSingleCpu(sec));
        }
        if (!sections.isEmpty()) {
            TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(sections.size());
        }
        return new BatchResult(List.copyOf(out), 0, sections.size(), 0, reason);
    }

    private static LcaSectionPackKernel.DecodedSection encodeSingleCpu(final LcaSectionPackKernel.SectionInput sec) {
        final CpuSlabScratch ws = acquireCpuSlabScratch();
        try {
            sec.writeRuntimeVoxels4096To(ws.runtimeVoxels);
            final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(ws.runtimeVoxels, ws.encodeScratch);
            if (encoded == null) {
                return new LcaSectionPackKernel.DecodedSection(LcaSectionPackKernel.OUT_MODE_UNIFORM, null, ws.runtimeVoxels[0]);
            }
            return new LcaSectionPackKernel.DecodedSection(LcaSectionPackKernel.OUT_MODE_DELTA_ROARING, encoded, -1);
        } finally {
            releaseCpuSlabScratch(ws);
        }
    }

    private static ComputeService.@Nullable ComputeKernelHandle getOrAcquireKernelHandle(
        final GoldLeafComputeServiceImpl computeService
    ) {
        final ComputeService.ComputeKernelHandle existing = CACHED_KERNEL_HANDLE.get();
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        if (!computeService.isEnabled() || !computeService.isGpuInitializedAndAvailable()) {
            return null;
        }
        try {
            final ComputeService.ComputeKernelHandle created = computeService.openBuiltInKernel(
                OWNER_ID,
                LcaSectionPackKernel.KERNEL_ID
            );
            if (CACHED_KERNEL_HANDLE.compareAndSet(existing, created)) {
                return created;
            }
            created.close();
            return CACHED_KERNEL_HANDLE.get();
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Arbiter S-004] Failed to acquire autosave `.lca` pack kernel handle; using CPU fallback", ex);
            return null;
        }
    }
}
