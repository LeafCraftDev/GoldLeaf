package dev.leafcraft.goldleaf.compat;

import ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi;
import java.util.function.Predicate;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * Static heightmap update and empty-section-skipping downward scan helpers extracted out of
 * {@code LevelChunk} to keep the NMS patch footprint minimal ({@code goldleaf-ADR-001},
 * {@code goldleaf-ADR-044}, {@code REQ-GL-ARCH-003}, {@code S-001}).
 *
 * <p>Uses the O(1) 4-bit block-state heightmap mask ({@code BlockStateBase#goldleaf$getHeightmapMask})
 * to fuse updates across {@code MOTION_BLOCKING}, {@code MOTION_BLOCKING_NO_LEAVES},
 * {@code OCEAN_FLOOR}, and {@code WORLD_SURFACE} in a single downward pass while skipping empty
 * sections and honoring sparse {@code .lca} descriptors without materializing sections.</p>
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-044
 * @trace S-001, REQ-GL-ARCH-003
 */
public final class GoldLeafHeightmapHelper {

    private static final int BIT_WORLD_SURFACE = BlockBehaviour.BlockStateBase.GOLDLEAF_HM_WORLD_SURFACE;
    private static final int BIT_OCEAN_FLOOR = BlockBehaviour.BlockStateBase.GOLDLEAF_HM_OCEAN_FLOOR;
    private static final int BIT_MOTION_BLOCKING = BlockBehaviour.BlockStateBase.GOLDLEAF_HM_MOTION_BLOCKING;
    private static final int BIT_MOTION_BLOCKING_NO_LEAVES =
        BlockBehaviour.BlockStateBase.GOLDLEAF_HM_MOTION_BLOCKING_NO_LEAVES;

    private GoldLeafHeightmapHelper() {
    }

    /**
     * Fused 4-heightmap single-block update with empty-section and sparse-descriptor downward scan
     * ({@code S-001}).
     */
    public static void updateHeightmaps(
        final ChunkAccess chunk,
        final int localX,
        final int y,
        final int localZ,
        final BlockState state,
        final @Nullable Heightmap hmMb,
        final @Nullable Heightmap hmMbnl,
        final @Nullable Heightmap hmOf,
        final @Nullable Heightmap hmWs
    ) {
        final int idx = localX | (localZ << 4);
        final int mask = state.goldleaf$getHeightmapMask();
        int scanMask = 0;

        scanMask |= updateSingleFast(hmMb, idx, y, mask, BIT_MOTION_BLOCKING);
        scanMask |= updateSingleFast(hmMbnl, idx, y, mask, BIT_MOTION_BLOCKING_NO_LEAVES);
        scanMask |= updateSingleFast(hmOf, idx, y, mask, BIT_OCEAN_FLOOR);
        scanMask |= updateSingleFast(hmWs, idx, y, mask, BIT_WORLD_SURFACE);

        if (scanMask == 0) {
            return;
        }
        scanHeightmapsDownward(chunk, localX, y - 1, localZ, idx, scanMask, hmMb, hmMbnl, hmOf, hmWs);
    }

    /**
     * Updates all four chunk heightmaps across a local cuboid {@code [lxMin..lxMax] x [yMin..yMax] x [lzMin..lzMax]}
     * uniformly filled with {@code state} ({@code S-001}).
     */
    public static void updateHeightmapsCuboid(
        final ChunkAccess chunk,
        final @Nullable Heightmap hmMb,
        final @Nullable Heightmap hmMbnl,
        final @Nullable Heightmap hmOf,
        final @Nullable Heightmap hmWs,
        final int lxMin,
        final int lxMax,
        final int yMin,
        final int yMax,
        final int lzMin,
        final int lzMax,
        final BlockState state
    ) {
        updateSingleHeightmapCuboid(chunk, Heightmap.Types.MOTION_BLOCKING, hmMb, lxMin, lxMax, yMin, yMax, lzMin, lzMax, state);
        updateSingleHeightmapCuboid(chunk, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, hmMbnl, lxMin, lxMax, yMin, yMax, lzMin, lzMax, state);
        updateSingleHeightmapCuboid(chunk, Heightmap.Types.OCEAN_FLOOR, hmOf, lxMin, lxMax, yMin, yMax, lzMin, lzMax, state);
        updateSingleHeightmapCuboid(chunk, Heightmap.Types.WORLD_SURFACE, hmWs, lxMin, lxMax, yMin, yMax, lzMin, lzMax, state);
    }

    private static int updateSingleFast(
        final @Nullable Heightmap hm,
        final int idx,
        final int y,
        final int mask,
        final int bit
    ) {
        if (hm == null) {
            return 0;
        }
        final int fa = hm.goldleaf$getFirstAvailableByIndex(idx);
        if (y > fa - 2) {
            if ((mask & bit) != 0) {
                if (y >= fa) {
                    hm.goldleaf$setHeightByIndex(idx, y + 1);
                }
            } else if (fa - 1 == y) {
                return bit;
            }
        }
        return 0;
    }

    private static void applyHeightMask(
        final int hitMask,
        final int idx,
        final int newHeight,
        final @Nullable Heightmap hmMb,
        final @Nullable Heightmap hmMbnl,
        final @Nullable Heightmap hmOf,
        final @Nullable Heightmap hmWs
    ) {
        if ((hitMask & BIT_MOTION_BLOCKING) != 0 && hmMb != null) {
            hmMb.goldleaf$setHeightByIndex(idx, newHeight);
        }
        if ((hitMask & BIT_MOTION_BLOCKING_NO_LEAVES) != 0 && hmMbnl != null) {
            hmMbnl.goldleaf$setHeightByIndex(idx, newHeight);
        }
        if ((hitMask & BIT_OCEAN_FLOOR) != 0 && hmOf != null) {
            hmOf.goldleaf$setHeightByIndex(idx, newHeight);
        }
        if ((hitMask & BIT_WORLD_SURFACE) != 0 && hmWs != null) {
            hmWs.goldleaf$setHeightByIndex(idx, newHeight);
        }
    }

    private static void scanHeightmapsDownward(
        final ChunkAccess chunk,
        final int localX,
        final int startY,
        final int localZ,
        final int idx,
        int scanMask,
        final @Nullable Heightmap hmMb,
        final @Nullable Heightmap hmMbnl,
        final @Nullable Heightmap hmOf,
        final @Nullable Heightmap hmWs
    ) {
        final int minY = chunk.getMinY();
        final LevelChunkSection[] secs = chunk.getSections();
        final SparseLcaChunkDescriptorSpi desc = chunk.paper$getSparseDescriptor();
        final int xzBits = (localZ << 4) | localX;
        int cy = startY;
        while (cy >= minY && scanMask != 0) {
            final int secIdx = chunk.getSectionIndex(cy);
            final int secMinY = Math.max(minY, (cy >> 4) << 4);
            final LevelChunkSection sec = (secIdx >= 0 && secIdx < secs.length) ? secs[secIdx] : null;
            if (sec != null) {
                if (sec.hasOnlyAir()) {
                    cy = secMinY - 1;
                    continue;
                }
                for (int sy = cy; sy >= secMinY; sy--) {
                    final BlockState candidate = sec.getBlockState(localX, sy & 15, localZ);
                    final int hit = scanMask & candidate.goldleaf$getHeightmapMask();
                    if (hit != 0) {
                        applyHeightMask(hit, idx, sy + 1, hmMb, hmMbnl, hmOf, hmWs);
                        scanMask &= ~hit;
                        if (scanMask == 0) {
                            return;
                        }
                    }
                }
            } else if (desc != null) {
                if (desc.isSectionEmpty(secIdx)) {
                    cy = secMinY - 1;
                    continue;
                }
                final BlockState uniform = desc.getUniformState(secIdx);
                if (uniform != null) {
                    final int hit = scanMask & uniform.goldleaf$getHeightmapMask();
                    if (hit != 0) {
                        applyHeightMask(hit, idx, cy + 1, hmMb, hmMbnl, hmOf, hmWs);
                        scanMask &= ~hit;
                        if (scanMask == 0) {
                            return;
                        }
                    }
                    cy = secMinY - 1;
                    continue;
                }
                for (int sy = cy; sy >= secMinY; sy--) {
                    final BlockState candidate = desc.getBlockStateByIndex(secIdx, ((sy & 15) << 8) | xzBits);
                    final int hit = scanMask & candidate.goldleaf$getHeightmapMask();
                    if (hit != 0) {
                        applyHeightMask(hit, idx, sy + 1, hmMb, hmMbnl, hmOf, hmWs);
                        scanMask &= ~hit;
                        if (scanMask == 0) {
                            return;
                        }
                    }
                }
            }
            cy = secMinY - 1;
        }
        if (scanMask != 0) {
            applyHeightMask(scanMask, idx, minY, hmMb, hmMbnl, hmOf, hmWs);
        }
    }

    private static void updateSingleHeightmapCuboid(
        final ChunkAccess chunk,
        final Heightmap.Types type,
        final @Nullable Heightmap heightmap,
        final int lxMin,
        final int lxMax,
        final int yMin,
        final int yMax,
        final int lzMin,
        final int lzMax,
        final BlockState state
    ) {
        if (heightmap == null) {
            return;
        }
        final Predicate<BlockState> predicate = type.isOpaque();
        if (predicate.test(state)) {
            final int newHeight = yMax + 1;
            for (int lz = lzMin; lz <= lzMax; lz++) {
                for (int lx = lxMin; lx <= lxMax; lx++) {
                    if (yMax >= heightmap.getFirstAvailable(lx, lz)) {
                        heightmap.paper$setHeightBulk(lx, lz, newHeight);
                    }
                }
            }
            return;
        }
        final int minY = chunk.getMinY();
        final LevelChunkSection[] secs = chunk.getSections();
        for (int lz = lzMin; lz <= lzMax; lz++) {
            for (int lx = lxMin; lx <= lxMax; lx++) {
                final int highestTaken = heightmap.getFirstAvailable(lx, lz) - 1;
                if (highestTaken < yMin || highestTaken > yMax) {
                    continue;
                }
                int foundHeight = minY;
                int y = yMin - 1;
                while (y >= minY) {
                    final int secIdx = chunk.getSectionIndex(y);
                    final LevelChunkSection sec = (secIdx >= 0 && secIdx < secs.length) ? secs[secIdx] : null;
                    if (sec == null || sec.hasOnlyAir()) {
                        y = ((y >> 4) << 4) - 1;
                        continue;
                    }
                    final int secMinY = Math.max(minY, (y >> 4) << 4);
                    boolean found = false;
                    for (int sy = y; sy >= secMinY; sy--) {
                        if (predicate.test(sec.getBlockState(lx, sy & 15, lz))) {
                            foundHeight = sy + 1;
                            found = true;
                            break;
                        }
                    }
                    if (found) {
                        break;
                    }
                    y = secMinY - 1;
                }
                heightmap.paper$setHeightBulk(lx, lz, foundHeight);
            }
        }
    }
}
