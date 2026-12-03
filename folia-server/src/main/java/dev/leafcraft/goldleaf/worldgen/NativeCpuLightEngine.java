package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import io.papermc.paper.spi.PaperWorldgenSpi;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.jspecify.annotations.Nullable;

/**
 * Tier 1 Native CPU C11 Sky+Block chunk light engine ({@code goldleaf-ADR-028} §3.3).
 *
 * <p>Reuses {@link GpuLightEngine#packChunkVoxels} and runs exact intra-chunk sky column drop,
 * 3D monotone wavefront propagation, and Starlight {@code byte[2048]} nibble packing synchronously
 * via non-critical JDK 25 FFM ({@code gl_light_compute_chunk}) over thread-local off-heap buffers
 * with zero wave-coalescer wait and zero PCIe round-trip ({@code S-001}, {@code S-002},
 * {@code S-004}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-017
 * @trace S-001, S-002, S-004, S-005
 */
public final class NativeCpuLightEngine {

    private static final LongAdder NATIVE_CHUNKS = new LongAdder();
    private static final LongAdder FALLBACK_CHUNKS = new LongAdder();

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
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
     * Computes precomputed intra-chunk sky+block light via {@code gl_light_compute_chunk}.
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
        final GpuLightEngine.PackedLightChunk packed = GpuLightEngine.packChunkVoxels(chunk, emptySections);
        if (packed == null) {
            FALLBACK_CHUNKS.increment();
            return null;
        }
        final int secs = packed.activeSections();
        if (secs == 0) {
            NATIVE_CHUNKS.increment();
            return new PaperWorldgenSpi.PrecomputedChunkLight(
                0, false, new byte[0], 0, new byte[0], 0, null, 0
            );
        }
        if (secs > 64) {
            FALLBACK_CHUNKS.increment();
            return null;
        }

        final PaperWorldgenSpi.PrecomputedChunkLight res = computePacked(
            packed.voxelInfo(), secs, packed.hasBlockEmission()
        );
        if (res == null || res.hasBottomLeak()) {
            FALLBACK_CHUNKS.increment();
            return null;
        }
        NATIVE_CHUNKS.increment();
        return res;
    }

    /**
     * Direct packed-voxel entry point for parity tests and callers with pre-packed
     * {@code (emission << 4) | opacity} arrays.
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
        final Scratch s = SCRATCH.get();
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
        SCRATCH.remove();
    }
}
