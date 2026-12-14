package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import io.papermc.paper.compute.ComputeService;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Crowded-hub OpenCL 1.2 entity-tracker broad-phase pair-bitset kernel & coordinator
 * ({@code goldleaf:tracker_broadphase_pairs}, {@code goldleaf-ADR-027} §3.5).
 *
 * <p>Evaluates {@code entityCount * playerCount} visibility pairs off-tick using coalesced
 * zero-FP64 {@code float4} positions and broadcast ranges, emitting a compact 1-bit-per-pair
 * visibility bitset (zero GPU atomics: 1 work-item computes 32 players per word). Only
 * enter/leave deltas are applied back on the owning Folia region thread ({@code F-001}).
 * Enforces {@link GoldLeafWorkloadArbiter} {@code P3_PACED_ECOSYSTEM} admission,
 * {@code >= 10,000} pair threshold, {@code P0} burst preemption, deterministic off-heap buffer
 * release ({@code S-002}), and fail-open CPU fallback ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-009, goldleaf-ADR-049
 * @trace F-001, S-001, S-002, S-004, S-005, TICKLESS-06
 */
@NullMarked
public final class GpuTrackerBroadPhaseCoordinator {

    public static final String KERNEL_ID = "goldleaf:tracker_broadphase_pairs";
    public static final String KERNEL_NAME = "tracker_broadphase_pairs";
    public static final String OWNER_ID = "goldleaf:tracker_broadphase";
    public static final int DEFAULT_MIN_PAIRS = 10_000;
    public static final int FLOAT4_BYTES = 16;
    public static final int DEFAULT_MAX_INPUT_BYTES = 4 * 1024 * 1024;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 4 * 1024 * 1024;
    public static final int DEFAULT_MAX_GLOBAL_WORK_ITEMS = 1_048_576;

    private static final Logger LOGGER = LoggerFactory.getLogger(GpuTrackerBroadPhaseCoordinator.class);

    private static final NativeOffHeapAllocator.SegmentPool DIRECT_BUF_POOL = new NativeOffHeapAllocator.SegmentPool(
        4096L,
        DEFAULT_MAX_INPUT_BYTES,
        8,
        32L * 1024L * 1024L,
        64L
    );

    private static final AtomicReference<ComputeService.@Nullable ComputeKernelHandle> CACHED_HANDLE =
        new AtomicReference<>();
    private static final AtomicLong TOTAL_GPU_PAIRS = new AtomicLong();
    private static final AtomicLong TOTAL_CPU_FALLBACK_PAIRS = new AtomicLong();
    private static final AtomicLong TOTAL_RING_WAVE_LEASES = new AtomicLong();

    public record VisibilityOutcome(
        int[] visibilityWords,
        int wordsPerEntity,
        boolean executedOnGpu,
        GoldLeafWorkloadArbiter.SpillReason spillReason
    ) {
        public boolean isVisible(final int entityIdx, final int playerIdx) {
            final int word = this.visibilityWords[entityIdx * this.wordsPerEntity + (playerIdx >>> 5)];
            return ((word >>> (playerIdx & 31)) & 1) != 0;
        }

        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof VisibilityOutcome other
                && this.wordsPerEntity == other.wordsPerEntity
                && this.executedOnGpu == other.executedOnGpu
                && this.spillReason == other.spillReason
                && java.util.Arrays.equals(this.visibilityWords, other.visibilityWords));
        }

        @Override
        public int hashCode() {
            int result = java.util.Arrays.hashCode(this.visibilityWords);
            result = 31 * result + Integer.hashCode(this.wordsPerEntity);
            result = 31 * result + Boolean.hashCode(this.executedOnGpu);
            result = 31 * result + Objects.hashCode(this.spillReason);
            return result;
        }

        @Override
        public String toString() {
            return "VisibilityOutcome[words=" + (this.visibilityWords != null ? this.visibilityWords.length : -1)
                + ", wordsPerEntity=" + this.wordsPerEntity
                + ", executedOnGpu=" + this.executedOnGpu
                + ", spillReason=" + this.spillReason + "]";
        }
    }

    public record PairDelta(int entityIdx, int playerIdx) {
    }

    public record VisibilityDeltas(List<PairDelta> entered, List<PairDelta> left) {
    }

    /**
     * Zero-FP64 OpenCL 1.2 {@code float4} broad-phase kernel.
     * Each work-item computes 32 consecutive players for one entity with zero atomics.
     */
    public static final String OPENCL_SOURCE = """
        __kernel void tracker_broadphase_pairs(
            __global const uchar* in_buf,
            __global uchar* state_buf,
            __global uchar* out_buf,
            __constant const int* params,
            const int param_count,
            const int global_items
        ) {
            (void)state_buf;
            const int gid = (int)get_global_id(0);
            if (gid >= global_items || param_count < 3) {
                return;
            }
            const int entity_count = params[0];
            const int player_count = params[1];
            const int words_per_entity = params[2];

            const int entity_idx = gid / words_per_entity;
            const int word_idx = gid - (entity_idx * words_per_entity);
            if (entity_idx >= entity_count) {
                return;
            }

            __global const float4* entities = (__global const float4*)in_buf;
            __global const float4* players = (__global const float4*)(in_buf + ((size_t)entity_count * 16u));
            const float4 ent = entities[entity_idx];

            const int p_start = word_idx << 5;
            const int p_end = (p_start + 32 < player_count) ? (p_start + 32) : player_count;
            uint mask = 0u;
            for (int p = p_start; p < p_end; p++) {
                const float4 pl = players[p];
                const float range = (ent.w < pl.w) ? ent.w : pl.w;
                const float dx = fabs(ent.x - pl.x);
                const float dz = fabs(ent.z - pl.z);
                if (dx <= range && dz <= range && (dx * dx + dz * dz) <= (range * range)) {
                    mask |= (1u << (uint)(p - p_start));
                }
            }
            __global uint* out_words = (__global uint*)out_buf;
            out_words[(size_t)entity_idx * (size_t)words_per_entity + (size_t)word_idx] = mask;
        }
        """;

    private GpuTrackerBroadPhaseCoordinator() {
    }

    public static ComputeService.KernelDescriptor builtInDescriptor(final String ownerId) {
        return new ComputeService.KernelDescriptor(
            ownerId,
            KERNEL_ID,
            KERNEL_NAME,
            OPENCL_SOURCE,
            "",
            DEFAULT_MAX_INPUT_BYTES,
            DEFAULT_MAX_OUTPUT_BYTES,
            0,
            DEFAULT_MAX_GLOBAL_WORK_ITEMS,
            GpuTrackerBroadPhaseCoordinator::executeCpu
        );
    }

    /**
     * Evaluates entity-to-player visibility bitsets off-tick.
     *
     * @param entityXyzw packed {@code [x, y, z, broadcastRange]} floats ({@code length == entityCount * 4})
     * @param playerXyzw packed {@code [x, y, z, viewRangeCap]} floats ({@code length == playerCount * 4})
     */
    public static VisibilityOutcome evaluatePairs(
        final float[] entityXyzw,
        final int entityCount,
        final float[] playerXyzw,
        final int playerCount,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
        final int minPairsThreshold,
        final long nowNanos
    ) {
        Objects.requireNonNull(entityXyzw, "entityXyzw");
        Objects.requireNonNull(playerXyzw, "playerXyzw");
        Objects.requireNonNull(arbiter, "arbiter");
        if (entityCount < 0 || playerCount < 0) {
            throw new IllegalArgumentException("Counts must be >= 0");
        }
        if (entityXyzw.length < entityCount * 4 || playerXyzw.length < playerCount * 4) {
            throw new IllegalArgumentException("Packed float4 array shorter than declared count * 4");
        }
        final int wordsPerEntity = (playerCount + 31) >>> 5;
        if (entityCount == 0 || playerCount == 0) {
            return new VisibilityOutcome(new int[0], wordsPerEntity, false, GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD);
        }

        final long totalPairs = (long) entityCount * (long) playerCount;
        final int clampedPairs = totalPairs > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) totalPairs;
        final int inputBytes = (entityCount + playerCount) * FLOAT4_BYTES;
        final int totalWords = Math.multiplyExact(entityCount, wordsPerEntity);
        final int outputBytes = Math.multiplyExact(totalWords, Integer.BYTES);

        if (computeService == null
            || !computeService.isEnabled()
            || !computeService.isGpuAvailable()
            || inputBytes > DEFAULT_MAX_INPUT_BYTES
            || outputBytes > DEFAULT_MAX_OUTPUT_BYTES
            || totalWords > DEFAULT_MAX_GLOBAL_WORK_ITEMS) {
            return executeCpuFallback(
                entityXyzw, entityCount, playerXyzw, playerCount, wordsPerEntity,
                GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED
            );
        }

        final GoldLeafWorkloadArbiter.DispatchAdmission admission = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P3_PACED_ECOSYSTEM,
            (long) inputBytes + (long) outputBytes,
            clampedPairs,
            Math.max(1, minPairsThreshold),
            circuitBreaker,
            nowNanos
        );
        if (!admission.admittedGpu() || admission.lease() == null) {
            return executeCpuFallback(
                entityXyzw, entityCount, playerXyzw, playerCount, wordsPerEntity, admission.spillReason()
            );
        }

        try (GoldLeafWorkloadArbiter.Lease ignoredLease = admission.lease()) {
            final NativeComputeRing.AsyncWaveLease waveLease;
            try {
                waveLease = NativeComputeRing.forCurrentThread().pinAsyncWave();
            } catch (final IllegalStateException ringErr) {
                LOGGER.warn(
                    "[GoldLeaf-GpuTracker S-004] NativeComputeRing unavailable for {}x{} pairs; falling back to CPU",
                    entityCount,
                    playerCount,
                    ringErr
                );
                return executeCpuFallback(
                    entityXyzw, entityCount, playerXyzw, playerCount, wordsPerEntity,
                    GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED
                );
            }
            TOTAL_RING_WAVE_LEASES.incrementAndGet();
            try (NativeComputeRing.AsyncWaveLease ignoredWave = waveLease) {
                final NativeOffHeapAllocator.NativeBlock inBlock = DIRECT_BUF_POOL.acquire(inputBytes);
                final NativeOffHeapAllocator.NativeBlock outBlock;
                try {
                    outBlock = DIRECT_BUF_POOL.acquire(outputBytes);
                } catch (final Throwable allocErr) {
                    DIRECT_BUF_POOL.release(inBlock);
                    throw allocErr;
                }
                try {
                    final ByteBuffer inBuf = inBlock.asByteBufferSlice(inputBytes).order(ByteOrder.LITTLE_ENDIAN);
                    final ByteBuffer outBuf = outBlock.asByteBufferSlice(outputBytes).order(ByteOrder.LITTLE_ENDIAN);
                    inBuf.clear();
                    inBuf.asFloatBuffer().put(entityXyzw, 0, entityCount * 4).put(playerXyzw, 0, playerCount * 4);
                    inBuf.position(inputBytes);
                    inBuf.flip();

                    final int[] params = new int[] { entityCount, playerCount, wordsPerEntity };
                    final ComputeService.ComputeKernelHandle handle = getOrOpenHandle(computeService);
                    final ComputeService.DispatchRequest req = new ComputeService.DispatchRequest(
                        inBuf, inputBytes, outBuf, outputBytes, params, totalWords, 0, true
                    );
                    final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(handle, req);
                    final int[] words = new int[totalWords];
                    outBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(words);
                    final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
                    if (executedOnGpu) {
                        TOTAL_GPU_PAIRS.addAndGet(totalPairs);
                        if (circuitBreaker != null) {
                            circuitBreaker.recordSuccess();
                        }
                        return new VisibilityOutcome(words, wordsPerEntity, true, GoldLeafWorkloadArbiter.SpillReason.NONE);
                    }
                    TOTAL_CPU_FALLBACK_PAIRS.addAndGet(totalPairs);
                    return new VisibilityOutcome(words, wordsPerEntity, false, GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN);
                } catch (final Throwable gpuErr) {
                    LOGGER.warn(
                        "[GoldLeaf-GpuTracker S-004] OpenCL tracker broad-phase failed for {}x{} pairs; falling back to CPU",
                        entityCount,
                        playerCount,
                        gpuErr
                    );
                    if (circuitBreaker != null) {
                        circuitBreaker.recordFailure(
                            gpuErr.getMessage() != null ? gpuErr.getMessage() : "gpu_tracker_err",
                            gpuErr
                        );
                    }
                    return executeCpuFallback(
                        entityXyzw, entityCount, playerXyzw, playerCount, wordsPerEntity,
                        GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN
                    );
                } finally {
                    DIRECT_BUF_POOL.release(outBlock);
                    DIRECT_BUF_POOL.release(inBlock);
                }
            }
        }
    }

    /**
     * Extracts exact enter/leave visibility transitions between {@code prevWords} and
     * {@code nextWords} to apply back on the owning Folia region tick thread ({@code F-001}).
     */
    public static VisibilityDeltas computeVisibilityDeltas(
        final int[] prevWords,
        final int[] nextWords,
        final int entityCount,
        final int playerCount
    ) {
        final int wordsPerEntity = (playerCount + 31) >>> 5;
        final List<PairDelta> entered = new ArrayList<>();
        final List<PairDelta> left = new ArrayList<>();
        for (int e = 0; e < entityCount; e++) {
            final int base = e * wordsPerEntity;
            for (int w = 0; w < wordsPerEntity; w++) {
                final int prev = prevWords[base + w];
                final int next = nextWords[base + w];
                final int diff = prev ^ next;
                if (diff == 0) {
                    continue;
                }
                int addBits = next & ~prev;
                while (addBits != 0) {
                    final int bit = Integer.numberOfTrailingZeros(addBits);
                    final int p = (w << 5) | bit;
                    if (p < playerCount) {
                        entered.add(new PairDelta(e, p));
                    }
                    addBits &= addBits - 1;
                }
                int remBits = prev & ~next;
                while (remBits != 0) {
                    final int bit = Integer.numberOfTrailingZeros(remBits);
                    final int p = (w << 5) | bit;
                    if (p < playerCount) {
                        left.add(new PairDelta(e, p));
                    }
                    remBits &= remBits - 1;
                }
            }
        }
        return new VisibilityDeltas(entered, left);
    }

    public static int[] evaluatePairsCpu(
        final float[] entityXyzw,
        final int entityCount,
        final float[] playerXyzw,
        final int playerCount
    ) {
        final int wordsPerEntity = (playerCount + 31) >>> 5;
        final int[] out = new int[entityCount * wordsPerEntity];
        for (int e = 0; e < entityCount; e++) {
            final int eOff = e << 2;
            final float ex = entityXyzw[eOff];
            final float ez = entityXyzw[eOff + 2];
            final float er = entityXyzw[eOff + 3];
            final int outBase = e * wordsPerEntity;
            for (int w = 0; w < wordsPerEntity; w++) {
                final int pStart = w << 5;
                final int pEnd = Math.min(pStart + 32, playerCount);
                int mask = 0;
                for (int p = pStart; p < pEnd; p++) {
                    final int pOff = p << 2;
                    final float range = Math.min(er, playerXyzw[pOff + 3]);
                    final float dx = Math.abs(ex - playerXyzw[pOff]);
                    final float dz = Math.abs(ez - playerXyzw[pOff + 2]);
                    if (dx <= range && dz <= range && (dx * dx + dz * dz) <= (range * range)) {
                        mask |= (1 << (p - pStart));
                    }
                }
                out[outBase + w] = mask;
            }
        }
        return out;
    }

    private static VisibilityOutcome executeCpuFallback(
        final float[] entityXyzw,
        final int entityCount,
        final float[] playerXyzw,
        final int playerCount,
        final int wordsPerEntity,
        final GoldLeafWorkloadArbiter.SpillReason reason
    ) {
        final int[] words = evaluatePairsCpu(entityXyzw, entityCount, playerXyzw, playerCount);
        TOTAL_CPU_FALLBACK_PAIRS.addAndGet((long) entityCount * (long) playerCount);
        return new VisibilityOutcome(words, wordsPerEntity, false, reason);
    }

    public static void executeCpu(
        final ByteBuffer input,
        final @Nullable ByteBuffer state,
        final ByteBuffer output,
        final int[] params,
        final int globalWork
    ) {
        if (params.length < 3) {
            throw new IllegalArgumentException("Expected 3 params, got " + params.length);
        }
        final int entityCount = params[0];
        final int playerCount = params[1];
        final int wordsPerEntity = params[2];
        final ByteBuffer inLe = input.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer outLe = output.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final int playersBase = entityCount * FLOAT4_BYTES;
        final int maxGid = Math.min(globalWork, entityCount * wordsPerEntity);
        for (int gid = 0; gid < maxGid; gid++) {
            final int e = gid / wordsPerEntity;
            final int w = gid - (e * wordsPerEntity);
            final int eOff = e * FLOAT4_BYTES;
            final float ex = inLe.getFloat(eOff);
            final float ez = inLe.getFloat(eOff + 8);
            final float er = inLe.getFloat(eOff + 12);
            final int pStart = w << 5;
            final int pEnd = Math.min(pStart + 32, playerCount);
            int mask = 0;
            for (int p = pStart; p < pEnd; p++) {
                final int pOff = playersBase + p * FLOAT4_BYTES;
                final float range = Math.min(er, inLe.getFloat(pOff + 12));
                final float dx = Math.abs(ex - inLe.getFloat(pOff));
                final float dz = Math.abs(ez - inLe.getFloat(pOff + 8));
                if (dx <= range && dz <= range && (dx * dx + dz * dz) <= (range * range)) {
                    mask |= (1 << (p - pStart));
                }
            }
            outLe.putInt((e * wordsPerEntity + w) << 2, mask);
        }
    }

    private static ComputeService.ComputeKernelHandle getOrOpenHandle(final GoldLeafComputeServiceImpl service) {
        final ComputeService.ComputeKernelHandle existing = CACHED_HANDLE.get();
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        final ComputeService.ComputeKernelHandle opened = service.openBuiltInKernel(OWNER_ID, KERNEL_ID);
        if (CACHED_HANDLE.compareAndSet(existing, opened)) {
            return opened;
        }
        opened.close();
        final ComputeService.ComputeKernelHandle winner = CACHED_HANDLE.get();
        return winner != null && !winner.isClosed() ? winner : service.openBuiltInKernel(OWNER_ID, KERNEL_ID);
    }

    public static void clearCachedHandleForTest() {
        final ComputeService.ComputeKernelHandle old = CACHED_HANDLE.getAndSet(null);
        if (old != null && !old.isClosed()) {
            old.close();
        }
    }

    public static void shutdownPool() {
        clearCachedHandleForTest();
        DIRECT_BUF_POOL.drainAll();
    }

    public static long totalGpuPairs() {
        return TOTAL_GPU_PAIRS.get();
    }

    public static long totalCpuFallbackPairs() {
        return TOTAL_CPU_FALLBACK_PAIRS.get();
    }

    public static long totalRingWaveLeases() {
        return TOTAL_RING_WAVE_LEASES.get();
    }
}
