package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import io.papermc.paper.spi.PaperWorldgenSpi;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.jspecify.annotations.Nullable;

/**
 * Tier 1 Native CPU C11 Sky+Block chunk light engine ({@code goldleaf-ADR-028} §3.3).
 *
 * <p>Reuses {@link GpuLightEngine#packChunkVoxelsInto} and runs exact intra-chunk sky column drop,
 * 3D monotone wavefront propagation, and Starlight {@code byte[2048]} nibble packing synchronously
 * via non-critical JDK 25 FFM ({@code gl_light_compute_chunk}) over bounded pooled scratch buffers
 * with zero wave-coalescer wait and zero PCIe round-trip ({@code S-001}, {@code S-002},
 * {@code S-004}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-017, goldleaf-ADR-053
 * @trace S-001, S-002, S-004, S-005
 */
public final class NativeCpuLightEngine {

    private static final LongAdder NATIVE_CHUNKS = new LongAdder();
    private static final LongAdder FALLBACK_CHUNKS = new LongAdder();

    private static final int MAX_POOLED_SCRATCH = 64;
    private static final ConcurrentLinkedQueue<LightScratch> SCRATCH_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger SCRATCH_POOL_SIZE = new AtomicInteger();

    private static final PaperWorldgenSpi.PrecomputedChunkLight EMPTY_LIGHT =
        new PaperWorldgenSpi.PrecomputedChunkLight(0, false, new byte[0], 0, new byte[0], 0, null, 0);

    private static final class LightScratch {
        private int capacitySections;
        ByteBuffer voxelBuf;
        MemorySegment voxelSeg;
        ByteBuffer gridBuf;
        MemorySegment gridSeg;
        ByteBuffer skyOutBuf;
        MemorySegment skyOutSeg;
        ByteBuffer blkOutBuf;
        MemorySegment blkOutSeg;
        ByteBuffer flagsOutBuf;
        MemorySegment flagsOutSeg;
        byte[] voxelHeap;
        byte[] skyHeap;
        byte[] blkHeap;
        byte[] flagsHeap;
        final int[] packMeta2 = new int[2];

        void ensureSections(final int secs) {
            if (this.capacitySections >= secs) {
                return;
            }
            final int allocSecs = Math.max(secs, 24);
            this.capacitySections = allocSecs;
            this.voxelBuf = ByteBuffer.allocateDirect(allocSecs * 4096).order(ByteOrder.nativeOrder());
            this.voxelSeg = MemorySegment.ofBuffer(this.voxelBuf);
            this.gridBuf = ByteBuffer.allocateDirect(allocSecs * 4096).order(ByteOrder.nativeOrder());
            this.gridSeg = MemorySegment.ofBuffer(this.gridBuf);
            this.skyOutBuf = ByteBuffer.allocateDirect(allocSecs * 2048).order(ByteOrder.nativeOrder());
            this.skyOutSeg = MemorySegment.ofBuffer(this.skyOutBuf);
            this.blkOutBuf = ByteBuffer.allocateDirect(allocSecs * 2048).order(ByteOrder.nativeOrder());
            this.blkOutSeg = MemorySegment.ofBuffer(this.blkOutBuf);
            this.flagsOutBuf = ByteBuffer.allocateDirect(allocSecs).order(ByteOrder.nativeOrder());
            this.flagsOutSeg = MemorySegment.ofBuffer(this.flagsOutBuf);
            this.voxelHeap = new byte[allocSecs * 4096];
            this.skyHeap = new byte[allocSecs * 2048];
            this.blkHeap = new byte[allocSecs * 2048];
            this.flagsHeap = new byte[allocSecs];
        }
    }

    private static LightScratch acquireScratch() {
        final LightScratch pooled = SCRATCH_POOL.poll();
        if (pooled != null) {
            SCRATCH_POOL_SIZE.decrementAndGet();
            return pooled;
        }
        return new LightScratch();
    }

    private static void releaseScratch(final LightScratch scratch) {
        if (SCRATCH_POOL_SIZE.incrementAndGet() <= MAX_POOLED_SCRATCH) {
            SCRATCH_POOL.offer(scratch);
        } else {
            SCRATCH_POOL_SIZE.decrementAndGet();
        }
    }

    private NativeCpuLightEngine() {
    }

    public static long nativeChunks() {
        return NATIVE_CHUNKS.sum();
    }

    public static long fallbackChunks() {
        return FALLBACK_CHUNKS.sum();
    }

    /**
     * Computes precomputed intra-chunk sky+block light via {@code gl_light_compute_chunk} using
     * bounded pooled scratch arrays strictly confined to the synchronous {@code consumer} callback
     * ({@code goldleaf-ADR-053}, {@code S-002}, {@code S-004}).
     *
     * <p>The {@link PaperWorldgenSpi.PrecomputedChunkLight} delivered to {@code consumer} aliases
     * pooled {@code byte[]} arrays owned by this call frame; {@code consumer} MUST synchronously
     * copy out any needed bytes before returning and MUST NOT retain the record or its arrays.</p>
     *
     * @return {@code true} if precomputed light was delivered to {@code consumer}; {@code false} to trigger Starlight fallback
     */
    public static boolean computeChunkLightScoped(
        final ChunkAccess chunk,
        final Boolean[] emptySections,
        final boolean hasSkyLight,
        final Consumer<PaperWorldgenSpi.PrecomputedChunkLight> consumer
    ) {
        if (!hasSkyLight || chunk == null || consumer == null || !GoldLeafNativeBridge.isAvailable()) {
            return false;
        }
        final int activeSecs = GpuLightEngine.countActiveLightSections(chunk, emptySections);
        if (activeSecs == 0) {
            NATIVE_CHUNKS.increment();
            consumer.accept(EMPTY_LIGHT);
            return true;
        }
        if (activeSecs > 64) {
            FALLBACK_CHUNKS.increment();
            return false;
        }
        final LightScratch s = acquireScratch();
        try {
            s.ensureSections(activeSecs);
            if (!GpuLightEngine.packChunkVoxelsInto(chunk, emptySections, s.voxelHeap, s.packMeta2)) {
                FALLBACK_CHUNKS.increment();
                return false;
            }
            final int secs = s.packMeta2[0];
            if (secs == 0) {
                NATIVE_CHUNKS.increment();
                consumer.accept(EMPTY_LIGHT);
                return true;
            }
            if (secs > 64) {
                FALLBACK_CHUNKS.increment();
                return false;
            }
            final boolean hasBlockEmission = s.packMeta2[1] != 0;
            final int totalVoxels = secs * 4096;
            s.voxelBuf.put(0, s.voxelHeap, 0, totalVoxels);

            final boolean ok = GoldLeafNativeBridge.lightComputeChunk(
                s.voxelSeg,
                secs,
                hasBlockEmission,
                s.gridSeg,
                totalVoxels,
                s.skyOutSeg,
                hasBlockEmission ? s.blkOutSeg : MemorySegment.NULL,
                s.flagsOutSeg
            );
            if (!ok) {
                FALLBACK_CHUNKS.increment();
                return false;
            }
            s.flagsOutBuf.get(0, s.flagsHeap, 0, secs);
            if ((s.flagsHeap[0] & PaperWorldgenSpi.LIGHT_FLAG_BOTTOM_LEAK) != 0) {
                FALLBACK_CHUNKS.increment();
                return false;
            }
            final int nibbleBytes = secs * 2048;
            s.skyOutBuf.get(0, s.skyHeap, 0, nibbleBytes);
            final byte @Nullable [] outBlk;
            if (hasBlockEmission) {
                s.blkOutBuf.get(0, s.blkHeap, 0, nibbleBytes);
                outBlk = s.blkHeap;
            } else {
                outBlk = null;
            }
            final PaperWorldgenSpi.PrecomputedChunkLight scopedView = new PaperWorldgenSpi.PrecomputedChunkLight(
                secs, hasBlockEmission, s.flagsHeap, 0, s.skyHeap, 0, outBlk, 0
            );
            NATIVE_CHUNKS.increment();
            consumer.accept(scopedView);
            return true;
        } finally {
            releaseScratch(s);
        }
    }

    /**
     * Computes precomputed intra-chunk sky+block light via {@code gl_light_compute_chunk},
     * returning an immutable standalone {@link PaperWorldgenSpi.PrecomputedChunkLight} copy.
     * Returns {@code null} on disabled native accel, conditionally-opaque blocks, or bottom-leak,
     * triggering exact Java Starlight fallback ({@code S-004}).
     */
    public static PaperWorldgenSpi.@Nullable PrecomputedChunkLight computeChunkLight(
        final ChunkAccess chunk,
        final Boolean[] emptySections,
        final boolean hasSkyLight
    ) {
        if (!hasSkyLight || chunk == null || !GoldLeafNativeBridge.isAvailable()) {
            return null;
        }
        final int activeSecs = GpuLightEngine.countActiveLightSections(chunk, emptySections);
        if (activeSecs == 0) {
            NATIVE_CHUNKS.increment();
            return EMPTY_LIGHT;
        }
        if (activeSecs > 64) {
            FALLBACK_CHUNKS.increment();
            return null;
        }
        final LightScratch s = acquireScratch();
        try {
            s.ensureSections(activeSecs);
            if (!GpuLightEngine.packChunkVoxelsInto(chunk, emptySections, s.voxelHeap, s.packMeta2)) {
                FALLBACK_CHUNKS.increment();
                return null;
            }
            final int secs = s.packMeta2[0];
            if (secs == 0) {
                NATIVE_CHUNKS.increment();
                return EMPTY_LIGHT;
            }
            if (secs > 64) {
                FALLBACK_CHUNKS.increment();
                return null;
            }
            final boolean hasBlockEmission = s.packMeta2[1] != 0;
            final PaperWorldgenSpi.PrecomputedChunkLight res =
                computePackedWithScratch(s, s.voxelHeap, secs, hasBlockEmission);
            if (res == null || res.hasBottomLeak()) {
                FALLBACK_CHUNKS.increment();
                return null;
            }
            NATIVE_CHUNKS.increment();
            return res;
        } finally {
            releaseScratch(s);
        }
    }

    /**
     * Direct packed-voxel entry point for parity tests and callers with pre-packed
     * {@code (emission << 4) | opacity} arrays. Always returns freshly allocated immutable arrays.
     */
    public static PaperWorldgenSpi.@Nullable PrecomputedChunkLight computePacked(
        final byte[] voxelInfo,
        final int activeSections,
        final boolean hasBlockEmission
    ) {
        if (voxelInfo == null || activeSections <= 0 || activeSections > 64
            || voxelInfo.length < activeSections * 4096 || !GoldLeafNativeBridge.isAvailable()) {
            return null;
        }
        final LightScratch s = acquireScratch();
        try {
            return computePackedWithScratch(s, voxelInfo, activeSections, hasBlockEmission);
        } finally {
            releaseScratch(s);
        }
    }

    private static PaperWorldgenSpi.@Nullable PrecomputedChunkLight computePackedWithScratch(
        final LightScratch s,
        final byte[] voxelInfo,
        final int activeSections,
        final boolean hasBlockEmission
    ) {
        s.ensureSections(activeSections);
        final int totalVoxels = activeSections * 4096;
        s.voxelBuf.put(0, voxelInfo, 0, totalVoxels);

        final boolean ok = GoldLeafNativeBridge.lightComputeChunk(
            s.voxelSeg,
            activeSections,
            hasBlockEmission,
            s.gridSeg,
            totalVoxels,
            s.skyOutSeg,
            hasBlockEmission ? s.blkOutSeg : MemorySegment.NULL,
            s.flagsOutSeg
        );
        if (!ok) {
            return null;
        }

        final int nibbleBytes = activeSections * 2048;
        final byte[] outSky = new byte[nibbleBytes];
        s.skyOutBuf.get(0, outSky, 0, nibbleBytes);
        final byte @Nullable [] outBlk;
        if (hasBlockEmission) {
            outBlk = new byte[nibbleBytes];
            s.blkOutBuf.get(0, outBlk, 0, nibbleBytes);
        } else {
            outBlk = null;
        }
        final byte[] outFlags = new byte[activeSections];
        s.flagsOutBuf.get(0, outFlags, 0, activeSections);

        return new PaperWorldgenSpi.PrecomputedChunkLight(
            activeSections, hasBlockEmission, outFlags, 0, outSky, 0, outBlk, 0
        );
    }

    public static void clearThreadLocalScratch() {
        while (SCRATCH_POOL.poll() != null) {
            SCRATCH_POOL_SIZE.decrementAndGet();
        }
    }
}
