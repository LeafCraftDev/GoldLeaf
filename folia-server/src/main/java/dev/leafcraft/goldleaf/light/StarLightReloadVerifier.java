package dev.leafcraft.goldleaf.light;

import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Reload-border light skirt verifier extracted from {@code StarLightInterface} to keep the
 * Minecraft patch hunk compact ({@code goldleaf-ADR-001}).
 */
public final class StarLightReloadVerifier {

    private StarLightReloadVerifier() {
    }

    public static boolean verifyBorderSkirtSparse(
        final boolean hasSkyLight,
        final boolean hasBlockLight,
        final int minLightSection,
        final int minSection,
        final ChunkAccess center,
        final ChunkAccess neighbor,
        final int dirX,
        final int dirZ,
        final int lightSections
    ) {
        if (hasSkyLight && !verifyLayerSkirtSparse(minLightSection, minSection, center, neighbor, dirX, dirZ, lightSections, true)) {
            return false;
        }
        if (hasBlockLight && !verifyLayerSkirtSparse(minLightSection, minSection, center, neighbor, dirX, dirZ, lightSections, false)) {
            return false;
        }
        return true;
    }

    private static boolean verifyLayerSkirtSparse(
        final int minLightSection,
        final int minSection,
        final ChunkAccess center,
        final ChunkAccess neighbor,
        final int dirX,
        final int dirZ,
        final int lightSections,
        final boolean isSky
    ) {
        final SWMRNibbleArray[] centerNibbles = isSky ? center.paper$getSkyNibblesIfMaterialized() : center.paper$getBlockNibblesIfMaterialized();
        final SWMRNibbleArray[] neighNibbles = isSky ? neighbor.paper$getSkyNibblesIfMaterialized() : neighbor.paper$getBlockNibblesIfMaterialized();
        final ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi centerDesc = centerNibbles == null ? center.paper$getSparseDescriptor() : null;
        final ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi neighDesc = neighNibbles == null ? neighbor.paper$getSparseDescriptor() : null;
        if (centerNibbles == null && (centerDesc == null || !(isSky ? centerDesc.hasCompactSkyLight() : centerDesc.hasCompactBlockLight()))) {
            return false;
        }
        if (neighNibbles == null && (neighDesc == null || !(isSky ? neighDesc.hasCompactSkyLight() : neighDesc.hasCompactBlockLight()))) {
            return false;
        }
        final boolean alongX = dirX != 0;
        final int fixedCurr = alongX ? (dirX > 0 ? 15 : 0) : (dirZ > 0 ? 15 : 0);
        final int fixedNeigh = alongX ? (dirX > 0 ? 0 : 15) : (dirZ > 0 ? 0 : 15);
        final int centerSecCount = center.paper$getSectionCountRaw();
        final int neighSecCount = neighbor.paper$getSectionCountRaw();

        for (int sIdx = 0; sIdx < lightSections; sIdx++) {
            final SWMRNibbleArray currNibble = centerNibbles != null && sIdx < centerNibbles.length ? centerNibbles[sIdx] : null;
            final SWMRNibbleArray neighNibble = neighNibbles != null && sIdx < neighNibbles.length ? neighNibbles[sIdx] : null;
            final boolean currInit = currNibble != null
                ? currNibble.isInitialisedUpdating()
                : (centerDesc != null && centerDesc.isLightSectionInitialized(isSky, sIdx));
            final boolean neighInit = neighNibble != null
                ? neighNibble.isInitialisedUpdating()
                : (neighDesc != null && neighDesc.isLightSectionInitialized(isSky, sIdx));
            if (!currInit && !neighInit) {
                continue;
            }
            if (isSky && currInit && neighInit) {
                final boolean currFull = currNibble != null
                    ? (SWMRNibbleArray.isSharedFullBacking(currNibble) && !currNibble.isDirty())
                    : (centerDesc != null && centerDesc.isLightSectionUniformFull(true, sIdx));
                final boolean neighFull = neighNibble != null
                    ? (SWMRNibbleArray.isSharedFullBacking(neighNibble) && !neighNibble.isDirty())
                    : (neighDesc != null && neighDesc.isLightSectionUniformFull(true, sIdx));
                if (currFull && neighFull) {
                    continue;
                }
            }

            final int sectionY = minLightSection + sIdx;
            final int blockSecIdx = sectionY - minSection;
            final boolean currValidSec = blockSecIdx >= 0 && blockSecIdx < centerSecCount;
            final boolean neighValidSec = blockSecIdx >= 0 && blockSecIdx < neighSecCount;
            final boolean currEmpty = !currValidSec || center.paper$isSectionEmpty(blockSecIdx);
            final boolean neighEmpty = !neighValidSec || neighbor.paper$isSectionEmpty(blockSecIdx);
            final byte currHint = currValidSec ? center.paper$getLightOpacityHint(blockSecIdx) : LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
            final byte neighHint = neighValidSec ? neighbor.paper$getLightOpacityHint(blockSecIdx) : LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
            final boolean currAllOpaque = !currEmpty && currHint == LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING;
            final boolean neighAllOpaque = !neighEmpty && neighHint == LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING;
            final boolean currAllTransparent = currEmpty || currHint == LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
            final boolean neighAllTransparent = neighEmpty || neighHint == LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;

            for (int y = 0; y < 16; y++) {
                final int yShift = y << 8;
                for (int i = 0; i < 16; i++) {
                    final int currX = alongX ? fixedCurr : i;
                    final int currZ = alongX ? i : fixedCurr;
                    final int neighX = alongX ? fixedNeigh : i;
                    final int neighZ = alongX ? i : fixedNeigh;

                    final int currLevel = !currInit ? 0 : readLightCell(currNibble, centerDesc, isSky, sIdx, currX, y, currZ);
                    final int neighLevel = !neighInit ? 0 : readLightCell(neighNibble, neighDesc, isSky, sIdx, neighX, y, neighZ);
                    final int diff = currLevel - neighLevel;

                    if (diff > 1) {
                        if (!neighAllOpaque) {
                            if (neighAllTransparent) {
                                return false;
                            }
                            final BlockState ns = neighbor.paper$getBlockStateByIndex(blockSecIdx, neighX | (neighZ << 4) | yShift);
                            final int op = Math.max(1, ns.getLightDampening());
                            if (currLevel - op > neighLevel) {
                                return false;
                            }
                        }
                    } else if (diff < -1) {
                        if (!currAllOpaque) {
                            if (currAllTransparent) {
                                return false;
                            }
                            final BlockState cs = center.paper$getBlockStateByIndex(blockSecIdx, currX | (currZ << 4) | yShift);
                            final int op = Math.max(1, cs.getLightDampening());
                            if (neighLevel - op > currLevel) {
                                return false;
                            }
                        }
                    } else if (currLevel == 1 && neighLevel == 0) {
                        if (!hasInSectionDimSupportSparse(currNibble, centerDesc, center, blockSecIdx, currValidSec, currAllOpaque, currAllTransparent, sIdx, currX, y, currZ, -dirX, -dirZ, isSky)) {
                            return false;
                        }
                    } else if (neighLevel == 1 && currLevel == 0) {
                        if (!hasInSectionDimSupportSparse(neighNibble, neighDesc, neighbor, blockSecIdx, neighValidSec, neighAllOpaque, neighAllTransparent, sIdx, neighX, y, neighZ, dirX, dirZ, isSky)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static int readLightCell(
        final SWMRNibbleArray nibble,
        final ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi desc,
        final boolean isSky,
        final int sIdx,
        final int x,
        final int y,
        final int z
    ) {
        if (nibble != null) {
            return nibble.getUpdating(x | (z << 4) | (y << 8));
        }
        final int v = isSky ? desc.getSkyLightValue(sIdx, x, y, z) : desc.getBlockLightValue(sIdx, x, y, z);
        return Math.max(0, v);
    }

    private static boolean hasInSectionDimSupportSparse(
        final SWMRNibbleArray nibble,
        final ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi desc,
        final ChunkAccess chunk,
        final int blockSecIdx,
        final boolean validSec,
        final boolean allOpaque,
        final boolean allTransparent,
        final int sIdx,
        final int x,
        final int y,
        final int z,
        final int inwardX,
        final int inwardZ,
        final boolean isSky
    ) {
        if (readLightCell(nibble, desc, isSky, sIdx, x + inwardX, y, z + inwardZ) >= 2) {
            return true;
        }
        if (y > 0 && readLightCell(nibble, desc, isSky, sIdx, x, y - 1, z) >= 2) {
            return true;
        }
        if (y < 15 && readLightCell(nibble, desc, isSky, sIdx, x, y + 1, z) >= 2) {
            return true;
        }
        if (inwardX != 0) {
            if (z > 0 && readLightCell(nibble, desc, isSky, sIdx, x, y, z - 1) >= 2) {
                return true;
            }
            if (z < 15 && readLightCell(nibble, desc, isSky, sIdx, x, y, z + 1) >= 2) {
                return true;
            }
        } else {
            if (x > 0 && readLightCell(nibble, desc, isSky, sIdx, x - 1, y, z) >= 2) {
                return true;
            }
            if (x < 15 && readLightCell(nibble, desc, isSky, sIdx, x + 1, y, z) >= 2) {
                return true;
            }
        }
        if (!isSky && !allTransparent && !allOpaque && validSec) {
            return chunk.paper$getBlockStateByIndex(blockSecIdx, x | (z << 4) | (y << 8)).getLightEmission() >= 1;
        }
        return false;
    }

    public static boolean verifyBorderSkirt(
        final boolean hasSkyLight,
        final boolean hasBlockLight,
        final int minLightSection,
        final int minSection,
        final LevelChunkSection[] centerSections,
        final SWMRNibbleArray[] centerSky,
        final SWMRNibbleArray[] centerBlock,
        final ChunkAccess neighbor,
        final int dirX,
        final int dirZ,
        final int lightSections
    ) {
        if (!(neighbor instanceof StarlightChunk sc)) {
            return false;
        }
        final LevelChunkSection[] neighSections = neighbor.getSections();
        if (hasSkyLight) {
            final SWMRNibbleArray[] neighSky = sc.starlight$getSkyNibbles();
            if (neighSky == null || neighSky.length < lightSections) {
                return false;
            }
            if (!verifyLayerSkirt(
                minLightSection, minSection, centerSections, centerSky, neighSections, neighSky, dirX, dirZ, lightSections, true
            )) {
                return false;
            }
        }
        if (hasBlockLight) {
            final SWMRNibbleArray[] neighBlock = sc.starlight$getBlockNibbles();
            if (neighBlock == null || neighBlock.length < lightSections) {
                return false;
            }
            if (!verifyLayerSkirt(
                minLightSection, minSection, centerSections, centerBlock, neighSections, neighBlock, dirX, dirZ, lightSections, false
            )) {
                return false;
            }
        }
        return true;
    }

    private static boolean verifyLayerSkirt(
        final int minLightSection,
        final int minSection,
        final LevelChunkSection[] centerSections,
        final SWMRNibbleArray[] centerNibbles,
        final LevelChunkSection[] neighSections,
        final SWMRNibbleArray[] neighNibbles,
        final int dirX,
        final int dirZ,
        final int lightSections,
        final boolean isSky
    ) {
        final boolean alongX = dirX != 0;
        final int fixedCurr = alongX ? (dirX > 0 ? 15 : 0) : (dirZ > 0 ? 15 : 0);
        final int fixedNeigh = alongX ? (dirX > 0 ? 0 : 15) : (dirZ > 0 ? 0 : 15);

        for (int sIdx = 0; sIdx < lightSections; sIdx++) {
            final SWMRNibbleArray currNibble = centerNibbles[sIdx];
            final SWMRNibbleArray neighNibble = neighNibbles[sIdx];
            final boolean currInit = currNibble != null && currNibble.isInitialisedUpdating();
            final boolean neighInit = neighNibble != null && neighNibble.isInitialisedUpdating();
            if (!currInit && !neighInit) {
                continue;
            }
            if (isSky
                && currInit
                && neighInit
                && SWMRNibbleArray.isSharedFullBacking(currNibble)
                && !currNibble.isDirty()
                && SWMRNibbleArray.isSharedFullBacking(neighNibble)
                && !neighNibble.isDirty()) {
                continue;
            }

            final int sectionY = minLightSection + sIdx;
            final int blockSecIdx = sectionY - minSection;
            final LevelChunkSection currSection =
                (centerSections != null && blockSecIdx >= 0 && blockSecIdx < centerSections.length) ? centerSections[blockSecIdx] : null;
            final LevelChunkSection neighSection =
                (neighSections != null && blockSecIdx >= 0 && blockSecIdx < neighSections.length) ? neighSections[blockSecIdx] : null;

            final boolean currAllOpaque = currSection != null
                && !currSection.hasOnlyAir()
                && currSection.goldleaf$lightOpacityHint() == LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING;
            final boolean neighAllOpaque = neighSection != null
                && !neighSection.hasOnlyAir()
                && neighSection.goldleaf$lightOpacityHint() == LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING;
            final boolean currAllTransparent = currSection == null
                || currSection.hasOnlyAir()
                || currSection.goldleaf$lightOpacityHint() == LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
            final boolean neighAllTransparent = neighSection == null
                || neighSection.hasOnlyAir()
                || neighSection.goldleaf$lightOpacityHint() == LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;

            for (int y = 0; y < 16; y++) {
                final int yShift = y << 8;
                for (int i = 0; i < 16; i++) {
                    final int currX = alongX ? fixedCurr : i;
                    final int currZ = alongX ? i : fixedCurr;
                    final int neighX = alongX ? fixedNeigh : i;
                    final int neighZ = alongX ? i : fixedNeigh;

                    final int currIdx = currX | (currZ << 4) | yShift;
                    final int neighIdx = neighX | (neighZ << 4) | yShift;
                    final int currLevel = currInit ? currNibble.getUpdating(currIdx) : 0;
                    final int neighLevel = neighInit ? neighNibble.getUpdating(neighIdx) : 0;
                    final int diff = currLevel - neighLevel;

                    if (diff > 1) {
                        if (!neighAllOpaque) {
                            if (neighAllTransparent) {
                                return false;
                            }
                            final BlockState ns = neighSection.getBlockState(neighX, y, neighZ);
                            final int op = Math.max(1, ns.getLightDampening());
                            if (currLevel - op > neighLevel) {
                                return false;
                            }
                        }
                    } else if (diff < -1) {
                        if (!currAllOpaque) {
                            if (currAllTransparent) {
                                return false;
                            }
                            final BlockState cs = currSection.getBlockState(currX, y, currZ);
                            final int op = Math.max(1, cs.getLightDampening());
                            if (neighLevel - op > currLevel) {
                                return false;
                            }
                        }
                    } else if (currLevel == 1 && neighLevel == 0) {
                        if (!hasInSectionDimSupport(currNibble, currSection, currAllOpaque, currAllTransparent, currX, y, currZ, -dirX, -dirZ, isSky)) {
                            return false;
                        }
                    } else if (neighLevel == 1 && currLevel == 0) {
                        if (!hasInSectionDimSupport(neighNibble, neighSection, neighAllOpaque, neighAllTransparent, neighX, y, neighZ, dirX, dirZ, isSky)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static boolean hasInSectionDimSupport(
        final SWMRNibbleArray nibble,
        final LevelChunkSection section,
        final boolean allOpaque,
        final boolean allTransparent,
        final int x,
        final int y,
        final int z,
        final int inwardX,
        final int inwardZ,
        final boolean isSky
    ) {
        final int yShift = y << 8;
        if (nibble.getUpdating((x + inwardX) | ((z + inwardZ) << 4) | yShift) >= 2) {
            return true;
        }
        if (y > 0 && nibble.getUpdating(x | (z << 4) | ((y - 1) << 8)) >= 2) {
            return true;
        }
        if (y < 15 && nibble.getUpdating(x | (z << 4) | ((y + 1) << 8)) >= 2) {
            return true;
        }
        if (inwardX != 0) {
            if (z > 0 && nibble.getUpdating(x | ((z - 1) << 4) | yShift) >= 2) {
                return true;
            }
            if (z < 15 && nibble.getUpdating(x | ((z + 1) << 4) | yShift) >= 2) {
                return true;
            }
        } else {
            if (x > 0 && nibble.getUpdating((x - 1) | (z << 4) | yShift) >= 2) {
                return true;
            }
            if (x < 15 && nibble.getUpdating((x + 1) | (z << 4) | yShift) >= 2) {
                return true;
            }
        }
        if (!isSky && !allTransparent && !allOpaque && section != null) {
            return section.getBlockState(x, y, z).getLightEmission() >= 1;
        }
        return false;
    }
}
