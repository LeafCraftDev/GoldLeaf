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
