package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Persistent 4096-byte page-aligned, 64-byte cacheline-aligned double-buffered DMA slab for
 * exact {@code K1+K2+K3} steady-state entity compute offload ({@code goldleaf-ADR-008},
 * {@code goldleaf-ADR-027}, {@code goldleaf-ADR-028}, {@code goldleaf-ADR-029}).
 *
 * <p>Uses compact 32-byte {@code EntityIn32} / {@code EntityOut32} records (half-cacheline
 * aligned) so tick-start dispatch copies only {@code nEntities * 32} active bytes from
 * {@link RegionEntitySlabState#liveIn()} and transfers only {@code ~64 KB} H2D / {@code ~61 KB}
 * D2H at {@code N = 1,900}, while building the 4096-bucket spatial hash directly in GPU VRAM
 * (zero CPU spatial hashing).</p>
 *
 * @governedBy goldleaf-ADR-008, goldleaf-ADR-027, goldleaf-ADR-028, goldleaf-ADR-029
 * @trace F-001, S-002, S-004, S-005
 */
@NullMarked
public final class EntityComputeSlab implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(EntityComputeSlab.class);

    public static final int ENTITY_IN_STRIDE = 32;
    public static final int PLAYER_IN_STRIDE = 16;
    public static final int ENTITY_OUT_STRIDE = 32;

    public static final int CELL_BUCKETS = 4096;
    public static final int MAX_ARCHETYPES = 64;
    public static final int MAX_BEHAVIORS = 64;
    public static final int MAX_PLAYERS = 128;

    public static final int FLAG_PUSHABLE = 1;
    public static final int FLAG_SIMPLE_PUSHABLE = 2;
    public static final int FLAG_OVERSIZED = 4;
    public static final int FLAG_HAS_BRAIN = 8;
    public static final int FLAG_DESPAWN_ELIGIBLE = 16;

    public static final int MODE_K1 = 1;
    public static final int MODE_K2 = 2;
    public static final int MODE_K3 = 4;
    public static final int MODE_REGION_HAS_OVERSIZED = 8;
    public static final int MODE_K3_FILTER_MOBS = 16;
    public static final int MODE_K5_VOXEL = 32;

    public static final int K5_OUT_FLUID_FREE = 1;
    public static final int K5_OUT_COLLISION_FREE = 2;
    public static final int K5_OUT_SPECIAL_FREE = 4;
    public static final int MAX_CELL_BUCKETS = 32768;

    public static final int STATE_IDLE = 0;
    public static final int STATE_REGION_WRITING = 1;
    public static final int STATE_GPU_IN_FLIGHT = 2;
    public static final int STATE_READY = 3;

    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private record SharedKernels(
        GoldLeafOpenClBridge.CompiledKernel clearCells,
        GoldLeafOpenClBridge.CompiledKernel buildCells,
        GoldLeafOpenClBridge.CompiledKernel evalK1K2K3
    ) {
        boolean isOpen() {
            return !this.clearCells.isClosed() && !this.buildCells.isClosed() && !this.evalK1K2K3.isClosed();
        }
    }

    private static final AtomicReference<@Nullable SharedKernels> SHARED_KERNELS = new AtomicReference<>();
    private static final Object KERNEL_COMPILE_LOCK = new Object();
    private static volatile boolean kernelCompileAttempted = false;
    private static final OpenClFailureCircuitBreaker SHARED_CIRCUIT_BREAKER =
        new OpenClFailureCircuitBreaker("GoldLeaf-EntitySlab");

    private static final String KERNEL_CLEAR_NAME = "goldleaf_entity_clear_cells";
    private static final String KERNEL_BUILD_NAME = "goldleaf_entity_build_cells";
    private static final String KERNEL_EVAL_NAME = "goldleaf_entity_k1k2k3";

    private static final String OPENCL_KERNEL_SOURCE = """
        #define GL_CELL_BUCKETS 4096u
        #define GL_MAX_ARCHETYPES 64u
        #define GL_MAX_BEHAVIORS 64u
        #define GL_MAX_PLAYERS 128u
        #define GL_FLAG_PUSHABLE 1u
        #define GL_FLAG_SIMPLE_PUSHABLE 2u
        #define GL_FLAG_OVERSIZED 4u
        #define GL_FLAG_HAS_BRAIN 8u
        #define GL_FLAG_DESPAWN_ELIGIBLE 16u
        #define GL_MODE_K1 1
        #define GL_MODE_K2 2
        #define GL_MODE_K3 4
        #define GL_MODE_REGION_HAS_OVERSIZED 8
        #define GL_MODE_K3_FILTER_MOBS 16

        inline int gl_floor_i32(float v) {
            int iv = (int)v;
            return v < (float)iv ? (iv - 1) : iv;
        }

        __kernel void goldleaf_entity_clear_cells(__global int* cells) {
            const int h = (int)get_global_id(0);
            if (h < 4096) {
                cells[h] = -1;
            }
        }

        __kernel void goldleaf_entity_build_cells(
            __global const uchar* restrict in_buf,
            __global int* cells,
            const int n_entities
        ) {
            const int i = (int)get_global_id(0);
            if (i >= n_entities) {
                return;
            }
            const ulong off = (ulong)i * 32ul;
            const uint f = *(__global const uint*)(in_buf + off + 28ul);
            if ((f & GL_FLAG_PUSHABLE) != 0u && (f & GL_FLAG_OVERSIZED) == 0u) {
                const float px = *(__global const float*)(in_buf + off + 0ul);
                const float pz = *(__global const float*)(in_buf + off + 8ul);
                const int cx = gl_floor_i32(px * 0.25f);
                const int cz = gl_floor_i32(pz * 0.25f);
                const uint h = (((uint)cx * 73856093u) ^ ((uint)cz * 19349663u)) & (GL_CELL_BUCKETS - 1u);
                cells[4096 + i] = atomic_xchg(&cells[h], i);
            } else {
                cells[4096 + i] = -1;
            }
        }

        __kernel void goldleaf_entity_k1k2k3(
            __global const uchar* restrict in_buf,
            __global const int* restrict cells,
            __global uchar* restrict out_buf,
            const int cap,
            const int n_entities,
            const int n_players,
            const int n_archetypes,
            const int mode_flags
        ) {
            const int i = (int)get_global_id(0);
            if (i >= n_entities) {
                return;
            }
            const ulong off = (ulong)i * 32ul;
            const float xi = *(__global const float*)(in_buf + off + 0ul);
            const float yi = *(__global const float*)(in_buf + off + 4ul);
            const float zi = *(__global const float*)(in_buf + off + 8ul);
            const float hwi = *(__global const float*)(in_buf + off + 12ul);
            const float hyi = *(__global const float*)(in_buf + off + 16ul);
            const float hzi = *(__global const float*)(in_buf + off + 20ul);
            const uint f = *(__global const uint*)(in_buf + off + 28ul);

            const ulong off_pl = (((ulong)n_entities * 32ul) + 63ul) & ~63ul;
            int max_collisions = (mode_flags >> 16) & 255;
            if (max_collisions <= 0) {
                max_collisions = 8;
            }

            float pdx = 0.0f;
            float pdz = 0.0f;
            int cram_out = -1;
            int best_p = -1;
            float best_d2 = 3.402823466e+38f;
            ulong active_beh = 0ul;

            if ((mode_flags & GL_MODE_K1) != 0 && n_archetypes > 0 && (f & GL_FLAG_HAS_BRAIN) != 0u) {
                const uint arch = (f >> 8u) & 63u;
                if (arch < (uint)n_archetypes) {
                    const ulong off_k1 = (off_pl + (ulong)GL_MAX_PLAYERS * 16ul + 63ul) & ~63ul;
                    const ulong off_m0 = off_k1;
                    const ulong off_m1 = off_m0 + (ulong)n_entities * 8ul;
                    const ulong off_bc = off_m1 + (ulong)n_entities * 8ul;
                    const ulong off_rp0 = (off_bc + (ulong)n_entities * 8ul + 63ul) & ~63ul;
                    const ulong rules_bytes = (ulong)n_archetypes * (ulong)GL_MAX_BEHAVIORS * 8ul;

                    __global const ulong* mem_p0 = (__global const ulong*)(in_buf + off_m0);
                    __global const ulong* mem_p1 = (__global const ulong*)(in_buf + off_m1);
                    __global const ulong* beh_cand = (__global const ulong*)(in_buf + off_bc);
                    __global const ulong* req_p0 = (__global const ulong*)(in_buf + off_rp0);
                    __global const ulong* req_p1 = (__global const ulong*)(in_buf + off_rp0 + rules_bytes);
                    __global const ulong* req_a0 = (__global const ulong*)(in_buf + off_rp0 + rules_bytes * 2ul);
                    __global const ulong* req_a1 = (__global const ulong*)(in_buf + off_rp0 + rules_bytes * 3ul);

                    ulong cand = beh_cand[i];
                    if (cand != 0ul) {
                        const ulong p0 = mem_p0[i];
                        const ulong p1 = mem_p1[i];
                        const ulong base = (ulong)arch * (ulong)GL_MAX_BEHAVIORS;
                        for (uint b = 0u; b < 64u && cand != 0ul; b++) {
                            const ulong bit = 1ul << b;
                            if ((cand & bit) != 0ul) {
                                cand &= ~bit;
                                const ulong idx = base + (ulong)b;
                                const ulong rp0 = req_p0[idx];
                                const ulong rp1 = req_p1[idx];
                                const ulong ra0 = req_a0[idx];
                                const ulong ra1 = req_a1[idx];
                                if (((p0 & rp0) == rp0) && ((p1 & rp1) == rp1)
                                    && ((p0 & ra0) == 0ul) && ((p1 & ra1) == 0ul)) {
                                    active_beh |= bit;
                                }
                            }
                        }
                    }
                }
            }

            if ((mode_flags & GL_MODE_K2) != 0 && (f & GL_FLAG_SIMPLE_PUSHABLE) != 0u) {
                if (((mode_flags & GL_MODE_REGION_HAS_OVERSIZED) == 0) && ((f & GL_FLAG_OVERSIZED) == 0u)) {
                    int cram = 0;
                    int pushed = 0;
                    int fallback = 0;
                    const int cx = gl_floor_i32(xi * 0.25f);
                    const int cz = gl_floor_i32(zi * 0.25f);
                    uint seen_buckets[9];
                    int seen_count = 0;
                    for (int dz = -1; dz <= 1 && fallback == 0; dz++) {
                        for (int dx = -1; dx <= 1 && fallback == 0; dx++) {
                            const uint h = (((uint)(cx + dx) * 73856093u)
                                ^ ((uint)(cz + dz) * 19349663u)) & (GL_CELL_BUCKETS - 1u);
                            int dup = 0;
                            for (int s = 0; s < seen_count; s++) {
                                if (seen_buckets[s] == h) {
                                    dup = 1;
                                    break;
                                }
                            }
                            if (dup != 0) {
                                continue;
                            }
                            seen_buckets[seen_count++] = h;
                            int j = cells[h];
                            int guard = 0;
                            while (j >= 0 && guard < 256) {
                                if (j != i) {
                                    const ulong joff = (ulong)j * 32ul;
                                    const uint fj = *(__global const uint*)(in_buf + joff + 28ul);
                                    if ((fj & GL_FLAG_PUSHABLE) != 0u) {
                                        const float xj = *(__global const float*)(in_buf + joff + 0ul);
                                        const float yj = *(__global const float*)(in_buf + joff + 4ul);
                                        const float zj = *(__global const float*)(in_buf + joff + 8ul);
                                        const float hwj = *(__global const float*)(in_buf + joff + 12ul);
                                        const float hyj = *(__global const float*)(in_buf + joff + 16ul);
                                        const float hzj = *(__global const float*)(in_buf + joff + 20ul);
                                        if (fabs(xi - xj) < (hwi + hwj)
                                            && fabs(zi - zj) < (hzi + hzj)
                                            && fabs(yi - yj) < (hyi + hyj)) {
                                            if ((fj & GL_FLAG_SIMPLE_PUSHABLE) == 0u) {
                                                fallback = 1;
                                                break;
                                            }
                                            cram++;
                                            if (pushed < max_collisions) {
                                                float xa = xi - xj;
                                                float za = zi - zj;
                                                const float ax = fabs(xa);
                                                const float az = fabs(za);
                                                float dd = ax > az ? ax : az;
                                                if (dd >= 0.01f) {
                                                    dd = sqrt(dd);
                                                    xa /= dd;
                                                    za /= dd;
                                                    float pw = 1.0f / dd;
                                                    if (pw > 1.0f) {
                                                        pw = 1.0f;
                                                    }
                                                    xa *= pw * 0.10f;
                                                    za *= pw * 0.10f;
                                                    pdx += xa;
                                                    pdz += za;
                                                }
                                                pushed++;
                                            }
                                        }
                                    }
                                }
                                j = cells[4096 + j];
                                guard++;
                            }
                            if (j >= 0) {
                                fallback = 1;
                            }
                        }
                    }
                    if (fallback == 0) {
                        cram_out = cram;
                    } else {
                        pdx = 0.0f;
                        pdz = 0.0f;
                        cram_out = -1;
                    }
                }
            }

            if ((mode_flags & GL_MODE_K3) != 0
                && ((mode_flags & GL_MODE_K3_FILTER_MOBS) == 0 || (f & GL_FLAG_DESPAWN_ELIGIBLE) != 0u)) {
                for (int p = 0; p < n_players; p++) {
                    const ulong poff = off_pl + (ulong)p * 16ul;
                    const float dx = xi - *(__global const float*)(in_buf + poff + 0ul);
                    const float dy = yi - *(__global const float*)(in_buf + poff + 4ul);
                    const float dz = zi - *(__global const float*)(in_buf + poff + 8ul);
                    const float d2 = dx * dx + dy * dy + dz * dz;
                    if (d2 < best_d2) {
                        best_d2 = d2;
                        best_p = p;
                    }
                }
            }

            *(__global float*)(out_buf + off + 0ul) = pdx;
            *(__global float*)(out_buf + off + 4ul) = pdz;
            *(__global int*)(out_buf + off + 8ul) = cram_out;
            *(__global int*)(out_buf + off + 12ul) = best_p;
            *(__global float*)(out_buf + off + 16ul) = best_d2;
            *(__global uint*)(out_buf + off + 20ul) = 0u;
            *(__global ulong*)(out_buf + off + 24ul) = active_beh;
        }
        """;

    private final int capacity;
    private final int maxInBytes;
    private final int maxCellsBytes;
    private final int maxOutBytes;

    private final NativeOffHeapAllocator.@Nullable NativeBlock[] cpuInBlocks = new NativeOffHeapAllocator.NativeBlock[2];
    private final NativeOffHeapAllocator.@Nullable NativeBlock[] cpuOutBlocks = new NativeOffHeapAllocator.NativeBlock[2];
    private final GoldLeafOpenClBridge.@Nullable PinnedHostSlab[] pinnedIn = new GoldLeafOpenClBridge.PinnedHostSlab[2];
    private final GoldLeafOpenClBridge.@Nullable PinnedHostSlab[] pinnedOut = new GoldLeafOpenClBridge.PinnedHostSlab[2];
    private final ByteBuffer[] inByteBufs = new ByteBuffer[2];
    private final ByteBuffer[] outByteBufs = new ByteBuffer[2];
    private final MemorySegment[] inSegments = new MemorySegment[2];
    private final MemorySegment[] outSegments = new MemorySegment[2];
    private final AtomicInteger[] bufStates = { new AtomicInteger(STATE_IDLE), new AtomicInteger(STATE_IDLE) };
    private final int[] javaRefCellHead = new int[CELL_BUCKETS];
    private NativeOffHeapAllocator.@Nullable NativeBlock parallelCellHeadBlock;
    private NativeOffHeapAllocator.@Nullable NativeBlock parallelCellNextBlock;
    private NativeOffHeapAllocator.@Nullable NativeBlock parallelBucketMaskBlock;
    private @Nullable NativeComputeRing ownedRing;

    private final boolean gpuEnabled;
    private long gpuQueueHandle;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public EntityComputeSlab(final int requestedCapacity, final boolean allowGpu) {
        if (requestedCapacity < 64 || requestedCapacity > 65536) {
            throw new IllegalArgumentException("requestedCapacity must be in [64, 65536], got " + requestedCapacity);
        }
        this.capacity = (requestedCapacity + 63) & ~63;
        final long rawMaxIn = requiredInBytes(this.capacity, MAX_ARCHETYPES, MODE_K1 | MODE_K2 | MODE_K3);
        this.maxInBytes = (int) ((rawMaxIn + 4095L) & ~4095L);
        this.maxCellsBytes = (int) ((((long) (CELL_BUCKETS + this.capacity) * 4L) + 4095L) & ~4095L);
        this.maxOutBytes = (int) ((((long) this.capacity * ENTITY_OUT_STRIDE) + 4095L) & ~4095L);

        boolean gpuOk = false;
        if (allowGpu && GoldLeafOpenClBridge.isAvailable() && ensureSharedKernels() != null) {
            final long q = GoldLeafOpenClBridge.createEntitySlabQueue(0, this.maxInBytes, this.maxCellsBytes, this.maxOutBytes);
            if (q != 0L) {
                final GoldLeafOpenClBridge.PinnedHostSlab in0 = GoldLeafOpenClBridge.allocPinnedSlab(0, this.maxInBytes);
                final GoldLeafOpenClBridge.PinnedHostSlab in1 = in0 != null ? GoldLeafOpenClBridge.allocPinnedSlab(0, this.maxInBytes) : null;
                final GoldLeafOpenClBridge.PinnedHostSlab out0 = in1 != null ? GoldLeafOpenClBridge.allocPinnedSlab(0, this.maxOutBytes) : null;
                final GoldLeafOpenClBridge.PinnedHostSlab out1 = out0 != null ? GoldLeafOpenClBridge.allocPinnedSlab(0, this.maxOutBytes) : null;
                if (out1 != null) {
                    this.gpuQueueHandle = q;
                    this.pinnedIn[0] = in0;
                    this.pinnedIn[1] = in1;
                    this.pinnedOut[0] = out0;
                    this.pinnedOut[1] = out1;
                    for (int b = 0; b < 2; b++) {
                        this.inByteBufs[b] = this.pinnedIn[b].buffer().order(ByteOrder.LITTLE_ENDIAN);
                        this.outByteBufs[b] = this.pinnedOut[b].buffer().order(ByteOrder.LITTLE_ENDIAN);
                        this.inSegments[b] = MemorySegment.ofBuffer(this.inByteBufs[b]);
                        this.outSegments[b] = MemorySegment.ofBuffer(this.outByteBufs[b]);
                    }
                    gpuOk = true;
                } else {
                    if (in0 != null) GoldLeafOpenClBridge.releasePinnedSlab(in0.nativeHandle());
                    if (in1 != null) GoldLeafOpenClBridge.releasePinnedSlab(in1.nativeHandle());
                    if (out0 != null) GoldLeafOpenClBridge.releasePinnedSlab(out0.nativeHandle());
                    GoldLeafOpenClBridge.destroyEntitySlabQueue(q);
                    LOGGER.warn("[GoldLeaf-EntitySlab S-004] Pinned OpenCL slab allocation failed; falling back to 4096B FFM off-heap arena");
                }
            } else {
                LOGGER.warn("[GoldLeaf-EntitySlab S-004] createEntitySlabQueue returned 0L; falling back to CPU");
            }
        }
        if (!gpuOk) {
            try {
                for (int b = 0; b < 2; b++) {
                    this.cpuInBlocks[b] = NativeOffHeapAllocator.allocateZeroed(this.maxInBytes, 4096L, true);
                    this.cpuOutBlocks[b] = NativeOffHeapAllocator.allocateZeroed(this.maxOutBytes, 4096L, true);
                    this.inSegments[b] = this.cpuInBlocks[b].segment().asSlice(0L, this.maxInBytes);
                    this.outSegments[b] = this.cpuOutBlocks[b].segment().asSlice(0L, this.maxOutBytes);
                    this.inByteBufs[b] = this.inSegments[b].asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
                    this.outByteBufs[b] = this.outSegments[b].asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
                }
            } catch (final Throwable t) {
                for (int b = 0; b < 2; b++) {
                    if (this.cpuInBlocks[b] != null) {
                        this.cpuInBlocks[b].freeNow();
                        this.cpuInBlocks[b] = null;
                    }
                    if (this.cpuOutBlocks[b] != null) {
                        this.cpuOutBlocks[b].freeNow();
                        this.cpuOutBlocks[b] = null;
                    }
                }
                throw t;
            }
        }
        this.gpuEnabled = gpuOk;
    }

    public static long playerSectionOffset(final int nEntities) {
        return (((long) nEntities * ENTITY_IN_STRIDE) + 63L) & ~63L;
    }

    public static long k1SectionOffset(final int nEntities) {
        return (playerSectionOffset(nEntities) + (long) MAX_PLAYERS * PLAYER_IN_STRIDE + 63L) & ~63L;
    }

    public static long requiredInBytes(final int nEntities, final int nArchetypes, final int modeFlags) {
        final long plEnd = playerSectionOffset(nEntities) + (long) MAX_PLAYERS * PLAYER_IN_STRIDE;
        if ((modeFlags & MODE_K1) == 0 || nArchetypes <= 0) {
            return (plEnd + 63L) & ~63L;
        }
        final long offK1 = (plEnd + 63L) & ~63L;
        final long offRp0 = (offK1 + (long) nEntities * 24L + 63L) & ~63L;
        final long rulesBytes = (long) nArchetypes * MAX_BEHAVIORS * 8L;
        return (offRp0 + rulesBytes * 4L + 63L) & ~63L;
    }

    public static int requiredOutBytes(final int nEntities) {
        return (int) ((((long) Math.max(1, nEntities) * ENTITY_OUT_STRIDE) + 63L) & ~63L);
    }

    public static int packModeFlags(final int baseFlags, final int maxCollisions) {
        final int clamped = Math.max(1, Math.min(255, maxCollisions));
        return (baseFlags & 0xFFFF) | (clamped << 16);
    }

    private static @Nullable SharedKernels ensureSharedKernels() {
        final SharedKernels existing = SHARED_KERNELS.get();
        if (existing != null && existing.isOpen()) {
            return existing;
        }
        if (kernelCompileAttempted || !GoldLeafOpenClBridge.isAvailable()) {
            return null;
        }
        synchronized (KERNEL_COMPILE_LOCK) {
            final SharedKernels recheck = SHARED_KERNELS.get();
            if (recheck != null && recheck.isOpen()) {
                return recheck;
            }
            if (kernelCompileAttempted) {
                return null;
            }
            final GoldLeafOpenClBridge.CompiledKernel clearK =
                GoldLeafOpenClBridge.compileFromSource(0, OPENCL_KERNEL_SOURCE, KERNEL_CLEAR_NAME, "", null);
            final GoldLeafOpenClBridge.CompiledKernel buildK = clearK != null
                ? GoldLeafOpenClBridge.compileFromSource(0, OPENCL_KERNEL_SOURCE, KERNEL_BUILD_NAME, "", null) : null;
            final GoldLeafOpenClBridge.CompiledKernel evalK = buildK != null
                ? GoldLeafOpenClBridge.compileFromSource(0, OPENCL_KERNEL_SOURCE, KERNEL_EVAL_NAME, "", null) : null;
            if (clearK != null && buildK != null && evalK != null) {
                final SharedKernels sk = new SharedKernels(clearK, buildK, evalK);
                SHARED_KERNELS.set(sk);
                LOGGER.info("[GoldLeaf-EntitySlab] Compiled 3-stage OpenCL kernels on '{}'",
                    GoldLeafOpenClBridge.deviceName(0));
                kernelCompileAttempted = true;
                return sk;
            }
            if (clearK != null) clearK.close();
            if (buildK != null) buildK.close();
            LOGGER.warn("[GoldLeaf-EntitySlab S-004] Failed to compile OpenCL entity slab kernels: {}",
                GoldLeafOpenClBridge.lastBuildLog());
            kernelCompileAttempted = true;
            return null;
        }
    }

    public static OpenClFailureCircuitBreaker sharedCircuitBreaker() {
        return SHARED_CIRCUIT_BREAKER;
    }

    public int capacity() {
        return this.capacity;
    }

    public int inBytes() {
        return this.maxInBytes;
    }

    public int outBytes() {
        return this.maxOutBytes;
    }

    public boolean isGpuBacked() {
        return this.gpuEnabled && !this.closed.get();
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    public int bufferState(final int bufIdx) {
        return this.bufStates[bufIdx].get();
    }

    public boolean tryAcquireForWrite(final int bufIdx) {
        return !this.closed.get() && this.bufStates[bufIdx].compareAndSet(STATE_IDLE, STATE_REGION_WRITING);
    }

    public void releaseBufferToIdle(final int bufIdx) {
        this.bufStates[bufIdx].set(STATE_IDLE);
    }

    public MemorySegment inSegment(final int bufIdx) {
        return this.inSegments[bufIdx];
    }

    public void copyEntitiesFromLive(final int bufIdx, final MemorySegment liveIn, final int nEntities) {
        if (nEntities > 0) {
            MemorySegment.copy(liveIn, 0L, this.inSegments[bufIdx], 0L, (long) nEntities * ENTITY_IN_STRIDE);
        }
    }

    public void writeEntity(
        final int bufIdx,
        final int slot,
        final float posX,
        final float posYMid,
        final float posZ,
        final float halfW,
        final float halfY,
        final float halfZ,
        final float trackDist2,
        final int flags
    ) {
        final MemorySegment seg = this.inSegments[bufIdx];
        final long base = (long) slot * ENTITY_IN_STRIDE;
        seg.set(FLOAT_LE, base, posX);
        seg.set(FLOAT_LE, base + 4L, posYMid);
        seg.set(FLOAT_LE, base + 8L, posZ);
        seg.set(FLOAT_LE, base + 12L, halfW);
        seg.set(FLOAT_LE, base + 16L, halfY);
        seg.set(FLOAT_LE, base + 20L, halfZ);
        seg.set(FLOAT_LE, base + 24L, trackDist2);
        seg.set(INT_LE, base + 28L, flags);
    }

    public void writeEntityK1(
        final int bufIdx,
        final int nEntities,
        final int slot,
        final long memPres0,
        final long memPres1,
        final long behCandMask
    ) {
        final MemorySegment seg = this.inSegments[bufIdx];
        final long offK1 = k1SectionOffset(nEntities);
        final long offM0 = offK1 + (long) slot * 8L;
        final long offM1 = offK1 + (long) nEntities * 8L + (long) slot * 8L;
        final long offBc = offK1 + (long) nEntities * 16L + (long) slot * 8L;
        seg.set(LONG_LE, offM0, memPres0);
        seg.set(LONG_LE, offM1, memPres1);
        seg.set(LONG_LE, offBc, behCandMask);
    }

    public void writeBehaviorRule(
        final int bufIdx,
        final int nEntities,
        final int nArchetypes,
        final int archetypeId,
        final int behaviorIdx,
        final long reqPres0,
        final long reqPres1,
        final long reqAbs0,
        final long reqAbs1
    ) {
        final MemorySegment seg = this.inSegments[bufIdx];
        final long offK1 = k1SectionOffset(nEntities);
        final long offRp0 = (offK1 + (long) nEntities * 24L + 63L) & ~63L;
        final long rulesBytes = (long) nArchetypes * MAX_BEHAVIORS * 8L;
        final long idxOff = ((long) archetypeId * MAX_BEHAVIORS + behaviorIdx) * 8L;
        seg.set(LONG_LE, offRp0 + idxOff, reqPres0);
        seg.set(LONG_LE, offRp0 + rulesBytes + idxOff, reqPres1);
        seg.set(LONG_LE, offRp0 + rulesBytes * 2L + idxOff, reqAbs0);
        seg.set(LONG_LE, offRp0 + rulesBytes * 3L + idxOff, reqAbs1);
    }

    public void writePlayer(final int bufIdx, final int nEntities, final int playerIdx, final float x, final float y, final float z) {
        final MemorySegment seg = this.inSegments[bufIdx];
        final long base = playerSectionOffset(nEntities) + (long) playerIdx * PLAYER_IN_STRIDE;
        seg.set(FLOAT_LE, base, x);
        seg.set(FLOAT_LE, base + 4L, y);
        seg.set(FLOAT_LE, base + 8L, z);
        seg.set(FLOAT_LE, base + 12L, 0.0f);
    }

    public float readInPosX(final int bufIdx, final int slot) {
        return this.inSegments[bufIdx].get(FLOAT_LE, (long) slot * ENTITY_IN_STRIDE);
    }

    public float readInPosY(final int bufIdx, final int slot) {
        return this.inSegments[bufIdx].get(FLOAT_LE, (long) slot * ENTITY_IN_STRIDE + 4L);
    }

    public float readInPosZ(final int bufIdx, final int slot) {
        return this.inSegments[bufIdx].get(FLOAT_LE, (long) slot * ENTITY_IN_STRIDE + 8L);
    }

    public float readOutPushDx(final int bufIdx, final int slot) {
        return this.outSegments[bufIdx].get(FLOAT_LE, (long) slot * ENTITY_OUT_STRIDE);
    }

    public float readOutPushDz(final int bufIdx, final int slot) {
        return this.outSegments[bufIdx].get(FLOAT_LE, (long) slot * ENTITY_OUT_STRIDE + 4L);
    }

    public int readOutCramCount(final int bufIdx, final int slot) {
        return this.outSegments[bufIdx].get(INT_LE, (long) slot * ENTITY_OUT_STRIDE + 8L);
    }

    public int readOutNearestPlayerIdx(final int bufIdx, final int slot) {
        return this.outSegments[bufIdx].get(INT_LE, (long) slot * ENTITY_OUT_STRIDE + 12L);
    }

    public float readOutNearestPlayerDist2(final int bufIdx, final int slot) {
        return this.outSegments[bufIdx].get(FLOAT_LE, (long) slot * ENTITY_OUT_STRIDE + 16L);
    }

    public int readOutK5Flags(final int bufIdx, final int slot) {
        return this.outSegments[bufIdx].get(INT_LE, (long) slot * ENTITY_OUT_STRIDE + 20L);
    }

    public long readOutBehMask(final int bufIdx, final int slot) {
        return this.outSegments[bufIdx].get(LONG_LE, (long) slot * ENTITY_OUT_STRIDE + 24L);
    }

    /**
     * Enqueues a non-blocking asynchronous OpenCL GPU dispatch for {@code bufIdx},
     * transferring only the active bytes ({@code ~64 KB} H2D / {@code ~61 KB} D2H at {@code N=1,900}).
     */
    public boolean submitGpuAsync(
        final int bufIdx,
        final int nEntities,
        final int nPlayers,
        final int nArchetypes,
        final int modeFlags
    ) {
        if (!this.gpuEnabled || this.closed.get() || this.gpuQueueHandle == 0L) {
            return false;
        }
        if (!SHARED_CIRCUIT_BREAKER.tryAcquireGpu()) {
            return false;
        }
        final SharedKernels sk = ensureSharedKernels();
        if (sk == null) {
            return false;
        }
        final int activeIn = (int) requiredInBytes(nEntities, nArchetypes, modeFlags);
        final int activeOut = requiredOutBytes(nEntities);
        this.bufStates[bufIdx].set(STATE_GPU_IN_FLIGHT);
        final int err = GoldLeafOpenClBridge.submitEntitySlabAsync(
            this.gpuQueueHandle,
            bufIdx,
            sk.clearCells(),
            sk.buildCells(),
            sk.evalK1K2K3(),
            this.inByteBufs[bufIdx],
            activeIn,
            this.outByteBufs[bufIdx],
            activeOut,
            this.capacity,
            nEntities,
            nPlayers,
            nArchetypes,
            modeFlags
        );
        if (err != OpenClFailureCircuitBreaker.CL_SUCCESS) {
            SHARED_CIRCUIT_BREAKER.recordFailure(err, "submitEntitySlabAsync", null);
            this.bufStates[bufIdx].set(STATE_IDLE);
            return false;
        }
        return true;
    }

    public int pollGpuComplete(final int bufIdx) {
        final int st = this.bufStates[bufIdx].get();
        if (st == STATE_READY) {
            return 1;
        }
        if (st != STATE_GPU_IN_FLIGHT || this.closed.get() || this.gpuQueueHandle == 0L) {
            return -1;
        }
        final int rc = GoldLeafOpenClBridge.pollEntitySlabComplete(this.gpuQueueHandle, bufIdx);
        if (rc == 1) {
            SHARED_CIRCUIT_BREAKER.recordSuccess();
            this.bufStates[bufIdx].set(STATE_READY);
            return 1;
        }
        if (rc == 0) {
            return 0;
        }
        SHARED_CIRCUIT_BREAKER.recordFailure(rc, "pollEntitySlabComplete", null);
        this.bufStates[bufIdx].set(STATE_IDLE);
        return -1;
    }

    public boolean evalCpu(
        final int bufIdx,
        final int nEntities,
        final int nPlayers,
        final int nArchetypes,
        final int modeFlags
    ) {
        return this.evalCpu(bufIdx, nEntities, nPlayers, nArchetypes, modeFlags, null, true);
    }

    public boolean evalCpu(
        final int bufIdx,
        final int nEntities,
        final int nPlayers,
        final int nArchetypes,
        final int modeFlags,
        final @Nullable MemorySegment optVoxelGrid,
        final boolean allowFanOut
    ) {
        if (this.closed.get()) {
            return false;
        }
        final MemorySegment inSeg = this.inSegments[bufIdx];
        final MemorySegment outSeg = this.outSegments[bufIdx];

        if (allowFanOut
            && nEntities >= 512
            && GoldLeafNativeBridge.isAvailable()
            && RegionReadFanOutSpi.isFanOutActive(null, nEntities)) {
            if (this.tryEvalCpuParallelSlices(inSeg, outSeg, nEntities, nPlayers, nArchetypes, modeFlags, optVoxelGrid)) {
                this.bufStates[bufIdx].set(STATE_READY);
                return true;
            }
        }

        NativeComputeRing ring = this.ownedRing;
        if (ring == null || ring.isClosed()) {
            ring = NativeComputeRing.createUnpooled(16, 16);
            this.ownedRing = ring;
        }
        final int rc = ring.enqueueSlabEvalK1K2K3(
            10L,
            inSeg,
            outSeg,
            this.capacity,
            nEntities,
            0,
            nEntities,
            nPlayers,
            nArchetypes,
            modeFlags,
            null,
            null,
            0,
            optVoxelGrid
        ) ? ring.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
        if (rc == GoldLeafNativeBridge.GL_OK) {
            this.bufStates[bufIdx].set(STATE_READY);
            return true;
        }
        evalJavaReference(bufIdx, nEntities, nPlayers, nArchetypes, modeFlags);
        this.bufStates[bufIdx].set(STATE_READY);
        return true;
    }

    private boolean tryEvalCpuParallelSlices(
        final MemorySegment inSeg,
        final MemorySegment outSeg,
        final int nEntities,
        final int nPlayers,
        final int nArchetypes,
        final int modeFlags,
        final @Nullable MemorySegment optVoxelGrid
    ) {
        if (this.parallelCellHeadBlock == null) {
            this.parallelCellHeadBlock = NativeOffHeapAllocator.allocateZeroed((long) MAX_CELL_BUCKETS * 4L, 64L, true);
            this.parallelCellNextBlock = NativeOffHeapAllocator.allocateZeroed((long) this.capacity * 4L, 64L, true);
            this.parallelBucketMaskBlock = NativeOffHeapAllocator.allocateZeroed(64L, 64L, true);
        }
        final MemorySegment cellHeadSeg = this.parallelCellHeadBlock.segment();
        final MemorySegment cellNextSeg = this.parallelCellNextBlock.segment();
        final MemorySegment bucketMaskSeg = this.parallelBucketMaskBlock.segment();

        NativeComputeRing buildRing = this.ownedRing;
        if (buildRing == null || buildRing.isClosed()) {
            buildRing = NativeComputeRing.createUnpooled(16, 16);
            this.ownedRing = buildRing;
        }
        final int buildRc = buildRing.enqueueSlabBuildCells(
            11L,
            inSeg,
            this.capacity,
            nEntities,
            modeFlags,
            cellHeadSeg,
            cellNextSeg,
            bucketMaskSeg
        ) ? buildRing.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
        if (buildRc != GoldLeafNativeBridge.GL_OK) {
            return false;
        }
        final int bucketMask = bucketMaskSeg.get(INT_LE, 0L);
        return RegionReadFanOutSpi.dispatchRange(nEntities, 256, (startIdx, endIdx) -> {
            final NativeComputeRing sliceRing = NativeComputeRing.forCurrentThread();
            final int rc = sliceRing.enqueueSlabEvalK1K2K3(
                12L,
                inSeg,
                outSeg,
                this.capacity,
                nEntities,
                startIdx,
                endIdx,
                nPlayers,
                nArchetypes,
                modeFlags,
                bucketMask > 0 ? cellHeadSeg : null,
                bucketMask > 0 ? cellNextSeg : null,
                bucketMask,
                optVoxelGrid
            ) ? sliceRing.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
            if (rc != GoldLeafNativeBridge.GL_OK) {
                throw new IllegalStateException("gl_entity_slab_eval_k1k2k3_range failed with rc=" + rc);
            }
        });
    }

    public void evalJavaReference(
        final int bufIdx,
        final int nEntities,
        final int nPlayers,
        final int nArchetypes,
        final int modeFlags
    ) {
        final MemorySegment in = this.inSegments[bufIdx];
        final MemorySegment out = this.outSegments[bufIdx];
        final boolean doK1 = (modeFlags & MODE_K1) != 0;
        final boolean doK2 = (modeFlags & MODE_K2) != 0;
        final boolean doK3 = (modeFlags & MODE_K3) != 0;
        final boolean filterK3Mobs = (modeFlags & MODE_K3_FILTER_MOBS) != 0;
        final boolean regionHasOversized = (modeFlags & MODE_REGION_HAS_OVERSIZED) != 0;
        int maxCollisions = (modeFlags >>> 16) & 0xFF;
        if (maxCollisions <= 0) {
            maxCollisions = 8;
        }

        final long offPl = playerSectionOffset(nEntities);
        final long offK1 = k1SectionOffset(nEntities);
        final long offRp0 = (offK1 + (long) nEntities * 24L + 63L) & ~63L;
        final long rulesBytes = (long) nArchetypes * MAX_BEHAVIORS * 8L;

        int[] cellNext = null;
        if (doK2 && !regionHasOversized && nEntities > 0) {
            Arrays.fill(this.javaRefCellHead, -1);
            cellNext = new int[nEntities];
            for (int i = 0; i < nEntities; i++) {
                final long off = (long) i * ENTITY_IN_STRIDE;
                final int f = in.get(INT_LE, off + 28L);
                if ((f & FLAG_PUSHABLE) != 0 && (f & FLAG_OVERSIZED) == 0) {
                    final int cx = (int) Math.floor(in.get(FLOAT_LE, off) * 0.25f);
                    final int cz = (int) Math.floor(in.get(FLOAT_LE, off + 8L) * 0.25f);
                    final int h = ((cx * 73856093) ^ (cz * 19349663)) & (CELL_BUCKETS - 1);
                    cellNext[i] = this.javaRefCellHead[h];
                    this.javaRefCellHead[h] = i;
                } else {
                    cellNext[i] = -1;
                }
            }
        }

        for (int i = 0; i < nEntities; i++) {
            final long off = (long) i * ENTITY_IN_STRIDE;
            final float xi = in.get(FLOAT_LE, off);
            final float yi = in.get(FLOAT_LE, off + 4L);
            final float zi = in.get(FLOAT_LE, off + 8L);
            final float hwi = in.get(FLOAT_LE, off + 12L);
            final float hyi = in.get(FLOAT_LE, off + 16L);
            final float hzi = in.get(FLOAT_LE, off + 20L);
            final int f = in.get(INT_LE, off + 28L);

            float pdx = 0.0f;
            float pdz = 0.0f;
            int cramOut = -1;
            int bestP = -1;
            float bestD2 = Float.MAX_VALUE;
            long activeBeh = 0L;

            if (doK1 && nArchetypes > 0 && (f & FLAG_HAS_BRAIN) != 0) {
                final int arch = (f >>> 8) & 63;
                if (arch < nArchetypes) {
                    long cand = in.get(LONG_LE, offK1 + (long) nEntities * 16L + (long) i * 8L);
                    if (cand != 0L) {
                        final long p0 = in.get(LONG_LE, offK1 + (long) i * 8L);
                        final long p1 = in.get(LONG_LE, offK1 + (long) nEntities * 8L + (long) i * 8L);
                        final long base = (long) arch * MAX_BEHAVIORS;
                        while (cand != 0L) {
                            final int b = Long.numberOfTrailingZeros(cand);
                            cand &= (cand - 1L);
                            final long idxOff = (base + b) * 8L;
                            final long rp0 = in.get(LONG_LE, offRp0 + idxOff);
                            final long rp1 = in.get(LONG_LE, offRp0 + rulesBytes + idxOff);
                            final long ra0 = in.get(LONG_LE, offRp0 + rulesBytes * 2L + idxOff);
                            final long ra1 = in.get(LONG_LE, offRp0 + rulesBytes * 3L + idxOff);
                            if (((p0 & rp0) == rp0) && ((p1 & rp1) == rp1)
                                && ((p0 & ra0) == 0L) && ((p1 & ra1) == 0L)) {
                                activeBeh |= (1L << b);
                            }
                        }
                    }
                }
            }

            if (doK2 && (f & FLAG_SIMPLE_PUSHABLE) != 0) {
                if (!regionHasOversized && (f & FLAG_OVERSIZED) == 0 && cellNext != null) {
                    int cram = 0;
                    int pushed = 0;
                    boolean fallback = false;
                    final int cx = (int) Math.floor(xi * 0.25f);
                    final int cz = (int) Math.floor(zi * 0.25f);
                    final int[] seenBuckets = new int[9];
                    int seenCount = 0;
                    for (int dz = -1; dz <= 1 && !fallback; dz++) {
                        for (int dx = -1; dx <= 1 && !fallback; dx++) {
                            final int h = (((cx + dx) * 73856093) ^ ((cz + dz) * 19349663)) & (CELL_BUCKETS - 1);
                            int j = this.javaRefCellHead[h];
                            if (j < 0 || (j == i && cellNext[j] < 0)) {
                                continue;
                            }
                            boolean dup = false;
                            for (int s = 0; s < seenCount; s++) {
                                if (seenBuckets[s] == h) {
                                    dup = true;
                                    break;
                                }
                            }
                            if (dup) {
                                continue;
                            }
                            seenBuckets[seenCount++] = h;
                            int guard = 0;
                            while (j >= 0 && guard < 256) {
                                if (j != i) {
                                    final long joff = (long) j * ENTITY_IN_STRIDE;
                                    final int fj = in.get(INT_LE, joff + 28L);
                                    if ((fj & FLAG_PUSHABLE) != 0) {
                                        final float xj = in.get(FLOAT_LE, joff);
                                        final float yj = in.get(FLOAT_LE, joff + 4L);
                                        final float zj = in.get(FLOAT_LE, joff + 8L);
                                        final float hwj = in.get(FLOAT_LE, joff + 12L);
                                        final float hyj = in.get(FLOAT_LE, joff + 16L);
                                        final float hzj = in.get(FLOAT_LE, joff + 20L);
                                        if (Math.abs(xi - xj) < (hwi + hwj)
                                            && Math.abs(zi - zj) < (hzi + hzj)
                                            && Math.abs(yi - yj) < (hyi + hyj)) {
                                            if ((fj & FLAG_SIMPLE_PUSHABLE) == 0) {
                                                fallback = true;
                                                break;
                                            }
                                            cram++;
                                            if (pushed < maxCollisions) {
                                                float xa = xi - xj;
                                                float za = zi - zj;
                                                float dd = Math.max(Math.abs(xa), Math.abs(za));
                                                if (dd >= 0.01f) {
                                                    dd = (float) Math.sqrt(dd);
                                                    xa /= dd;
                                                    za /= dd;
                                                    float pw = 1.0f / dd;
                                                    if (pw > 1.0f) {
                                                        pw = 1.0f;
                                                    }
                                                    xa *= pw * 0.10f;
                                                    za *= pw * 0.10f;
                                                    pdx += xa;
                                                    pdz += za;
                                                }
                                                pushed++;
                                            }
                                        }
                                    }
                                }
                                j = cellNext[j];
                                guard++;
                            }
                            if (j >= 0) {
                                fallback = true;
                            }
                        }
                    }
                    if (!fallback) {
                        cramOut = cram;
                    } else {
                        pdx = 0.0f;
                        pdz = 0.0f;
                        cramOut = -1;
                    }
                }
            }

            if (doK3 && (!filterK3Mobs || (f & FLAG_DESPAWN_ELIGIBLE) != 0)) {
                for (int p = 0; p < nPlayers; p++) {
                    final long poff = offPl + (long) p * PLAYER_IN_STRIDE;
                    final float dx = xi - in.get(FLOAT_LE, poff);
                    final float dy = yi - in.get(FLOAT_LE, poff + 4L);
                    final float dz = zi - in.get(FLOAT_LE, poff + 8L);
                    final float d2 = dx * dx + dy * dy + dz * dz;
                    if (d2 < bestD2) {
                        bestD2 = d2;
                        bestP = p;
                    }
                }
            }

            out.set(FLOAT_LE, off, pdx);
            out.set(FLOAT_LE, off + 4L, pdz);
            out.set(INT_LE, off + 8L, cramOut);
            out.set(INT_LE, off + 12L, bestP);
            out.set(FLOAT_LE, off + 16L, bestD2);
            out.set(INT_LE, off + 20L, 0);
            out.set(LONG_LE, off + 24L, activeBeh);
        }
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        final long q = this.gpuQueueHandle;
        this.gpuQueueHandle = 0L;
        if (q != 0L) {
            GoldLeafOpenClBridge.destroyEntitySlabQueue(q);
        }
        for (int b = 0; b < 2; b++) {
            if (this.pinnedIn[b] != null) {
                GoldLeafOpenClBridge.releasePinnedSlab(this.pinnedIn[b].nativeHandle());
                this.pinnedIn[b] = null;
            }
            if (this.pinnedOut[b] != null) {
                GoldLeafOpenClBridge.releasePinnedSlab(this.pinnedOut[b].nativeHandle());
                this.pinnedOut[b] = null;
            }
            if (this.cpuInBlocks[b] != null) {
                this.cpuInBlocks[b].freeNow();
                this.cpuInBlocks[b] = null;
            }
            if (this.cpuOutBlocks[b] != null) {
                this.cpuOutBlocks[b].freeNow();
                this.cpuOutBlocks[b] = null;
            }
            this.bufStates[b].set(STATE_IDLE);
        }
        if (this.parallelCellHeadBlock != null) {
            this.parallelCellHeadBlock.freeNow();
            this.parallelCellHeadBlock = null;
        }
        if (this.parallelCellNextBlock != null) {
            this.parallelCellNextBlock.freeNow();
            this.parallelCellNextBlock = null;
        }
        if (this.parallelBucketMaskBlock != null) {
            this.parallelBucketMaskBlock.freeNow();
            this.parallelBucketMaskBlock = null;
        }
        if (this.ownedRing != null) {
            this.ownedRing.close();
            this.ownedRing = null;
        }
    }
}
