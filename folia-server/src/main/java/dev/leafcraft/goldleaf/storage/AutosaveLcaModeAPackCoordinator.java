package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.compute.GoldLeafComputeServiceImpl;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaModeAPackKernel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.LcaModeABlockSection;
import io.papermc.paper.compute.ComputeService;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code P2_STEADY_STATE_IO_NET} batch coordinator for autosave {@code .lca} Mode A section
 * packing ({@code goldleaf-ADR-027} §3.1).
 *
 * <p>Slices eligible dirty {@code 2..16}-state section snapshots into bounded micro-batches
 * ({@code <= 64} sections per GPU dispatch to stay within {@code compute.arbiter.p2-max-dispatch-ms}),
 * acquires a single {@link GoldLeafWorkloadArbiter.PriorityLane#P2_STEADY_STATE_IO_NET} lease per
 * micro-batch, dispatches {@link LcaModeAPackKernel} via
 * {@link GoldLeafComputeServiceImpl#dispatchPreAdmittedSync}, validates every GPU payload through
 * {@link LcaModeABlockSection#fromPreEncodedDeltaRoaring}, and spills seamlessly to CPU
 * {@link LcaModeABlockSection#encodeFromRuntimeVoxels} on sub-threshold batches, preemption,
 * flat-preferred overflow, or OpenCL faults ({@code S-002}, {@code S-004}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-005, goldleaf-ADR-004, goldleaf-ADR-017
 * @trace S-002, S-004, S-005
 */
@NullMarked
public final class AutosaveLcaModeAPackCoordinator {

    private static final Logger LOGGER = LoggerFactory.getLogger(AutosaveLcaModeAPackCoordinator.class);
    private static final String OWNER_ID = "goldleaf:autosave_lca_pack";

    private static final AtomicReference<ComputeService.@Nullable ComputeKernelHandle> CACHED_KERNEL_HANDLE =
        new AtomicReference<>();
    private static final AtomicLong TOTAL_GPU_PACKED_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_CPU_FALLBACK_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_MICRO_BATCHES = new AtomicLong();
    private static final AtomicLong TOTAL_DIRECT_SLAB_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_COALESCED_DISK_FLUSHES = new AtomicLong();

    public static final int DISK_COALESCE_MAX_SECTIONS = LcaModeAPackKernel.MAX_SECTIONS_PER_MICRO_BATCH;
    public static final long DISK_COALESCE_DEADLINE_MS = 2L;

    private record PendingDiskSave(
        List<LcaModeAPackKernel.SectionInput> inputs,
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
     * Zero-heap-copy handle to a validated Mode A section packed directly into an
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
                LcaModeAPackKernel.OUT_MODE_UNIFORM, uniformStateId, false, false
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
            return this.outMode == LcaModeAPackKernel.OUT_MODE_UNIFORM;
        }

        public boolean hasOffHeapSlice() {
            return this.slab != null && this.slabBuf != null && this.payloadLength > 0;
        }

        /**
         * Returns a zero-copy {@link LcaModeABlockSection.DirectModeASectionRef} for vectored
         * {@code FileChannel.write(ByteBuffer[])} gather-writes ({@code goldleaf-ADR-030},
         * {@code goldleaf-ADR-031} §2.1).
         */
        public LcaModeABlockSection.@Nullable DirectModeASectionRef toDirectModeASectionRef() {
            if (!hasOffHeapSlice()) {
                return null;
            }
            return new LcaModeABlockSection.DirectModeASectionRef(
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
         * Activates a live zero-copy {@link GoldLeafOffHeapModeABlockSectionBacking} directly over
         * this slab slice (retaining a {@link java.lang.ref.Cleaner}-managed SMR lease on
         * {@link #slab()}).
         */
        // Defensive null guard for unmapped Block.stateById runtime IDs.
        @SuppressWarnings("java:S2583")
        public @Nullable GoldLeafOffHeapModeABlockSectionBacking tryActivateOffHeap(final @Nullable String worldId) {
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
            if ((this.blockMode & 3) == GoldLeafOffHeapModeABlockSectionBacking.BLOCK_MODE_FLAT_BITPACK) {
                return GoldLeafOffHeapModeABlockSectionBacking.tryActivateFlatBitpackFromOffHeap(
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
            return GoldLeafOffHeapModeABlockSectionBacking.tryActivateFromOffHeap(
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
        List<LcaModeAPackKernel.DecodedSection> sections,
        int gpuPackedCount,
        int cpuFallbackCount,
        int microBatchDispatches,
        GoldLeafWorkloadArbiter.SpillReason lastSpillReason
    ) {
        public boolean usedGpu() {
            return this.gpuPackedCount > 0;
        }
    }

    private AutosaveLcaModeAPackCoordinator() {
    }

    /**
     * Returns {@code true} when batched GPU {@code .lca} Mode A autosave/compaction packing is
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
    public static BatchResult packBatch(final List<LcaModeAPackKernel.SectionInput> sections) {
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
        final List<LcaModeAPackKernel.SectionInput> sections,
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

        final List<LcaModeAPackKernel.DecodedSection> results = new ArrayList<>(total);
        int gpuPacked = 0;
        int cpuFallback = 0;
        int microDispatches = 0;
        GoldLeafWorkloadArbiter.SpillReason lastSpill = GoldLeafWorkloadArbiter.SpillReason.NONE;

        for (int offset = 0; offset < total; offset += LcaModeAPackKernel.MAX_SECTIONS_PER_MICRO_BATCH) {
            final int end = Math.min(total, offset + LcaModeAPackKernel.MAX_SECTIONS_PER_MICRO_BATCH);
            final List<LcaModeAPackKernel.SectionInput> slice = sections.subList(offset, end);
            final int sliceSize = slice.size();
            final long estVram = (long) sliceSize * LcaModeAPackKernel.SECTION_VOXELS * 2L;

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
                 LcaModeAPackKernel.PooledPackedBatch pooled = LcaModeAPackKernel.packBatchPooled(slice)) {
                final LcaModeAPackKernel.PackedBatch packed = pooled.batch();
                final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(
                    kernelHandle,
                    packed.toDispatchRequest()
                );
                microDispatches++;
                final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
                for (int i = 0; i < sliceSize; i++) {
                    final LcaModeAPackKernel.SectionInput sec = slice.get(i);
                    final LcaModeAPackKernel.DecodedSection decoded = LcaModeAPackKernel.decodeSection(
                        packed.outputBuffer(),
                        i,
                        sec.paletteRuntimeIds()
                    );
                    if (decoded.outMode() == LcaModeAPackKernel.OUT_MODE_DELTA_ROARING
                        || decoded.outMode() == LcaModeAPackKernel.OUT_MODE_UNIFORM) {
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
                    "[GoldLeaf-Arbiter S-004] Autosave LCA Mode A GPU pack failed for micro-batch ({} sections); falling back to CPU",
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
     * slices according to {@code sink} with zero Java heap {@code LcaModeABlockSection} staging
     * copies on the GPU path ({@code goldleaf-ADR-031} §2.1).
     */
    public static SlabBatchResult packBatchToSlab(
        final List<LcaModeAPackKernel.SectionInput> sections,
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
        final List<LcaModeAPackKernel.SectionInput> sections,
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
        final boolean gpuHost = computeService != null && computeService.isGpuInitializedAndAvailable();
        final int deviceIndex = gpuHost ? 0 : -1;
        final int requiredBytes = Math.max(65536, total * LcaModeAPackKernel.SECTION_VOXELS);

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

        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(deviceIndex, requiredBytes);
        try {
            if (!canTryGpu) {
                lastSpill = GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED;
                for (final LcaModeAPackKernel.SectionInput sec : sections) {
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
                for (final LcaModeAPackKernel.SectionInput sec : sections) {
                    results.add(encodeSingleCpuToSlab(sec, slab, needGatherPin, needAttachPin));
                    cpuFallback++;
                }
            } else {
                for (int offset = 0; offset < total; offset += LcaModeAPackKernel.MAX_SECTIONS_PER_MICRO_BATCH) {
                    final int end = Math.min(total, offset + LcaModeAPackKernel.MAX_SECTIONS_PER_MICRO_BATCH);
                    final List<LcaModeAPackKernel.SectionInput> slice = sections.subList(offset, end);
                    final int sliceSize = slice.size();
                    final long estVram = (long) sliceSize * LcaModeAPackKernel.SECTION_VOXELS * 2L;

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
                         LcaModeAPackKernel.PooledPackedBatch pooled = LcaModeAPackKernel.packBatchPooled(slice)) {
                        final LcaModeAPackKernel.PackedBatch packed = pooled.batch();
                        final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(
                            kernelHandle,
                            packed.toDispatchRequest()
                        );
                        microDispatches++;
                        final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
                        for (int i = 0; i < sliceSize; i++) {
                            final LcaModeAPackKernel.SectionInput sec = slice.get(i);
                            final LcaModeAPackKernel.DirectSlotHeader hdr = LcaModeAPackKernel.readSlotHeader(
                                packed.outputBuffer(),
                                i,
                                sec.paletteRuntimeIds()
                            );
                            if (hdr.outMode() == LcaModeAPackKernel.OUT_MODE_UNIFORM) {
                                results.add(SlabSliceHandle.uniform(hdr.uniformStateId()));
                                if (executedOnGpu) {
                                    gpuPacked++;
                                } else {
                                    cpuFallback++;
                                }
                            } else if (hdr.outMode() == LcaModeAPackKernel.OUT_MODE_DELTA_ROARING) {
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
                            "[GoldLeaf-Arbiter S-004] Direct ActiveSlab LCA Mode A GPU pack failed for micro-batch ({} sections); falling back to CPU",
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
        final List<LcaModeAPackKernel.SectionInput> sections,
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
                        AutosaveLcaModeAPackCoordinator::flushCoalescedDiskSaves,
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
            final List<LcaModeAPackKernel.SectionInput> combined = new ArrayList<>();
            for (final PendingDiskSave item : group) {
                combined.addAll(item.inputs());
            }
            try {
                final SlabBatchResult batch = packBatchToSlab(combined, sink);
                TOTAL_COALESCED_DISK_FLUSHES.incrementAndGet();
                final List<SlabSliceHandle> allSlices = batch.slices();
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
        final LcaModeAPackKernel.DirectSlotHeader hdr,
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
            LcaModeAPackKernel.OUT_MODE_DELTA_ROARING,
            -1,
            gatherPinned,
            attachPinned
        );
    }

    private static SlabSliceHandle encodeSingleCpuToSlab(
        final LcaModeAPackKernel.SectionInput sec,
        final GoldLeafActivePinnedArena.ActiveSlab slab,
        final boolean needGatherPin,
        final boolean needAttachPin
    ) {
        final int[] runtimeVoxels = new int[LcaModeAPackKernel.SECTION_VOXELS];
        final byte[] ords = sec.localOrdinals4096();
        final int[] pal = sec.paletteRuntimeIds();
        final int palLen = pal.length;
        for (int i = 0; i < LcaModeAPackKernel.SECTION_VOXELS; i++) {
            final int o = Byte.toUnsignedInt(ords[i]);
            runtimeVoxels[i] = pal[o < palLen ? o : 0];
        }
        final LcaModeABlockSection encoded = LcaModeABlockSection.encodeFromRuntimeVoxels(runtimeVoxels);
        if (encoded == null) {
            return SlabSliceHandle.uniform(runtimeVoxels[0]);
        }
        final int payLen = encoded.payloadByteLength();
        final byte[] wireFrame = encoded.toWireSectionFrameBytes();
        final int payOff = wireFrame.length - payLen;
        final int off = slab.commitBytes(payLen);
        final ByteBuffer slabBuf = slab.buffer();
        slabBuf.put(off, wireFrame, payOff, payLen);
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
            encoded.curveId(),
            encoded.blockMode(),
            encoded.flatBits(),
            encoded.octreeMask64(),
            encoded.paletteRuntimeIds(),
            LcaModeAPackKernel.OUT_MODE_DELTA_ROARING,
            -1,
            gatherPinned,
            attachPinned
        );
    }

    /**
     * Converts a 4,096-voxel runtime state ID array into a {@link LcaModeAPackKernel.SectionInput}
     * if it contains between {@code 2} and {@code 16} distinct runtime block states. Returns
     * {@code null} if uniform or {@code > 16} distinct states (caller handles via uniform/CPU path).
     */
    public static LcaModeAPackKernel.@Nullable SectionInput trySnapshotFromRuntimeVoxels(final int[] runtimeVoxels4096) {
        if (runtimeVoxels4096 == null || runtimeVoxels4096.length < LcaModeAPackKernel.SECTION_VOXELS) {
            return null;
        }
        final int[] palette = new int[LcaModeAPackKernel.MAX_PALETTE_SIZE];
        int palLen = 0;
        final byte[] ordinals = new byte[LcaModeAPackKernel.SECTION_VOXELS];
        for (int i = 0; i < LcaModeAPackKernel.SECTION_VOXELS; i++) {
            final int id = runtimeVoxels4096[i];
            int found = -1;
            for (int k = 0; k < palLen; k++) {
                if (palette[k] == id) {
                    found = k;
                    break;
                }
            }
            if (found < 0) {
                if (palLen >= LcaModeAPackKernel.MAX_PALETTE_SIZE) {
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
        return new LcaModeAPackKernel.SectionInput(ordinals, exactPalette);
    }

    private static BatchResult encodeAllCpu(
        final List<LcaModeAPackKernel.SectionInput> sections,
        final GoldLeafWorkloadArbiter.SpillReason reason
    ) {
        final List<LcaModeAPackKernel.DecodedSection> out = new ArrayList<>(sections.size());
        for (final LcaModeAPackKernel.SectionInput sec : sections) {
            out.add(encodeSingleCpu(sec));
        }
        if (!sections.isEmpty()) {
            TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(sections.size());
        }
        return new BatchResult(List.copyOf(out), 0, sections.size(), 0, reason);
    }

    private static LcaModeAPackKernel.DecodedSection encodeSingleCpu(final LcaModeAPackKernel.SectionInput sec) {
        final int[] runtimeVoxels = new int[LcaModeAPackKernel.SECTION_VOXELS];
        final byte[] ords = sec.localOrdinals4096();
        final int[] pal = sec.paletteRuntimeIds();
        final int palLen = pal.length;
        for (int i = 0; i < LcaModeAPackKernel.SECTION_VOXELS; i++) {
            final int o = Byte.toUnsignedInt(ords[i]);
            runtimeVoxels[i] = pal[o < palLen ? o : 0];
        }
        final LcaModeABlockSection encoded = LcaModeABlockSection.encodeFromRuntimeVoxels(runtimeVoxels);
        if (encoded == null) {
            return new LcaModeAPackKernel.DecodedSection(LcaModeAPackKernel.OUT_MODE_UNIFORM, null, runtimeVoxels[0]);
        }
        return new LcaModeAPackKernel.DecodedSection(LcaModeAPackKernel.OUT_MODE_DELTA_ROARING, encoded, -1);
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
                LcaModeAPackKernel.KERNEL_ID
            );
            if (CACHED_KERNEL_HANDLE.compareAndSet(existing, created)) {
                return created;
            }
            created.close();
            return CACHED_KERNEL_HANDLE.get();
        } catch (final RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Arbiter S-004] Failed to acquire autosave LCA Mode A pack kernel handle; using CPU fallback", ex);
            return null;
        }
    }
}
