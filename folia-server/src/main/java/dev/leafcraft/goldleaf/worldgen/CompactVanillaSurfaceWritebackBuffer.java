package dev.leafcraft.goldleaf.worldgen;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Reusable off-heap DMA writeback buffer for the fused vanilla-exact GPU terrain + {@code MaterialRule}
 * kernel ({@code fill_vanilla_surface_batch_u8}).
 *
 * <p>Layout per section:
 * <ul>
 *   <li>{@code voxels}: {@code 4096} bytes ({@code uint8} palette index per voxel in
 *       {@code (ly << 8) | (lz << 4) | lx} order, supporting up to 256 distinct {@code BlockState}s).</li>
 *   <li>{@code meta}: {@code 4 × uint16} ({@code 8 bytes}): {@code [nonEmptyCount, uniformFlag, uniformCode, fluidCount]}.</li>
 * </ul>
 * Plus {@code chunkFlags}: {@code 1 byte} per chunk ({@code bit 0 = needsCpuSpecialExtension}).</p>
 *
 * @governedBy goldleaf-ADR-004, goldleaf-ADR-017
 * @trace S-002
 */
public final class CompactVanillaSurfaceWritebackBuffer {

    public static final int VOXEL_BYTES_PER_SECTION = 4096;
    public static final int META_SHORTS_PER_SECTION = 4;
    public static final int META_BYTES_PER_SECTION = META_SHORTS_PER_SECTION * Short.BYTES;
    public static final int STREAM_INDEX_BYTES_PER_SECTION = 2 * Integer.BYTES;
    public static final int HEIGHTMAP_BYTES_PER_CHUNK = 512 * Short.BYTES;
    public static final int MODE_RAW_U8 = 0;
    public static final int MODE_UNIFORM = 1;
    public static final int MODE_PACKED_4BIT = 2;
    public static final int MODE_DELTA_ROARING = 3;

    private ByteBuffer voxelsDirectBuf;
    private ByteBuffer metaDirectBuf;
    private ByteBuffer streamIndexDirectBuf;
    private ByteBuffer heightmapsDirectBuf;
    private dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.ActiveSlab activeSlab;
    private int activeSlabWaveOffset;
    private int activeSlabStreamBytes;
    private ByteBuffer vramSkyDirectBuf;
    private ByteBuffer vramBlkDirectBuf;
    private ByteBuffer vramLightFlagsDirectBuf;
    private int capacitySections;
    private int capacityChunks;
    private int vramLightCapacitySections;
    private boolean gpuHeightmapsValid;
    private boolean vramLightValid;

    public CompactVanillaSurfaceWritebackBuffer(final int initialSections) {
        this(initialSections, true);
    }

    private CompactVanillaSurfaceWritebackBuffer(final int initialSections, final boolean allocateVoxelsDirect) {
        if (initialSections <= 0) {
            throw new IllegalArgumentException("initialSections must be > 0, got " + initialSections);
        }
        allocate(initialSections, Math.max(1, (initialSections + 23) / 24), allocateVoxelsDirect);
    }

    /**
     * Creates a compact-stream writeback buffer without allocating the unused raw-voxel direct
     * buffer ({@code 4 KiB/section}), avoiding dead multi-MiB DirectByteBuffer retention on GPU
     * waves writing directly into {@code GoldLeafActivePinnedArena.ActiveSlab} ({@code S-002}).
     */
    public static CompactVanillaSurfaceWritebackBuffer createCompactStreamBuffer(final int initialSections) {
        return new CompactVanillaSurfaceWritebackBuffer(initialSections, false);
    }

    public void ensureCapacity(final int batchCount, final int sectionCount) {
        final int required = Math.multiplyExact(batchCount, sectionCount);
        if (required > this.capacitySections || batchCount > this.capacityChunks || this.voxelsDirectBuf == null) {
            allocate(Math.max(required, this.capacitySections), Math.max(batchCount, this.capacityChunks), true);
        }
    }

    /**
     * Ensures metadata, stream-index, and heightmap buffers fit {@code batchCount * sectionCount}
     * without allocating {@code voxelsDirectBuf} for compact-stream {@code ActiveSlab} waves.
     */
    public void ensureCompactCapacity(final int batchCount, final int sectionCount) {
        final int required = Math.multiplyExact(batchCount, sectionCount);
        if (required > this.capacitySections || batchCount > this.capacityChunks) {
            allocate(Math.max(required, this.capacitySections), Math.max(batchCount, this.capacityChunks), false);
        }
    }

    private void allocate(final int sections, final int chunks, final boolean allocateVoxelsDirect) {
        if (sections > this.capacitySections || this.metaDirectBuf == null) {
            this.metaDirectBuf = ByteBuffer.allocateDirect(Math.multiplyExact(sections, META_BYTES_PER_SECTION))
                .order(ByteOrder.LITTLE_ENDIAN);
            this.streamIndexDirectBuf = ByteBuffer.allocateDirect(Math.multiplyExact(sections, STREAM_INDEX_BYTES_PER_SECTION))
                .order(ByteOrder.LITTLE_ENDIAN);
            this.capacitySections = sections;
            if (this.voxelsDirectBuf != null && this.voxelsDirectBuf.capacity() < Math.multiplyExact(sections, VOXEL_BYTES_PER_SECTION)) {
                this.voxelsDirectBuf = null;
            }
        }
        if (allocateVoxelsDirect) {
            final int reqVoxelBytes = Math.multiplyExact(this.capacitySections, VOXEL_BYTES_PER_SECTION);
            if (this.voxelsDirectBuf == null || this.voxelsDirectBuf.capacity() < reqVoxelBytes) {
                this.voxelsDirectBuf = ByteBuffer.allocateDirect(reqVoxelBytes)
                    .order(ByteOrder.LITTLE_ENDIAN);
            }
        }
        if (chunks > this.capacityChunks || this.heightmapsDirectBuf == null) {
            this.heightmapsDirectBuf = ByteBuffer.allocateDirect(Math.multiplyExact(chunks, HEIGHTMAP_BYTES_PER_CHUNK))
                .order(ByteOrder.LITTLE_ENDIAN);
            this.capacityChunks = chunks;
        }
    }

    public int capacitySections() {
        return this.capacitySections;
    }

    public ByteBuffer voxelsDirectBuffer() {
        final int reqVoxelBytes = Math.multiplyExact(this.capacitySections, VOXEL_BYTES_PER_SECTION);
        if (this.voxelsDirectBuf == null || this.voxelsDirectBuf.capacity() < reqVoxelBytes) {
            this.voxelsDirectBuf = ByteBuffer.allocateDirect(reqVoxelBytes)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
        return this.voxelsDirectBuf;
    }

    public ByteBuffer metaDirectBuffer() {
        return this.metaDirectBuf;
    }

    public ByteBuffer streamIndexDirectBuffer() {
        return this.streamIndexDirectBuf;
    }

    public void bindActiveSlab(
        final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.ActiveSlab slab,
        final int waveByteOffset,
        final int actualStreamBytes
    ) {
        clearActiveSlab();
        if (slab != null) {
            slab.beginWaveRead();
            this.activeSlab = slab;
            this.activeSlabWaveOffset = waveByteOffset;
            this.activeSlabStreamBytes = actualStreamBytes;
        }
    }

    public void clearActiveSlab() {
        final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.ActiveSlab prev = this.activeSlab;
        this.activeSlab = null;
        this.activeSlabWaveOffset = 0;
        this.activeSlabStreamBytes = 0;
        if (prev != null) {
            prev.endWaveRead();
        }
    }

    public boolean isCompactStreamActive() {
        return this.activeSlab != null;
    }

    public dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.ActiveSlab activeSlab() {
        return this.activeSlab;
    }

    public int activeSlabStreamBytes() {
        return this.activeSlabStreamBytes;
    }

    public ByteBuffer activeVoxelsBuffer() {
        return this.activeSlab != null ? this.activeSlab.buffer() : this.voxelsDirectBuf;
    }

    public int readSectionStreamOffset(final int globalSectionIndex) {
        return this.activeSlabWaveOffset + this.streamIndexDirectBuf.getInt(globalSectionIndex * STREAM_INDEX_BYTES_PER_SECTION);
    }

    public int readSectionStreamLength(final int globalSectionIndex) {
        return this.streamIndexDirectBuf.getInt(globalSectionIndex * STREAM_INDEX_BYTES_PER_SECTION + Integer.BYTES);
    }

    public ByteBuffer heightmapsDirectBuffer() {
        return this.heightmapsDirectBuf;
    }

    public boolean hasGpuHeightmaps() {
        return this.gpuHeightmapsValid;
    }

    public void setGpuHeightmapsValid(final boolean valid) {
        this.gpuHeightmapsValid = valid;
    }

    public int readNonEmptyCount(final int globalSectionIndex) {
        return Short.toUnsignedInt(this.metaDirectBuf.getShort(globalSectionIndex * META_BYTES_PER_SECTION));
    }

    public int readSectionMode(final int globalSectionIndex) {
        return Short.toUnsignedInt(this.metaDirectBuf.getShort(globalSectionIndex * META_BYTES_PER_SECTION + 2));
    }

    public boolean isUniform(final int globalSectionIndex) {
        return readSectionMode(globalSectionIndex) == MODE_UNIFORM;
    }

    public int readUniformCode(final int globalSectionIndex) {
        return Short.toUnsignedInt(this.metaDirectBuf.getShort(globalSectionIndex * META_BYTES_PER_SECTION + 4));
    }

    public int readFluidCount(final int globalSectionIndex) {
        return Short.toUnsignedInt(this.metaDirectBuf.getShort(globalSectionIndex * META_BYTES_PER_SECTION + 6));
    }

    public void ensureVramLightCapacity(final int batchCount, final int sectionCount) {
        final int required = Math.multiplyExact(batchCount, sectionCount);
        if (required > this.vramLightCapacitySections || this.vramSkyDirectBuf == null) {
            final int sections = Math.max(required, this.vramLightCapacitySections);
            this.vramSkyDirectBuf = ByteBuffer.allocateDirect(Math.multiplyExact(sections, 2048))
                .order(ByteOrder.LITTLE_ENDIAN);
            this.vramBlkDirectBuf = ByteBuffer.allocateDirect(Math.multiplyExact(sections, 2048))
                .order(ByteOrder.LITTLE_ENDIAN);
            this.vramLightFlagsDirectBuf = ByteBuffer.allocateDirect(sections)
                .order(ByteOrder.LITTLE_ENDIAN);
            this.vramLightCapacitySections = sections;
        }
    }

    public ByteBuffer vramSkyDirectBuffer() {
        return this.vramSkyDirectBuf;
    }

    public ByteBuffer vramBlkDirectBuffer() {
        return this.vramBlkDirectBuf;
    }

    public ByteBuffer vramLightFlagsDirectBuffer() {
        return this.vramLightFlagsDirectBuf;
    }

    public boolean hasVramLight() {
        return this.vramLightValid;
    }

    public void setVramLightValid(final boolean valid) {
        this.vramLightValid = valid;
    }

    public io.papermc.paper.spi.PaperWorldgenSpi.@org.jspecify.annotations.Nullable PrecomputedChunkLight extractVramPrecomputedLight(
        final int batchIndex,
        final int sectionCount,
        final int activeSections,
        final boolean hasBlockEmission
    ) {
        if (!this.vramLightValid || this.vramSkyDirectBuf == null || this.vramLightFlagsDirectBuf == null) {
            return null;
        }
        if (activeSections < 0 || activeSections > sectionCount) {
            return null;
        }
        if (activeSections == 0) {
            return new io.papermc.paper.spi.PaperWorldgenSpi.PrecomputedChunkLight(
                0, false, new byte[0], 0, new byte[0], 0, null, 0
            );
        }
        final int baseSec = batchIndex * sectionCount;
        final byte firstFlag = this.vramLightFlagsDirectBuf.get(baseSec);
        if ((firstFlag & io.papermc.paper.spi.PaperWorldgenSpi.LIGHT_FLAG_BOTTOM_LEAK) != 0) {
            return null;
        }
        final byte[] secFlags = new byte[activeSections];
        this.vramLightFlagsDirectBuf.get(baseSec, secFlags, 0, activeSections);
        final int nibbleBytes = activeSections * 2048;
        final byte[] skyNibbles = new byte[nibbleBytes];
        this.vramSkyDirectBuf.get(baseSec * 2048, skyNibbles, 0, nibbleBytes);
        final byte[] blkNibbles;
        if (hasBlockEmission && this.vramBlkDirectBuf != null) {
            blkNibbles = new byte[nibbleBytes];
            this.vramBlkDirectBuf.get(baseSec * 2048, blkNibbles, 0, nibbleBytes);
        } else {
            blkNibbles = null;
        }
        return new io.papermc.paper.spi.PaperWorldgenSpi.PrecomputedChunkLight(
            activeSections, hasBlockEmission, secFlags, 0, skyNibbles, 0, blkNibbles, 0
        );
    }
}
