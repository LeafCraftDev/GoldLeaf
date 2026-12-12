package dev.leafcraft.goldleaf.worldgen;

import io.github.dailystruggle.bytecode.transpile.OpenClBackendEmitter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import org.jspecify.annotations.Nullable;

/**
 * Flattens Mojang's 7D {@link Climate.RTree} into a contiguous {@code int32[]} buffer appended to
 * {@code gl_lut_spill} and emits the vanilla-exact {@code eval_biome_rtree_batch} OpenCL kernel.
 *
 * <p>Evaluating the 6 climate channels and traversing the exact 19-ary {@link Climate.RTree} in GPU
 * registers eliminates CPU R-tree traversal and shrinks biome DMA readback by {@code 24x}
 * ({@code 1 byte/quart} vs {@code 24 bytes/quart}).</p>
 *
 * @governedBy goldleaf-ADR-004, goldleaf-ADR-017, leafgen-ADR-008
 * @trace S-004
 */
public final class GpuBiomeRTree {

    public static final String RTREE_KERNEL_NAME = "eval_biome_rtree_batch";
    public static final String HALO_RTREE_KERNEL_NAME = "eval_biome_halo_rtree_batch";
    private static final int MAX_2D_BRIDGE_FLOATS = 16;
    private static final Pattern IDENT_PATTERN = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern DECL_PATTERN = Pattern.compile("^\\s*(?:const\\s+)?(float|int|long|uint|ulong|uchar|short|ushort)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern ASSIGN_PATTERN = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]*)\\s*(?:[+\\-*/%&|^]?=)(?!=)");
    private static final Set<String> C_KEYWORDS = Set.of(
        "const", "float", "int", "long", "uint", "ulong", "uchar", "short", "ushort", "void",
        "if", "else", "for", "while", "do", "return", "static", "inline", "restrict",
        "__global", "__local", "__constant", "__private", "true", "false"
    );
    public static final int WORDS_PER_NODE = 17;
    public static final int WORDS_PER_6D_NODE = 16;
    private static final int MAX_DEPTH_GROUPS = 8;
    public static final int MAX_PALETTE_SIZE = 256;
    private static final int MAX_STACK_DEPTH = 12;

    private GpuBiomeRTree() {
    }

    public record FlattenedRTree(
        int[] flatNodes,
        int nodeCount,
        Holder<Biome>[] biomePalette,
        int maxDepth,
        String digestSha256
    ) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof FlattenedRTree other)) {
                return false;
            }
            return this.nodeCount == other.nodeCount
                && this.maxDepth == other.maxDepth
                && Objects.equals(this.digestSha256, other.digestSha256)
                && Arrays.equals(this.flatNodes, other.flatNodes)
                && Arrays.equals(this.biomePalette, other.biomePalette);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.nodeCount, this.maxDepth, this.digestSha256);
            result = 31 * result + Arrays.hashCode(this.flatNodes);
            return 31 * result + Arrays.hashCode(this.biomePalette);
        }

        @Override
        public String toString() {
            return "FlattenedRTree[flatNodes=" + Arrays.toString(this.flatNodes)
                + ", nodeCount=" + this.nodeCount
                + ", biomePalette=" + Arrays.toString(this.biomePalette)
                + ", maxDepth=" + this.maxDepth
                + ", digestSha256=" + this.digestSha256 + "]";
        }
    }

    public record FusedBiomeRTreeProgram(
        OpenClBackendEmitter.DensityVolumeProgram program,
        FlattenedRTree rtree
    ) {
    }

    /**
     * Flattens {@code biomeSource}'s live {@link Climate.RTree} in breadth-first order so every
     * {@link Climate.RTree.SubTree}'s children occupy a contiguous range
     * {@code [firstChild .. firstChild + childCount - 1]} in exact vanilla child order.
     *
     * @return flattened R-tree, or {@code null} if ineligible (e.g. {@code > 256} biomes, depth
     *     {@code >= 12}, or bounds outside {@code int32})
     */
    @SuppressWarnings("unchecked")
    public static @Nullable FlattenedRTree flatten(final MultiNoiseBiomeSource biomeSource) {
        Objects.requireNonNull(biomeSource, "biomeSource");
        return flatten(biomeSource.goldleaf$parameters().goldleaf$index());
    }

    @SuppressWarnings("unchecked")
    public static @Nullable FlattenedRTree flatten(final Climate.RTree<Holder<Biome>> rtree) {
        Objects.requireNonNull(rtree, "rtree");
        final Climate.RTree.Node<Holder<Biome>> root = rtree.goldleaf$root();
        if (root == null) {
            return null;
        }

        final List<Climate.RTree.Node<Holder<Biome>>> orderedNodes = new ArrayList<>(1024);
        final List<Integer> firstChildList = new ArrayList<>(1024);
        final List<Integer> childCountList = new ArrayList<>(1024);
        final List<Integer> biomeIndexList = new ArrayList<>(1024);
        final List<Holder<Biome>> palette = new ArrayList<>(64);
        final Map<Holder<Biome>, Integer> paletteMap = new IdentityHashMap<>();

        final ArrayDeque<Climate.RTree.Node<Holder<Biome>>> queue = new ArrayDeque<>(1024);
        final ArrayDeque<Integer> depthQueue = new ArrayDeque<>(1024);
        queue.add(root);
        depthQueue.add(1);
        orderedNodes.add(root);
        firstChildList.add(0);
        childCountList.add(0);
        biomeIndexList.add(-1);

        int maxDepth = 1;
        int cursor = 0;
        while (!queue.isEmpty()) {
            final Climate.RTree.Node<Holder<Biome>> node = queue.poll();
            final int depth = depthQueue.poll();
            final int nodeIdx = cursor++;
            if (depth > maxDepth) {
                maxDepth = depth;
            }
            if (maxDepth >= MAX_STACK_DEPTH) {
                return null;
            }
            if (node instanceof Climate.RTree.Leaf<Holder<Biome>> leaf) {
                final Holder<Biome> biome = leaf.goldleaf$value();
                Integer idx = paletteMap.get(biome);
                if (idx == null) {
                    if (palette.size() >= MAX_PALETTE_SIZE) {
                        return null;
                    }
                    idx = palette.size();
                    palette.add(biome);
                    paletteMap.put(biome, idx);
                }
                firstChildList.set(nodeIdx, 0);
                childCountList.set(nodeIdx, 0);
                biomeIndexList.set(nodeIdx, idx);
            } else if (node instanceof Climate.RTree.SubTree<Holder<Biome>> sub) {
                final Climate.RTree.Node<Holder<Biome>>[] children = sub.goldleaf$children();
                final int firstChild = orderedNodes.size();
                firstChildList.set(nodeIdx, firstChild);
                childCountList.set(nodeIdx, children.length);
                biomeIndexList.set(nodeIdx, -1);
                for (final Climate.RTree.Node<Holder<Biome>> child : children) {
                    orderedNodes.add(child);
                    firstChildList.add(0);
                    childCountList.add(0);
                    biomeIndexList.add(-1);
                    queue.add(child);
                    depthQueue.add(depth + 1);
                }
            } else {
                return null;
            }
        }

        final int nodeCount = orderedNodes.size();
        final int[] flatNodes = new int[nodeCount * WORDS_PER_NODE];
        for (int i = 0; i < nodeCount; i++) {
            final Climate.Parameter[] params = orderedNodes.get(i).goldleaf$parameterSpace();
            if (params == null || params.length < 7) {
                return null;
            }
            final int base = i * WORDS_PER_NODE;
            for (int d = 0; d < 7; d++) {
                final long mn = params[d].min();
                final long mx = params[d].max();
                if (mn < Integer.MIN_VALUE || mn > Integer.MAX_VALUE || mx < Integer.MIN_VALUE || mx > Integer.MAX_VALUE) {
                    return null;
                }
                flatNodes[base + d] = (int) mn;
                flatNodes[base + 7 + d] = (int) mx;
            }
            flatNodes[base + 14] = firstChildList.get(i);
            flatNodes[base + 15] = childCountList.get(i);
            flatNodes[base + 16] = biomeIndexList.get(i);
        }

        final Holder<Biome>[] paletteArr = palette.toArray(new Holder[0]);
        final String digest = sha256IntArray(flatNodes);
        return new FlattenedRTree(flatNodes, nodeCount, paletteArr, maxDepth, digest);
    }

    /**
     * Transforms a 6-channel {@code eval_biome_climate6_batch} program into a fused
     * {@code eval_biome_rtree_batch} program that appends {@code rtree.flatNodes()} onto
     * {@code gl_lut_spill} and outputs {@code uchar} biome palette indices directly.
     */
    public static @Nullable FusedBiomeRTreeProgram buildFusedProgram(
        final OpenClBackendEmitter.DensityVolumeProgram climate6Program,
        final FlattenedRTree rtree
    ) {
        Objects.requireNonNull(climate6Program, "climate6Program");
        Objects.requireNonNull(rtree, "rtree");

        final String src = climate6Program.sourceCode();
        final int kernelIdx = src.indexOf("__kernel void eval_biome_climate6_batch(");
        if (kernelIdx < 0) {
            return null;
        }
        final String helperPrefix = src.substring(0, kernelIdx);
        final String kernelTail = src.substring(kernelIdx);

        final boolean usesSharedClimate6 = kernelTail.contains("gl_eval_biome_climate6(bx, by, bz, gl_ch, gl_lut_spill);");
        final String[] exprs = new String[6];
        if (!usesSharedClimate6) {
            for (int c = 0; c < 6; c++) {
                final String marker = "out_values[out_base + " + c + "] = ";
                final int mIdx = kernelTail.indexOf(marker);
                if (mIdx < 0) {
                    return null;
                }
                final int exprStart = mIdx + marker.length();
                final int semiIdx = kernelTail.indexOf(';', exprStart);
                if (semiIdx < 0) {
                    return null;
                }
                exprs[c] = kernelTail.substring(exprStart, semiIdx).trim();
            }
        }

        final Climate2DSplit split2d = usesSharedClimate6 ? trySplitClimate6For2DHoisting(helperPrefix) : null;
        final DepthGroupedRTree depthGrouped = (split2d != null && split2d.onlyDepthVariesWithY())
            ? buildDepthGroupedRTree(rtree)
            : null;

        final int[] origSpill = climate6Program.spilledLutWords();
        final int rtreeBaseWord = origSpill.length;
        final int[] rtreePayload = depthGrouped != null ? depthGrouped.flatNodes6D() : rtree.flatNodes();
        final int[] combinedSpill = Arrays.copyOf(origSpill, rtreeBaseWord + rtreePayload.length);
        System.arraycopy(rtreePayload, 0, combinedSpill, rtreeBaseWord, rtreePayload.length);

        final StringBuilder sb = new StringBuilder(helperPrefix.length() + 8192);
        sb.append(helperPrefix);
        if (split2d != null) {
            emitClimate2DHelpers(sb, split2d);
        }
        if (depthGrouped != null) {
            emitDepthGroupedRTreeHelpers(sb, rtreeBaseWord, depthGrouped);
        } else {
            emitRTreeLookupHelpers(sb, rtreeBaseWord);
        }

        sb.append("__kernel void ").append(RTREE_KERNEL_NAME).append("(\n");
        sb.append("    __global uchar* restrict out_biomes,\n");
        sb.append("    __global const int4* restrict batch_origins,\n");
        sb.append("    const int batch_count,\n");
        sb.append("    const int size_x,\n");
        sb.append("    const int size_y,\n");
        sb.append("    const int size_z,\n");
        sb.append("    const int step_x,\n");
        sb.append("    const int step_y,\n");
        sb.append("    const int step_z,\n");
        sb.append("    __global const int* restrict gl_lut_spill)\n");
        sb.append("{\n");
        final long[] depthExtremes = computeLeafDepthExtremes(rtree);
        final long dMin = depthExtremes[0];
        final long dMax = depthExtremes[1];
        if (split2d != null) {
            // 2D climate hoisting: evaluate y-invariant channels once per (bx, bz) column slice
            sb.append("    const int y_splits = (size_y >= 4) ? 4 : 1;\n");
            sb.append("    const int cols_per_chunk = size_x * size_z;\n");
            sb.append("    const int col_total = batch_count * cols_per_chunk;\n");
            sb.append("    const int active_threads = col_total * y_splits;\n");
            sb.append("    const int gid = (int)get_global_id(0);\n");
            sb.append("    if (gid >= active_threads) {\n");
            sb.append("        return;\n");
            sb.append("    }\n");
            sb.append("    const int col_global = gid / y_splits;\n");
            sb.append("    const int y_lane = gid - col_global * y_splits;\n");
            sb.append("    const int batch_idx = col_global / cols_per_chunk;\n");
            sb.append("    const int col_idx = col_global - batch_idx * cols_per_chunk;\n");
            sb.append("    const int lz = col_idx / size_x;\n");
            sb.append("    const int lx = col_idx - lz * size_x;\n");
            sb.append("    const int4 orig = batch_origins[batch_idx];\n");
            sb.append("    const int bx = orig.x + lx * step_x;\n");
            sb.append("    const int bz = orig.z + lz * step_z;\n");
            sb.append("    float gl_bridge[").append(Math.max(1, split2d.bridgeVars().size())).append("];\n");
            sb.append("    gl_eval_biome_climate6_2d(bx, bz, gl_bridge, gl_lut_spill);\n");
            sb.append("    const int col_out_base = batch_idx * (cols_per_chunk * size_y) + col_idx * size_y;\n");
            if (depthGrouped != null) {
                final int gCount = depthGrouped.groupCount();
                sb.append("    float gl_ch0[6];\n");
                sb.append("    gl_eval_biome_climate6_y(orig.y, gl_bridge, gl_ch0, gl_lut_spill);\n");
                sb.append("    const long t0 = (long)(gl_ch0[0] * 10000.0f);\n");
                sb.append("    const long t1 = (long)(gl_ch0[1] * 10000.0f);\n");
                sb.append("    const long t2 = (long)(gl_ch0[2] * 10000.0f);\n");
                sb.append("    const long t3 = (long)(gl_ch0[3] * 10000.0f);\n");
                sb.append("    const long t5 = (long)(gl_ch0[5] * 10000.0f);\n");
                sb.append("    long g_dist[").append(gCount).append("];\n");
                sb.append("    int g_ord[").append(gCount).append("];\n");
                sb.append("    uchar g_bid[").append(gCount).append("];\n");
                for (int g = 0; g < gCount; g++) {
                    sb.append("    g_dist[").append(g).append("] = gl_rtree6d_lookup(GL_DG_BASE[").append(g)
                        .append("], t0, t1, t2, t3, t5, gl_lut_spill, &g_ord[").append(g).append("], &g_bid[").append(g).append("]);\n");
                }
                sb.append("    for (int ly = y_lane; ly < size_y; ly += y_splits) {\n");
                if (gCount == 1) {
                    sb.append("        out_biomes[col_out_base + ly] = g_bid[0];\n");
                } else {
                    sb.append("        const int by = orig.y + ly * step_y;\n");
                    sb.append("        float gl_ch[6];\n");
                    sb.append("        gl_eval_biome_climate6_y(by, gl_bridge, gl_ch, gl_lut_spill);\n");
                    sb.append("        const long t4 = (long)(gl_ch[4] * 10000.0f);\n");
                    sb.append("        long best_d = 0x7FFFFFFFFFFFFFFFL;\n");
                    sb.append("        int best_ord = 0x7FFFFFFF;\n");
                    sb.append("        uchar bid = g_bid[0];\n");
                    sb.append("        for (int g = 0; g < ").append(gCount).append("; g++) {\n");
                    sb.append("            const long a = t4 - GL_DG_MAX4[g];\n");
                    sb.append("            const long b = GL_DG_MIN4[g] - t4;\n");
                    sb.append("            const long dd = a > 0L ? a : (b > 0L ? b : 0L);\n");
                    sb.append("            const long d = g_dist[g] + dd * dd;\n");
                    sb.append("            const int ord = g_ord[g];\n");
                    sb.append("            if (d < best_d || (d == best_d && ord < best_ord)) {\n");
                    sb.append("                best_d = d; best_ord = ord; bid = g_bid[g];\n");
                    sb.append("            }\n");
                    sb.append("        }\n");
                    sb.append("        out_biomes[col_out_base + ly] = bid;\n");
                }
                sb.append("    }\n");
            } else if (split2d.onlyDepthVariesWithY()) {
                sb.append("    float gl_ch0[6];\n");
                sb.append("    gl_eval_biome_climate6_y(orig.y, gl_bridge, gl_ch0, gl_lut_spill);\n");
                sb.append("    const long t0 = (long)(gl_ch0[0] * 10000.0f);\n");
                sb.append("    const long t1 = (long)(gl_ch0[1] * 10000.0f);\n");
                sb.append("    const long t2 = (long)(gl_ch0[2] * 10000.0f);\n");
                sb.append("    const long t3 = (long)(gl_ch0[3] * 10000.0f);\n");
                sb.append("    const long t5 = (long)(gl_ch0[5] * 10000.0f);\n");
                sb.append("    const long d_min = ").append(dMin).append("L;\n");
                sb.append("    const long d_max = ").append(dMax).append("L;\n");
                sb.append("    int dmin_res = 0;\n");
                sb.append("    int dmax_res = 0;\n");
                sb.append("    if (size_y >= 8) {\n");
                sb.append("        dmin_res = gl_rtree_lookup_biome_ex(t0, t1, t2, t3, d_min, t5, d_min, d_max, gl_lut_spill);\n");
                sb.append("        dmax_res = gl_rtree_lookup_biome_ex(t0, t1, t2, t3, d_max, t5, d_min, d_max, gl_lut_spill);\n");
                sb.append("    }\n");
                sb.append("    for (int ly = y_lane; ly < size_y; ly += y_splits) {\n");
                sb.append("        const int by = orig.y + ly * step_y;\n");
                sb.append("        float gl_ch[6];\n");
                sb.append("        gl_eval_biome_climate6_y(by, gl_bridge, gl_ch, gl_lut_spill);\n");
                sb.append("        const long t4 = (long)(gl_ch[4] * 10000.0f);\n");
                sb.append("        uchar bid;\n");
                sb.append("        if (t4 <= d_min && (dmin_res & 256) != 0) {\n");
                sb.append("            bid = (uchar)(dmin_res & 0xFF);\n");
                sb.append("        } else if (t4 >= d_max && (dmax_res & 512) != 0) {\n");
                sb.append("            bid = (uchar)(dmax_res & 0xFF);\n");
                sb.append("        } else {\n");
                sb.append("            bid = gl_rtree_lookup_biome(t0, t1, t2, t3, t4, t5, gl_lut_spill);\n");
                sb.append("        }\n");
                sb.append("        out_biomes[col_out_base + ly] = bid;\n");
                sb.append("    }\n");
            } else {
                sb.append("    for (int ly = y_lane; ly < size_y; ly += y_splits) {\n");
                sb.append("        const int by = orig.y + ly * step_y;\n");
                sb.append("        float gl_ch[6];\n");
                sb.append("        gl_eval_biome_climate6_y(by, gl_bridge, gl_ch, gl_lut_spill);\n");
                sb.append("        const long t0 = (long)(gl_ch[0] * 10000.0f);\n");
                sb.append("        const long t1 = (long)(gl_ch[1] * 10000.0f);\n");
                sb.append("        const long t2 = (long)(gl_ch[2] * 10000.0f);\n");
                sb.append("        const long t3 = (long)(gl_ch[3] * 10000.0f);\n");
                sb.append("        const long t4 = (long)(gl_ch[4] * 10000.0f);\n");
                sb.append("        const long t5 = (long)(gl_ch[5] * 10000.0f);\n");
                sb.append("        out_biomes[col_out_base + ly] = gl_rtree_lookup_biome(t0, t1, t2, t3, t4, t5, gl_lut_spill);\n");
                sb.append("    }\n");
            }
        } else {
            sb.append("    const int gid = (int)get_global_id(0);\n");
            sb.append("    const int volume_size = size_x * size_y * size_z;\n");
            sb.append("    const int total_voxels = batch_count * volume_size;\n");
            sb.append("    if (gid >= total_voxels) {\n");
            sb.append("        return;\n");
            sb.append("    }\n");
            sb.append("    const int batch_idx = gid / volume_size;\n");
            sb.append("    const int voxel_idx = gid - batch_idx * volume_size;\n");
            sb.append("    const int col_idx = voxel_idx / size_y;\n");
            sb.append("    const int ly = voxel_idx - col_idx * size_y;\n");
            sb.append("    const int lz = col_idx / size_x;\n");
            sb.append("    const int lx = col_idx - lz * size_x;\n");
            sb.append("    const int4 orig = batch_origins[batch_idx];\n");
            sb.append("    const int bx = orig.x + lx * step_x;\n");
            sb.append("    const int by = orig.y + ly * step_y;\n");
            sb.append("    const int bz = orig.z + lz * step_z;\n");
            if (usesSharedClimate6) {
                sb.append("    float gl_ch[6];\n");
                sb.append("    gl_eval_biome_climate6(bx, by, bz, gl_ch, gl_lut_spill);\n");
                sb.append("    const float f0 = gl_ch[0];\n");
                sb.append("    const float f1 = gl_ch[1];\n");
                sb.append("    const float f2 = gl_ch[2];\n");
                sb.append("    const float f3 = gl_ch[3];\n");
                sb.append("    const float f4 = gl_ch[4];\n");
                sb.append("    const float f5 = gl_ch[5];\n");
            } else {
                sb.append("    const float f0 = ").append(exprs[0]).append(";\n");
                sb.append("    const float f1 = ").append(exprs[1]).append(";\n");
                sb.append("    const float f2 = ").append(exprs[2]).append(";\n");
                sb.append("    const float f3 = ").append(exprs[3]).append(";\n");
                sb.append("    const float f4 = ").append(exprs[4]).append(";\n");
                sb.append("    const float f5 = ").append(exprs[5]).append(";\n");
            }
            sb.append("    const long t0 = (long)(f0 * 10000.0f);\n");
            sb.append("    const long t1 = (long)(f1 * 10000.0f);\n");
            sb.append("    const long t2 = (long)(f2 * 10000.0f);\n");
            sb.append("    const long t3 = (long)(f3 * 10000.0f);\n");
            sb.append("    const long t4 = (long)(f4 * 10000.0f);\n");
            sb.append("    const long t5 = (long)(f5 * 10000.0f);\n");
            sb.append("    out_biomes[gid] = gl_rtree_lookup_biome(t0, t1, t2, t3, t4, t5, gl_lut_spill);\n");
        }
        sb.append("}\n");

        final String fusedSource = sb.toString();
        final String digest = sha256String(
            climate6Program.kernelDigestSha256()
                + (depthGrouped != null ? ":rtree_v4_dg:" : (split2d != null ? ":rtree_v3_2d:" : ":rtree_v3_3d:"))
                + rtree.digestSha256()
        );
        final OpenClBackendEmitter.DensityVolumeProgram prog = new OpenClBackendEmitter.DensityVolumeProgram(
            RTREE_KERNEL_NAME,
            fusedSource,
            digest,
            combinedSpill,
            climate6Program.usedConstantBytes(),
            climate6Program.spilledLutCount() + 1,
            climate6Program.deduplicatedLutCount()
        );
        return new FusedBiomeRTreeProgram(prog, rtree);
    }

    /**
     * Emits Stage 0 {@code eval_biome_halo_rtree_batch} for {@code VramStageProgram}: computes
     * the {@code 6x(4*sections)x6} surface-indexed biome halo directly in VRAM and optionally emits
     * the {@code 4x(4*sections)x4} R-Tree-indexed core biome array for {@code generateBiomes} in
     * the same GPU wave (1 workgroup of 64 threads per chunk; 2D channels hoisted once per column
     * into {@code __local} memory when {@code y}-invariant).
     */
    public static @Nullable FusedBiomeRTreeProgram buildFusedHaloProgram(
        final OpenClBackendEmitter.DensityVolumeProgram climate6Program,
        final FlattenedRTree rtree,
        final byte[] rtreeToSurfBiomeMap
    ) {
        Objects.requireNonNull(climate6Program, "climate6Program");
        Objects.requireNonNull(rtree, "rtree");
        Objects.requireNonNull(rtreeToSurfBiomeMap, "rtreeToSurfBiomeMap");
        if (rtreeToSurfBiomeMap.length < rtree.biomePalette().length) {
            return null;
        }

        final String src = climate6Program.sourceCode();
        final int kernelIdx = src.indexOf("__kernel void eval_biome_climate6_batch(");
        if (kernelIdx < 0) {
            return null;
        }
        final String helperPrefix = src.substring(0, kernelIdx);
        final String kernelTail = src.substring(kernelIdx);
        if (!kernelTail.contains("gl_eval_biome_climate6(bx, by, bz, gl_ch, gl_lut_spill);")) {
            return null;
        }

        final Climate2DSplit split2d = trySplitClimate6For2DHoisting(helperPrefix);
        final DepthGroupedRTree depthGrouped = (split2d != null && split2d.onlyDepthVariesWithY())
            ? buildDepthGroupedRTree(rtree)
            : null;
        final int[] origSpill = climate6Program.spilledLutWords();
        final int rtreeBaseWord = origSpill.length;
        final int[] rtreePayload = depthGrouped != null ? depthGrouped.flatNodes6D() : rtree.flatNodes();
        final int[] combinedSpill = Arrays.copyOf(origSpill, rtreeBaseWord + rtreePayload.length);
        System.arraycopy(rtreePayload, 0, combinedSpill, rtreeBaseWord, rtreePayload.length);

        final StringBuilder sb = new StringBuilder(helperPrefix.length() + 8192);
        sb.append(helperPrefix);
        if (split2d != null) {
            emitClimate2DHelpers(sb, split2d);
        }
        if (depthGrouped != null) {
            emitDepthGroupedRTreeHelpers(sb, rtreeBaseWord, depthGrouped);
        } else {
            emitRTreeLookupHelpers(sb, rtreeBaseWord);
        }

        sb.append("__constant uchar GL_RTREE_TO_SURF[256] = {");
        for (int i = 0; i < 256; i++) {
            if (i > 0) {
                sb.append(',');
            }
            final int mapped = i < rtreeToSurfBiomeMap.length ? (rtreeToSurfBiomeMap[i] & 0xFF) : 0;
            sb.append(mapped);
        }
        sb.append("};\n\n");

        sb.append("__kernel void ").append(HALO_RTREE_KERNEL_NAME).append("(\n");
        sb.append("    __global uchar* restrict out_biomes_halo,\n");
        sb.append("    __global uchar* restrict out_core_biomes,\n");
        sb.append("    __global const int4* restrict batch_origins,\n");
        sb.append("    const int batch_count,\n");
        sb.append("    const int q_size_y,\n");
        sb.append("    const int write_core,\n");
        sb.append("    __global const int* restrict gl_lut_spill)\n");
        final long[] depthExtremes = computeLeafDepthExtremes(rtree);
        final long dMin = depthExtremes[0];
        final long dMax = depthExtremes[1];
        sb.append("{\n");
        sb.append("    const int wg_id = (int)get_group_id(0);\n");
        sb.append("    const int batch_idx = wg_id >> 1;\n");
        sb.append("    const int half_id = wg_id & 1;\n");
        sb.append("    const int tid = (int)get_local_id(0);\n");
        sb.append("    if (batch_idx >= batch_count) {\n");
        sb.append("        return;\n");
        sb.append("    }\n");
        sb.append("    const int4 orig = batch_origins[batch_idx];\n");
        sb.append("    const int halo_chunk_base = batch_idx * 36 * q_size_y;\n");
        sb.append("    const int core_chunk_base = batch_idx * 16 * q_size_y;\n");
        sb.append("    const int col_start = half_id * 18;\n");
        sb.append("    const int total_half = 18 * q_size_y;\n");
        if (split2d != null) {
            final int k = Math.max(1, split2d.bridgeVars().size());
            sb.append("    __local float l_bridge[").append(18 * k).append("];\n");
            if (depthGrouped != null) {
                final int gCount = depthGrouped.groupCount();
                sb.append("    __local long l_t0[18];\n");
                sb.append("    __local long l_t1[18];\n");
                sb.append("    __local long l_t2[18];\n");
                sb.append("    __local long l_t3[18];\n");
                sb.append("    __local long l_t5[18];\n");
                sb.append("    __local long l_g_dist[").append(18 * gCount).append("];\n");
                sb.append("    __local int l_g_ord[").append(18 * gCount).append("];\n");
                sb.append("    __local uchar l_g_bid[").append(18 * gCount).append("];\n");
                sb.append("    if (tid < 18) {\n");
                sb.append("        const int col = col_start + tid;\n");
                sb.append("        const int hz = col / 6;\n");
                sb.append("        const int hx = col - hz * 6;\n");
                sb.append("        const int bx = orig.x + (hx - 1) * 4;\n");
                sb.append("        const int bz = orig.z + (hz - 1) * 4;\n");
                sb.append("        float my_bridge[").append(k).append("];\n");
                sb.append("        gl_eval_biome_climate6_2d(bx, bz, my_bridge, gl_lut_spill);\n");
                sb.append("        const int b_off = tid * ").append(k).append(";\n");
                for (int i = 0; i < k; i++) {
                    sb.append("        l_bridge[b_off + ").append(i).append("] = my_bridge[").append(i).append("];\n");
                }
                sb.append("        float gl_ch0[6];\n");
                sb.append("        gl_eval_biome_climate6_y(orig.y, my_bridge, gl_ch0, gl_lut_spill);\n");
                sb.append("        l_t0[tid] = (long)(gl_ch0[0] * 10000.0f);\n");
                sb.append("        l_t1[tid] = (long)(gl_ch0[1] * 10000.0f);\n");
                sb.append("        l_t2[tid] = (long)(gl_ch0[2] * 10000.0f);\n");
                sb.append("        l_t3[tid] = (long)(gl_ch0[3] * 10000.0f);\n");
                sb.append("        l_t5[tid] = (long)(gl_ch0[5] * 10000.0f);\n");
                sb.append("    }\n");
                sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
                sb.append("    for (int gt = tid; gt < ").append(18 * gCount).append("; gt += 64) {\n");
                sb.append("        const int g = gt / 18;\n");
                sb.append("        const int c = gt - g * 18;\n");
                sb.append("        int ord_v = 0x7FFFFFFF;\n");
                sb.append("        uchar bid_v = 0;\n");
                sb.append("        const long d_v = gl_rtree6d_lookup(GL_DG_BASE[g], l_t0[c], l_t1[c], l_t2[c], l_t3[c], l_t5[c], gl_lut_spill, &ord_v, &bid_v);\n");
                sb.append("        const int slot_i = c * ").append(gCount).append(" + g;\n");
                sb.append("        l_g_dist[slot_i] = d_v;\n");
                sb.append("        l_g_ord[slot_i] = ord_v;\n");
                sb.append("        l_g_bid[slot_i] = bid_v;\n");
                sb.append("    }\n");
                sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
                sb.append("    for (int idx = tid; idx < total_half; idx += 64) {\n");
                sb.append("        const int local_col = idx / q_size_y;\n");
                sb.append("        const int hy = idx - local_col * q_size_y;\n");
                sb.append("        const int col = col_start + local_col;\n");
                sb.append("        const int hz = col / 6;\n");
                sb.append("        const int hx = col - hz * 6;\n");
                if (gCount == 1) {
                    sb.append("        const uchar bid = l_g_bid[local_col];\n");
                } else {
                    sb.append("        const int by = orig.y + hy * 4;\n");
                    sb.append("        const int b_off = local_col * ").append(k).append(";\n");
                    sb.append("        float br[").append(k).append("];\n");
                    for (int i = 0; i < k; i++) {
                        sb.append("        br[").append(i).append("] = l_bridge[b_off + ").append(i).append("];\n");
                    }
                    sb.append("        float gl_ch[6];\n");
                    sb.append("        gl_eval_biome_climate6_y(by, br, gl_ch, gl_lut_spill);\n");
                    sb.append("        const long t4 = (long)(gl_ch[4] * 10000.0f);\n");
                    sb.append("        const int g_base = local_col * ").append(gCount).append(";\n");
                    sb.append("        long best_d = 0x7FFFFFFFFFFFFFFFL;\n");
                    sb.append("        int best_ord = 0x7FFFFFFF;\n");
                    sb.append("        uchar bid = l_g_bid[g_base];\n");
                    sb.append("        for (int g = 0; g < ").append(gCount).append("; g++) {\n");
                    sb.append("            const long a = t4 - GL_DG_MAX4[g];\n");
                    sb.append("            const long b = GL_DG_MIN4[g] - t4;\n");
                    sb.append("            const long dd = a > 0L ? a : (b > 0L ? b : 0L);\n");
                    sb.append("            const long d = l_g_dist[g_base + g] + dd * dd;\n");
                    sb.append("            const int ord = l_g_ord[g_base + g];\n");
                    sb.append("            if (d < best_d || (d == best_d && ord < best_ord)) {\n");
                    sb.append("                best_d = d; best_ord = ord; bid = l_g_bid[g_base + g];\n");
                    sb.append("            }\n");
                    sb.append("        }\n");
                }
                sb.append("        out_biomes_halo[halo_chunk_base + col * q_size_y + hy] = GL_RTREE_TO_SURF[bid];\n");
                sb.append("        if (write_core != 0 && hx >= 1 && hx <= 4 && hz >= 1 && hz <= 4) {\n");
                sb.append("            const int lx = hx - 1;\n");
                sb.append("            const int lz = hz - 1;\n");
                sb.append("            out_core_biomes[core_chunk_base + (lx + lz * 4) * q_size_y + hy] = bid;\n");
                sb.append("        }\n");
                sb.append("    }\n");
            } else if (split2d.onlyDepthVariesWithY()) {
                sb.append("    __local long l_t0[18];\n");
                sb.append("    __local long l_t1[18];\n");
                sb.append("    __local long l_t2[18];\n");
                sb.append("    __local long l_t3[18];\n");
                sb.append("    __local long l_t5[18];\n");
                sb.append("    __local int l_dmin_res[18];\n");
                sb.append("    __local int l_dmax_res[18];\n");
                sb.append("    const long d_min = ").append(dMin).append("L;\n");
                sb.append("    const long d_max = ").append(dMax).append("L;\n");
                sb.append("    if (tid < 18) {\n");
                sb.append("        const int col = col_start + tid;\n");
                sb.append("        const int hz = col / 6;\n");
                sb.append("        const int hx = col - hz * 6;\n");
                sb.append("        const int bx = orig.x + (hx - 1) * 4;\n");
                sb.append("        const int bz = orig.z + (hz - 1) * 4;\n");
                sb.append("        float my_bridge[").append(k).append("];\n");
                sb.append("        gl_eval_biome_climate6_2d(bx, bz, my_bridge, gl_lut_spill);\n");
                sb.append("        const int b_off = tid * ").append(k).append(";\n");
                for (int i = 0; i < k; i++) {
                    sb.append("        l_bridge[b_off + ").append(i).append("] = my_bridge[").append(i).append("];\n");
                }
                sb.append("        float gl_ch0[6];\n");
                sb.append("        gl_eval_biome_climate6_y(orig.y, my_bridge, gl_ch0, gl_lut_spill);\n");
                sb.append("        l_t0[tid] = (long)(gl_ch0[0] * 10000.0f);\n");
                sb.append("        l_t1[tid] = (long)(gl_ch0[1] * 10000.0f);\n");
                sb.append("        l_t2[tid] = (long)(gl_ch0[2] * 10000.0f);\n");
                sb.append("        l_t3[tid] = (long)(gl_ch0[3] * 10000.0f);\n");
                sb.append("        l_t5[tid] = (long)(gl_ch0[5] * 10000.0f);\n");
                sb.append("    }\n");
                sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
                sb.append("    if (tid < 18) {\n");
                sb.append("        l_dmin_res[tid] = gl_rtree_lookup_biome_ex(l_t0[tid], l_t1[tid], l_t2[tid], l_t3[tid], d_min, l_t5[tid], d_min, d_max, gl_lut_spill);\n");
                sb.append("    } else if (tid >= 32 && tid < 50) {\n");
                sb.append("        const int c = tid - 32;\n");
                sb.append("        l_dmax_res[c] = gl_rtree_lookup_biome_ex(l_t0[c], l_t1[c], l_t2[c], l_t3[c], d_max, l_t5[c], d_min, d_max, gl_lut_spill);\n");
                sb.append("    }\n");
                sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
                sb.append("    for (int idx = tid; idx < total_half; idx += 64) {\n");
                sb.append("        const int local_col = idx / q_size_y;\n");
                sb.append("        const int hy = idx - local_col * q_size_y;\n");
                sb.append("        const int col = col_start + local_col;\n");
                sb.append("        const int hz = col / 6;\n");
                sb.append("        const int hx = col - hz * 6;\n");
                sb.append("        const int by = orig.y + hy * 4;\n");
                sb.append("        const int b_off = local_col * ").append(k).append(";\n");
                sb.append("        float br[").append(k).append("];\n");
                for (int i = 0; i < k; i++) {
                    sb.append("        br[").append(i).append("] = l_bridge[b_off + ").append(i).append("];\n");
                }
                sb.append("        float gl_ch[6];\n");
                sb.append("        gl_eval_biome_climate6_y(by, br, gl_ch, gl_lut_spill);\n");
                sb.append("        const long t4 = (long)(gl_ch[4] * 10000.0f);\n");
                sb.append("        const int dmin_r = l_dmin_res[local_col];\n");
                sb.append("        const int dmax_r = l_dmax_res[local_col];\n");
                sb.append("        uchar bid;\n");
                sb.append("        if (t4 <= d_min && (dmin_r & 256) != 0) {\n");
                sb.append("            bid = (uchar)(dmin_r & 0xFF);\n");
                sb.append("        } else if (t4 >= d_max && (dmax_r & 512) != 0) {\n");
                sb.append("            bid = (uchar)(dmax_r & 0xFF);\n");
                sb.append("        } else {\n");
                sb.append("            bid = gl_rtree_lookup_biome(l_t0[local_col], l_t1[local_col], l_t2[local_col], l_t3[local_col], t4, l_t5[local_col], gl_lut_spill);\n");
                sb.append("        }\n");
                sb.append("        out_biomes_halo[halo_chunk_base + col * q_size_y + hy] = GL_RTREE_TO_SURF[bid];\n");
                sb.append("        if (write_core != 0 && hx >= 1 && hx <= 4 && hz >= 1 && hz <= 4) {\n");
                sb.append("            const int lx = hx - 1;\n");
                sb.append("            const int lz = hz - 1;\n");
                sb.append("            out_core_biomes[core_chunk_base + (lx + lz * 4) * q_size_y + hy] = bid;\n");
                sb.append("        }\n");
                sb.append("    }\n");
            } else {
                sb.append("    if (tid < 18) {\n");
                sb.append("        const int col = col_start + tid;\n");
                sb.append("        const int hz = col / 6;\n");
                sb.append("        const int hx = col - hz * 6;\n");
                sb.append("        const int bx = orig.x + (hx - 1) * 4;\n");
                sb.append("        const int bz = orig.z + (hz - 1) * 4;\n");
                sb.append("        float my_bridge[").append(k).append("];\n");
                sb.append("        gl_eval_biome_climate6_2d(bx, bz, my_bridge, gl_lut_spill);\n");
                sb.append("        const int b_off = tid * ").append(k).append(";\n");
                for (int i = 0; i < k; i++) {
                    sb.append("        l_bridge[b_off + ").append(i).append("] = my_bridge[").append(i).append("];\n");
                }
                sb.append("    }\n");
                sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
                sb.append("    for (int idx = tid; idx < total_half; idx += 64) {\n");
                sb.append("        const int local_col = idx / q_size_y;\n");
                sb.append("        const int hy = idx - local_col * q_size_y;\n");
                sb.append("        const int col = col_start + local_col;\n");
                sb.append("        const int hz = col / 6;\n");
                sb.append("        const int hx = col - hz * 6;\n");
                sb.append("        const int by = orig.y + hy * 4;\n");
                sb.append("        const int b_off = local_col * ").append(k).append(";\n");
                sb.append("        float br[").append(k).append("];\n");
                for (int i = 0; i < k; i++) {
                    sb.append("        br[").append(i).append("] = l_bridge[b_off + ").append(i).append("];\n");
                }
                sb.append("        float gl_ch[6];\n");
                sb.append("        gl_eval_biome_climate6_y(by, br, gl_ch, gl_lut_spill);\n");
                sb.append("        const uchar bid = gl_rtree_lookup_biome(\n");
                sb.append("            (long)(gl_ch[0] * 10000.0f), (long)(gl_ch[1] * 10000.0f), (long)(gl_ch[2] * 10000.0f),\n");
                sb.append("            (long)(gl_ch[3] * 10000.0f), (long)(gl_ch[4] * 10000.0f), (long)(gl_ch[5] * 10000.0f),\n");
                sb.append("            gl_lut_spill);\n");
                sb.append("        out_biomes_halo[halo_chunk_base + col * q_size_y + hy] = GL_RTREE_TO_SURF[bid];\n");
                sb.append("        if (write_core != 0 && hx >= 1 && hx <= 4 && hz >= 1 && hz <= 4) {\n");
                sb.append("            const int lx = hx - 1;\n");
                sb.append("            const int lz = hz - 1;\n");
                sb.append("            out_core_biomes[core_chunk_base + (lx + lz * 4) * q_size_y + hy] = bid;\n");
                sb.append("        }\n");
                sb.append("    }\n");
            }
        } else {
            sb.append("    for (int idx = tid; idx < total_half; idx += 64) {\n");
            sb.append("        const int local_col = idx / q_size_y;\n");
            sb.append("        const int hy = idx - local_col * q_size_y;\n");
            sb.append("        const int col = col_start + local_col;\n");
            sb.append("        const int hz = col / 6;\n");
            sb.append("        const int hx = col - hz * 6;\n");
            sb.append("        const int bx = orig.x + (hx - 1) * 4;\n");
            sb.append("        const int by = orig.y + hy * 4;\n");
            sb.append("        const int bz = orig.z + (hz - 1) * 4;\n");
            sb.append("        float gl_ch[6];\n");
            sb.append("        gl_eval_biome_climate6(bx, by, bz, gl_ch, gl_lut_spill);\n");
            sb.append("        const uchar bid = gl_rtree_lookup_biome(\n");
            sb.append("            (long)(gl_ch[0] * 10000.0f), (long)(gl_ch[1] * 10000.0f), (long)(gl_ch[2] * 10000.0f),\n");
            sb.append("            (long)(gl_ch[3] * 10000.0f), (long)(gl_ch[4] * 10000.0f), (long)(gl_ch[5] * 10000.0f),\n");
            sb.append("            gl_lut_spill);\n");
            sb.append("        out_biomes_halo[halo_chunk_base + col * q_size_y + hy] = GL_RTREE_TO_SURF[bid];\n");
            sb.append("        if (write_core != 0 && hx >= 1 && hx <= 4 && hz >= 1 && hz <= 4) {\n");
            sb.append("            const int lx = hx - 1;\n");
            sb.append("            const int lz = hz - 1;\n");
            sb.append("            out_core_biomes[core_chunk_base + (lx + lz * 4) * q_size_y + hy] = bid;\n");
            sb.append("        }\n");
            sb.append("    }\n");
        }
        sb.append("}\n");

        final StringBuilder mapHashInput = new StringBuilder(512);
        for (int i = 0; i < rtree.biomePalette().length; i++) {
            mapHashInput.append(rtreeToSurfBiomeMap[i] & 0xFF).append(',');
        }
        final String digest = sha256String(
            climate6Program.kernelDigestSha256()
                + (depthGrouped != null ? ":rtree_halo_v4_dg:" : (split2d != null ? ":rtree_halo_v3_2d:" : ":rtree_halo_v3_3d:"))
                + rtree.digestSha256()
                + ":"
                + mapHashInput
        );
        final OpenClBackendEmitter.DensityVolumeProgram prog = new OpenClBackendEmitter.DensityVolumeProgram(
            HALO_RTREE_KERNEL_NAME,
            sb.toString(),
            digest,
            combinedSpill,
            climate6Program.usedConstantBytes(),
            climate6Program.spilledLutCount() + 1,
            climate6Program.deduplicatedLutCount()
        );
        return new FusedBiomeRTreeProgram(prog, rtree);
    }

    private static void emitRTreeLookupHelpers(final StringBuilder sb, final int rtreeBaseWord) {
        sb.append("static inline long gl_rtree_node_dist(\n");
        sb.append("    __global const int* restrict node,\n");
        sb.append("    const long t0, const long t1, const long t2,\n");
        sb.append("    const long t3, const long t4, const long t5,\n");
        sb.append("    const long max_dist)\n");
        sb.append("{\n");
        sb.append("    long a, b, d, sum;\n");
        sb.append("    a = t0 - (long)node[7];  b = (long)node[0] - t0; d = a > 0L ? a : (b > 0L ? b : 0L); sum = d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t1 - (long)node[8];  b = (long)node[1] - t1; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t2 - (long)node[9];  b = (long)node[2] - t2; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t3 - (long)node[10]; b = (long)node[3] - t3; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t4 - (long)node[11]; b = (long)node[4] - t4; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t5 - (long)node[12]; b = (long)node[5] - t5; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = -(long)node[13];     b = (long)node[6];      d = a > 0L ? a : (b > 0L ? b : 0L); return sum + d * d;\n");
        sb.append("}\n\n");

        sb.append("static inline uchar gl_rtree_lookup_biome(\n");
        sb.append("    const long t0, const long t1, const long t2,\n");
        sb.append("    const long t3, const long t4, const long t5,\n");
        sb.append("    __global const int* restrict gl_lut_spill)\n");
        sb.append("{\n");
        sb.append("    const int rtree_base = ").append(rtreeBaseWord).append(";\n");
        sb.append("    __global const int* root = gl_lut_spill + rtree_base;\n");
        sb.append("    if (root[15] == 0) {\n");
        sb.append("        return (uchar)(root[16] & 0xFF);\n");
        sb.append("    }\n");
        sb.append("    long best_dist = 0x7FFFFFFFFFFFFFFFL;\n");
        sb.append("    int best_biome = 0;\n");
        sb.append("    int stack_child[").append(MAX_STACK_DEPTH).append("];\n");
        sb.append("    int stack_end[").append(MAX_STACK_DEPTH).append("];\n");
        sb.append("    int sp = 0;\n");
        sb.append("    stack_child[0] = root[14];\n");
        sb.append("    stack_end[0] = root[14] + root[15];\n");
        sb.append("    while (sp >= 0) {\n");
        sb.append("        int c = stack_child[sp];\n");
        sb.append("        if (c >= stack_end[sp]) {\n");
        sb.append("            sp--;\n");
        sb.append("            continue;\n");
        sb.append("        }\n");
        sb.append("        stack_child[sp] = c + 1;\n");
        sb.append("        __global const int* child = gl_lut_spill + rtree_base + c * ").append(WORDS_PER_NODE).append(";\n");
        sb.append("        long d = gl_rtree_node_dist(child, t0, t1, t2, t3, t4, t5, best_dist);\n");
        sb.append("        if (d >= best_dist) {\n");
        sb.append("            continue;\n");
        sb.append("        }\n");
        sb.append("        int child_count = child[15];\n");
        sb.append("        if (child_count == 0) {\n");
        sb.append("            best_dist = d;\n");
        sb.append("            best_biome = child[16];\n");
        sb.append("            if (d == 0L) {\n");
        sb.append("                return (uchar)(best_biome & 0xFF);\n");
        sb.append("            }\n");
        sb.append("        } else if (sp + 1 < ").append(MAX_STACK_DEPTH).append(") {\n");
        sb.append("            sp++;\n");
        sb.append("            stack_child[sp] = child[14];\n");
        sb.append("            stack_end[sp] = child[14] + child_count;\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    return (uchar)(best_biome & 0xFF);\n");
        sb.append("}\n\n");

        sb.append("static inline int gl_rtree_lookup_biome_ex(\n");
        sb.append("    const long t0, const long t1, const long t2,\n");
        sb.append("    const long t3, const long t4, const long t5,\n");
        sb.append("    const long d_min, const long d_max,\n");
        sb.append("    __global const int* restrict gl_lut_spill)\n");
        sb.append("{\n");
        sb.append("    const int rtree_base = ").append(rtreeBaseWord).append(";\n");
        sb.append("    __global const int* root = gl_lut_spill + rtree_base;\n");
        sb.append("    if (root[15] == 0) {\n");
        sb.append("        return (root[16] & 0xFF) | (((long)root[4] == d_min ? 1 : 0) << 8) | (((long)root[11] == d_max ? 1 : 0) << 9);\n");
        sb.append("    }\n");
        sb.append("    long best_dist = 0x7FFFFFFFFFFFFFFFL;\n");
        sb.append("    int best_biome = 0;\n");
        sb.append("    long best_min4 = 0x7FFFFFFFFFFFFFFFL;\n");
        sb.append("    long best_max4 = -0x7FFFFFFFFFFFFFFFL;\n");
        sb.append("    int stack_child[").append(MAX_STACK_DEPTH).append("];\n");
        sb.append("    int stack_end[").append(MAX_STACK_DEPTH).append("];\n");
        sb.append("    int sp = 0;\n");
        sb.append("    stack_child[0] = root[14];\n");
        sb.append("    stack_end[0] = root[14] + root[15];\n");
        sb.append("    while (sp >= 0) {\n");
        sb.append("        int c = stack_child[sp];\n");
        sb.append("        if (c >= stack_end[sp]) {\n");
        sb.append("            sp--;\n");
        sb.append("            continue;\n");
        sb.append("        }\n");
        sb.append("        stack_child[sp] = c + 1;\n");
        sb.append("        __global const int* child = gl_lut_spill + rtree_base + c * ").append(WORDS_PER_NODE).append(";\n");
        sb.append("        long d = gl_rtree_node_dist(child, t0, t1, t2, t3, t4, t5, best_dist);\n");
        sb.append("        if (d >= best_dist) {\n");
        sb.append("            continue;\n");
        sb.append("        }\n");
        sb.append("        int child_count = child[15];\n");
        sb.append("        if (child_count == 0) {\n");
        sb.append("            best_dist = d;\n");
        sb.append("            best_biome = child[16];\n");
        sb.append("            best_min4 = (long)child[4];\n");
        sb.append("            best_max4 = (long)child[11];\n");
        sb.append("            if (d == 0L) {\n");
        sb.append("                return (best_biome & 0xFF) | ((best_min4 == d_min ? 1 : 0) << 8) | ((best_max4 == d_max ? 1 : 0) << 9);\n");
        sb.append("            }\n");
        sb.append("        } else if (sp + 1 < ").append(MAX_STACK_DEPTH).append(") {\n");
        sb.append("            sp++;\n");
        sb.append("            stack_child[sp] = child[14];\n");
        sb.append("            stack_end[sp] = child[14] + child_count;\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    return (best_biome & 0xFF) | ((best_min4 == d_min ? 1 : 0) << 8) | ((best_max4 == d_max ? 1 : 0) << 9);\n");
        sb.append("}\n\n");
    }

    record DepthGroupedRTree(
        int groupCount,
        long[] min4,
        long[] max4,
        int[] groupRootOffsets,
        int[] flatNodes6D
    ) {
        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof DepthGroupedRTree other
                && this.groupCount == other.groupCount
                && Arrays.equals(this.min4, other.min4)
                && Arrays.equals(this.max4, other.max4)
                && Arrays.equals(this.groupRootOffsets, other.groupRootOffsets)
                && Arrays.equals(this.flatNodes6D, other.flatNodes6D));
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(this.groupCount);
            result = 31 * result + Arrays.hashCode(this.min4);
            result = 31 * result + Arrays.hashCode(this.max4);
            result = 31 * result + Arrays.hashCode(this.groupRootOffsets);
            return 31 * result + Arrays.hashCode(this.flatNodes6D);
        }

        @Override
        public String toString() {
            return "DepthGroupedRTree[groupCount=" + this.groupCount
                + ", min4=" + Arrays.toString(this.min4)
                + ", max4=" + Arrays.toString(this.max4)
                + ", groupRootOffsets=" + Arrays.toString(this.groupRootOffsets)
                + ", flatNodes6D=" + Arrays.toString(this.flatNodes6D) + "]";
        }
    }

    private static final class PrunedNode6D {
        final int[] min6; // dims 0,1,2,3,5,6
        final int[] max6; // dims 0,1,2,3,5,6
        final @Nullable List<PrunedNode6D> children;
        final int biomeId;
        final int dfsOrder;

        PrunedNode6D(final int[] min6, final int[] max6, final @Nullable List<PrunedNode6D> children, final int biomeId, final int dfsOrder) {
            this.min6 = min6;
            this.max6 = max6;
            this.children = children;
            this.biomeId = biomeId;
            this.dfsOrder = dfsOrder;
        }
    }

    // flattenPruned6D returns int @Nullable [] when node limits are exceeded.
    @SuppressWarnings("java:S2583")
    static @Nullable DepthGroupedRTree buildDepthGroupedRTree(final FlattenedRTree rtree) {
        final int[] nodes = rtree.flatNodes();
        final int count = rtree.nodeCount();
        if (count <= 0) {
            return null;
        }
        final int[] leafDfsOrder = new int[count];
        Arrays.fill(leafDfsOrder, -1);
        final LinkedHashMap<Long, Integer> groupMap = new LinkedHashMap<>();
        final int[] nextOrder = new int[] {0};
        collectLeafDepthGroupsDfs(nodes, 0, leafDfsOrder, nextOrder, groupMap);
        final int gCount = groupMap.size();
        if (gCount <= 0 || gCount > MAX_DEPTH_GROUPS) {
            return null;
        }

        final long[] min4Arr = new long[gCount];
        final long[] max4Arr = new long[gCount];
        for (final Map.Entry<Long, Integer> e : groupMap.entrySet()) {
            final long key = e.getKey();
            final int g = e.getValue();
            min4Arr[g] = (int) (key >>> 32);
            max4Arr[g] = (int) key;
        }

        final int[] groupRootOffsets = new int[gCount];
        final List<int[]> groupFlatArrays = new ArrayList<>(gCount);
        int totalWords = 0;
        for (int g = 0; g < gCount; g++) {
            final PrunedNode6D prunedRoot = pruneForDepthGroup(nodes, 0, leafDfsOrder, (int) min4Arr[g], (int) max4Arr[g]);
            if (prunedRoot == null) {
                return null;
            }
            final int[] flatG = flattenPruned6D(prunedRoot);
            if (flatG == null) {
                return null;
            }
            groupRootOffsets[g] = totalWords;
            groupFlatArrays.add(flatG);
            totalWords += flatG.length;
        }

        final int[] combined6D = new int[totalWords];
        int pos = 0;
        for (final int[] flatG : groupFlatArrays) {
            System.arraycopy(flatG, 0, combined6D, pos, flatG.length);
            pos += flatG.length;
        }
        return new DepthGroupedRTree(gCount, min4Arr, max4Arr, groupRootOffsets, combined6D);
    }

    private static void collectLeafDepthGroupsDfs(
        final int[] nodes,
        final int nodeIdx,
        final int[] leafDfsOrder,
        final int[] nextOrder,
        final LinkedHashMap<Long, Integer> groupMap
    ) {
        final int base = nodeIdx * WORDS_PER_NODE;
        final int childCount = nodes[base + 15];
        if (childCount == 0) {
            leafDfsOrder[nodeIdx] = nextOrder[0]++;
            final long key = (((long) nodes[base + 4]) << 32) | (nodes[base + 11] & 0xFFFFFFFFL);
            groupMap.computeIfAbsent(key, ignored -> groupMap.size());
            return;
        }
        final int firstChild = nodes[base + 14];
        for (int i = 0; i < childCount; i++) {
            collectLeafDepthGroupsDfs(nodes, firstChild + i, leafDfsOrder, nextOrder, groupMap);
        }
    }

    private static @Nullable PrunedNode6D pruneForDepthGroup(
        final int[] nodes,
        final int nodeIdx,
        final int[] leafDfsOrder,
        final int targetMin4,
        final int targetMax4
    ) {
        final int base = nodeIdx * WORDS_PER_NODE;
        final int childCount = nodes[base + 15];
        if (childCount == 0) {
            if (nodes[base + 4] != targetMin4 || nodes[base + 11] != targetMax4) {
                return null;
            }
            final int[] min6 = new int[] {
                nodes[base], nodes[base + 1], nodes[base + 2], nodes[base + 3], nodes[base + 5], nodes[base + 6]
            };
            final int[] max6 = new int[] {
                nodes[base + 7], nodes[base + 8], nodes[base + 9], nodes[base + 10], nodes[base + 12], nodes[base + 13]
            };
            return new PrunedNode6D(min6, max6, null, nodes[base + 16], leafDfsOrder[nodeIdx]);
        }
        final int firstChild = nodes[base + 14];
        List<PrunedNode6D> kept = null;
        for (int i = 0; i < childCount; i++) {
            final PrunedNode6D child = pruneForDepthGroup(nodes, firstChild + i, leafDfsOrder, targetMin4, targetMax4);
            if (child != null) {
                if (kept == null) {
                    kept = new ArrayList<>(childCount);
                }
                kept.add(child);
            }
        }
        if (kept == null) {
            return null;
        }
        if (kept.size() == 1) {
            return kept.get(0);
        }
        final int[] min6 = new int[] {
            Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE
        };
        final int[] max6 = new int[] {
            Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE
        };
        for (final PrunedNode6D c : kept) {
            for (int d = 0; d < 6; d++) {
                if (c.min6[d] < min6[d]) min6[d] = c.min6[d];
                if (c.max6[d] > max6[d]) max6[d] = c.max6[d];
            }
        }
        return new PrunedNode6D(min6, max6, kept, 0, -1);
    }

    private static int @Nullable [] flattenPruned6D(final PrunedNode6D root) {
        final List<PrunedNode6D> ordered = new ArrayList<>(256);
        final List<Integer> firstChilds = new ArrayList<>(256);
        final List<Integer> childCounts = new ArrayList<>(256);
        final ArrayDeque<Integer> queue = new ArrayDeque<>(256);
        ordered.add(root);
        firstChilds.add(0);
        childCounts.add(0);
        queue.add(0);
        while (!queue.isEmpty()) {
            final int idx = queue.poll();
            final PrunedNode6D node = ordered.get(idx);
            if (node.children != null) {
                final int fc = ordered.size();
                firstChilds.set(idx, fc);
                childCounts.set(idx, node.children.size());
                for (final PrunedNode6D c : node.children) {
                    final int ci = ordered.size();
                    ordered.add(c);
                    firstChilds.add(0);
                    childCounts.add(0);
                    queue.add(ci);
                }
            }
        }
        final int n = ordered.size();
        final int[] flat = new int[n * WORDS_PER_6D_NODE];
        for (int i = 0; i < n; i++) {
            final PrunedNode6D node = ordered.get(i);
            final int b = i * WORDS_PER_6D_NODE;
            for (int d = 0; d < 6; d++) {
                flat[b + d] = node.min6[d];
                flat[b + 6 + d] = node.max6[d];
            }
            flat[b + 12] = firstChilds.get(i);
            flat[b + 13] = childCounts.get(i);
            flat[b + 14] = node.biomeId;
            flat[b + 15] = node.dfsOrder;
        }
        return flat;
    }

    private static void emitDepthGroupedRTreeHelpers(
        final StringBuilder sb,
        final int rtreeBaseWord,
        final DepthGroupedRTree dg
    ) {
        final int gCount = dg.groupCount();
        sb.append("__constant int GL_DG_BASE[").append(gCount).append("] = {");
        for (int g = 0; g < gCount; g++) {
            if (g > 0) sb.append(",");
            sb.append(rtreeBaseWord + dg.groupRootOffsets()[g]);
        }
        sb.append("};\n");
        sb.append("__constant long GL_DG_MIN4[").append(gCount).append("] = {");
        for (int g = 0; g < gCount; g++) {
            if (g > 0) sb.append(",");
            sb.append(dg.min4()[g]).append("L");
        }
        sb.append("};\n");
        sb.append("__constant long GL_DG_MAX4[").append(gCount).append("] = {");
        for (int g = 0; g < gCount; g++) {
            if (g > 0) sb.append(",");
            sb.append(dg.max4()[g]).append("L");
        }
        sb.append("};\n\n");

        sb.append("static inline long gl_rtree6d_node_dist(\n");
        sb.append("    __global const int* restrict node,\n");
        sb.append("    const long t0, const long t1, const long t2,\n");
        sb.append("    const long t3, const long t5,\n");
        sb.append("    const long max_dist)\n");
        sb.append("{\n");
        sb.append("    long a, b, d, sum;\n");
        sb.append("    a = t0 - (long)node[6];  b = (long)node[0] - t0; d = a > 0L ? a : (b > 0L ? b : 0L); sum = d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t1 - (long)node[7];  b = (long)node[1] - t1; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t2 - (long)node[8];  b = (long)node[2] - t2; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t3 - (long)node[9];  b = (long)node[3] - t3; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = t5 - (long)node[10]; b = (long)node[4] - t5; d = a > 0L ? a : (b > 0L ? b : 0L); sum += d * d; if (sum >= max_dist) return sum;\n");
        sb.append("    a = -(long)node[11];     b = (long)node[5];      d = a > 0L ? a : (b > 0L ? b : 0L); return sum + d * d;\n");
        sb.append("}\n\n");

        sb.append("static inline long gl_rtree6d_lookup(\n");
        sb.append("    const int group_base,\n");
        sb.append("    const long t0, const long t1, const long t2,\n");
        sb.append("    const long t3, const long t5,\n");
        sb.append("    __global const int* restrict gl_lut_spill,\n");
        sb.append("    int* out_ord,\n");
        sb.append("    uchar* out_bid)\n");
        sb.append("{\n");
        sb.append("    __global const int* root = gl_lut_spill + group_base;\n");
        sb.append("    if (root[13] == 0) {\n");
        sb.append("        *out_ord = root[15];\n");
        sb.append("        *out_bid = (uchar)(root[14] & 0xFF);\n");
        sb.append("        return gl_rtree6d_node_dist(root, t0, t1, t2, t3, t5, 0x7FFFFFFFFFFFFFFFL);\n");
        sb.append("    }\n");
        sb.append("    long best_dist = 0x7FFFFFFFFFFFFFFFL;\n");
        sb.append("    int best_biome = 0;\n");
        sb.append("    int best_ord = 0x7FFFFFFF;\n");
        sb.append("    int stack_child[").append(MAX_STACK_DEPTH).append("];\n");
        sb.append("    int stack_end[").append(MAX_STACK_DEPTH).append("];\n");
        sb.append("    int sp = 0;\n");
        sb.append("    stack_child[0] = root[12];\n");
        sb.append("    stack_end[0] = root[12] + root[13];\n");
        sb.append("    while (sp >= 0) {\n");
        sb.append("        int c = stack_child[sp];\n");
        sb.append("        if (c >= stack_end[sp]) {\n");
        sb.append("            sp--;\n");
        sb.append("            continue;\n");
        sb.append("        }\n");
        sb.append("        stack_child[sp] = c + 1;\n");
        sb.append("        __global const int* child = gl_lut_spill + group_base + c * ").append(WORDS_PER_6D_NODE).append(";\n");
        sb.append("        long d = gl_rtree6d_node_dist(child, t0, t1, t2, t3, t5, best_dist);\n");
        sb.append("        if (d >= best_dist) {\n");
        sb.append("            continue;\n");
        sb.append("        }\n");
        sb.append("        int child_count = child[13];\n");
        sb.append("        if (child_count == 0) {\n");
        sb.append("            best_dist = d;\n");
        sb.append("            best_biome = child[14];\n");
        sb.append("            best_ord = child[15];\n");
        sb.append("            if (d == 0L) {\n");
        sb.append("                *out_ord = best_ord;\n");
        sb.append("                *out_bid = (uchar)(best_biome & 0xFF);\n");
        sb.append("                return 0L;\n");
        sb.append("            }\n");
        sb.append("        } else if (sp + 1 < ").append(MAX_STACK_DEPTH).append(") {\n");
        sb.append("            sp++;\n");
        sb.append("            stack_child[sp] = child[12];\n");
        sb.append("            stack_end[sp] = child[12] + child_count;\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    *out_ord = best_ord;\n");
        sb.append("    *out_bid = (uchar)(best_biome & 0xFF);\n");
        sb.append("    return best_dist;\n");
        sb.append("}\n\n");

        sb.append("static inline uchar gl_rtree_lookup_biome(\n");
        sb.append("    const long t0, const long t1, const long t2,\n");
        sb.append("    const long t3, const long t4, const long t5,\n");
        sb.append("    __global const int* restrict gl_lut_spill)\n");
        sb.append("{\n");
        sb.append("    long best_d = 0x7FFFFFFFFFFFFFFFL;\n");
        sb.append("    int best_ord = 0x7FFFFFFF;\n");
        sb.append("    uchar bid = 0;\n");
        sb.append("    for (int g = 0; g < ").append(gCount).append("; g++) {\n");
        sb.append("        const long a = t4 - GL_DG_MAX4[g];\n");
        sb.append("        const long b = GL_DG_MIN4[g] - t4;\n");
        sb.append("        const long dd = a > 0L ? a : (b > 0L ? b : 0L);\n");
        sb.append("        const long d_depth = dd * dd;\n");
        sb.append("        if (d_depth > best_d) continue;\n");
        sb.append("        int ord_v = 0x7FFFFFFF;\n");
        sb.append("        uchar bid_v = 0;\n");
        sb.append("        const long d6 = gl_rtree6d_lookup(GL_DG_BASE[g], t0, t1, t2, t3, t5, gl_lut_spill, &ord_v, &bid_v);\n");
        sb.append("        const long d = d6 + d_depth;\n");
        sb.append("        if (d < best_d || (d == best_d && ord_v < best_ord)) {\n");
        sb.append("            best_d = d; best_ord = ord_v; bid = bid_v;\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    return bid;\n");
        sb.append("}\n\n");
    }

    private static long[] computeLeafDepthExtremes(final FlattenedRTree rtree) {
        final int[] nodes = rtree.flatNodes();
        final int count = rtree.nodeCount();
        long dMin = Long.MAX_VALUE;
        long dMax = Long.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            final int base = i * WORDS_PER_NODE;
            if (nodes[base + 15] == 0) {
                final long min4 = nodes[base + 4];
                final long max4 = nodes[base + 11];
                if (min4 < dMin) {
                    dMin = min4;
                }
                if (max4 > dMax) {
                    dMax = max4;
                }
            }
        }
        if (dMin > dMax) {
            return new long[] {0L, 0L};
        }
        return new long[] {dMin, dMax};
    }

    private record TopStmt(String text, Set<String> reads, Set<String> writes, Map<String, String> declTypes) {
    }

    record Climate2DSplit(
        String xParam,
        String yParam,
        String zParam,
        String[] chVars,
        List<String> stmts2D,
        List<String> stmtsY,
        List<String> bridgeVars,
        boolean onlyDepthVariesWithY
    ) {
        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof Climate2DSplit other
                && Objects.equals(this.xParam, other.xParam)
                && Objects.equals(this.yParam, other.yParam)
                && Objects.equals(this.zParam, other.zParam)
                && Arrays.equals(this.chVars, other.chVars)
                && Objects.equals(this.stmts2D, other.stmts2D)
                && Objects.equals(this.stmtsY, other.stmtsY)
                && Objects.equals(this.bridgeVars, other.bridgeVars)
                && this.onlyDepthVariesWithY == other.onlyDepthVariesWithY);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.xParam,
                this.yParam,
                this.zParam,
                this.stmts2D,
                this.stmtsY,
                this.bridgeVars,
                this.onlyDepthVariesWithY
            );
            return 31 * result + Arrays.hashCode(this.chVars);
        }

        @Override
        public String toString() {
            return "Climate2DSplit[xParam=" + this.xParam
                + ", yParam=" + this.yParam
                + ", zParam=" + this.zParam
                + ", chVars=" + Arrays.toString(this.chVars)
                + ", stmts2D=" + this.stmts2D
                + ", stmtsY=" + this.stmtsY
                + ", bridgeVars=" + this.bridgeVars
                + ", onlyDepthVariesWithY=" + this.onlyDepthVariesWithY + "]";
        }
    }

    static @Nullable Climate2DSplit trySplitClimate6For2DHoisting(final String helperPrefix) {
        final int sigIdx = helperPrefix.indexOf("static void gl_eval_biome_climate6(");
        if (sigIdx < 0) {
            return null;
        }
        final int openParen = helperPrefix.indexOf('(', sigIdx);
        final int closeParen = helperPrefix.indexOf(')', openParen);
        final int openBrace = helperPrefix.indexOf('{', closeParen);
        if (openParen < 0 || closeParen < 0 || openBrace < 0) {
            return null;
        }
        final int closeBrace = findMatchingBrace(helperPrefix, openBrace);
        if (closeBrace < 0) {
            return null;
        }
        final String paramStr = helperPrefix.substring(openParen + 1, closeParen);
        final String[] rawParams = paramStr.split(",");
        if (rawParams.length < 5) {
            return null;
        }
        final String xParam = lastIdent(rawParams[0]);
        final String yParam = lastIdent(rawParams[1]);
        final String zParam = lastIdent(rawParams[2]);
        if (xParam == null || yParam == null || zParam == null) {
            return null;
        }

        final String body = helperPrefix.substring(openBrace + 1, closeBrace);
        final List<String> rawTopStmts = splitTopLevelStatements(body);
        if (rawTopStmts == null || rawTopStmts.isEmpty()) {
            return null;
        }

        final String[] chVars = new String[6];
        for (final String raw : rawTopStmts) {
            final String trimmed = raw.trim();
            if (trimmed.startsWith("gl_out6[") && trimmed.endsWith(";")) {
                final int rb = trimmed.indexOf(']');
                final int eq = trimmed.indexOf('=');
                if (rb > 8 && eq > rb) {
                    final int ch = Integer.parseInt(trimmed.substring(8, rb).trim());
                    if (ch >= 0 && ch < 6) {
                        chVars[ch] = trimmed.substring(eq + 1, trimmed.length() - 1).trim();
                    }
                }
            }
        }
        for (int c = 0; c < 6; c++) {
            if (chVars[c] == null || chVars[c].isEmpty()) {
                return null;
            }
        }
        final Set<String> chSetPre = new HashSet<>(Arrays.asList(chVars));
        final Map<String, String> allDeclTypes = new HashMap<>();
        for (final String chVar : chVars) {
            allDeclTypes.put(chVar, "float");
        }
        final List<TopStmt> parsed = new ArrayList<>(rawTopStmts.size());
        for (final String raw : rawTopStmts) {
            final String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("(void)")
                || (trimmed.startsWith("gl_out6[") && trimmed.endsWith(";"))) {
                continue;
            }
            if (trimmed.contains("while (") || trimmed.contains("while(")
                || trimmed.contains("for (") || trimmed.contains("for(")
                || trimmed.contains("return ") || trimmed.equals("return;")) {
                return null;
            }
            // Skip only the emitted zero initializers of the 6 channel output variables
            final Matcher dm0 = DECL_PATTERN.matcher(trimmed);
            if (dm0.find() && chSetPre.contains(dm0.group(2)) && trimmed.endsWith("= 0.0f;")) {
                continue;
            }

            final TopStmt ts = analyzeStatement(raw);
            allDeclTypes.putAll(ts.declTypes());
            parsed.add(ts);
        }
        if (parsed.size() < 6) {
            return null;
        }

        final Set<String> yDeps = new HashSet<>();
        yDeps.add(yParam);
        final boolean[] isYDep = new boolean[parsed.size()];
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = 0; i < parsed.size(); i++) {
                if (isYDep[i]) {
                    continue;
                }
                final TopStmt ts = parsed.get(i);
                if (intersects(ts.reads(), yDeps) || intersects(ts.writes(), yDeps)) {
                    isYDep[i] = true;
                    yDeps.addAll(ts.writes());
                    changed = true;
                }
            }
        }

        final List<String> stmts2D = new ArrayList<>();
        final List<String> stmtsY = new ArrayList<>();
        final Set<String> writes2D = new LinkedHashSet<>();
        final Set<String> readsY = new HashSet<>();
        for (int i = 0; i < parsed.size(); i++) {
            final TopStmt ts = parsed.get(i);
            if (isYDep[i]) {
                stmtsY.add(ts.text());
                readsY.addAll(ts.reads());
            } else {
                stmts2D.add(ts.text());
                writes2D.addAll(ts.writes());
            }
        }
        // Only hoist if meaningful 2D work exists (e.g. >= 4 statements hoisted out of the Y loop)
        if (stmts2D.size() < 4) {
            return null;
        }

        final Set<String> chSet = new HashSet<>(Arrays.asList(chVars));
        final List<String> bridgeVars = new ArrayList<>();
        for (final String w : writes2D) {
            if (readsY.contains(w) || chSet.contains(w)) {
                final String type = allDeclTypes.get(w);
                if (!"float".equals(type)) {
                    return null;
                }
                bridgeVars.add(w);
            }
        }
        if (bridgeVars.size() > MAX_2D_BRIDGE_FLOATS) {
            return null;
        }
        final boolean onlyDepthVariesWithY = !yDeps.contains(chVars[0])
            && !yDeps.contains(chVars[1])
            && !yDeps.contains(chVars[2])
            && !yDeps.contains(chVars[3])
            && !yDeps.contains(chVars[5]);
        return new Climate2DSplit(xParam, yParam, zParam, chVars, stmts2D, stmtsY, bridgeVars, onlyDepthVariesWithY);
    }

    private static void emitClimate2DHelpers(final StringBuilder sb, final Climate2DSplit split) {
        final Set<String> chSet = new HashSet<>(Arrays.asList(split.chVars()));
        sb.append("static void gl_eval_biome_climate6_2d(\n");
        sb.append("    const int ").append(split.xParam()).append(",\n");
        sb.append("    const int ").append(split.zParam()).append(",\n");
        sb.append("    float* restrict gl_bridge,\n");
        sb.append("    __global const int* restrict gl_lut_spill) {\n");
        sb.append("    (void)gl_lut_spill;\n");
        for (final String chVar : split.chVars()) {
            sb.append("    float ").append(chVar).append(" = 0.0f;\n");
        }
        for (final String st : split.stmts2D()) {
            sb.append(st);
            if (!st.endsWith("\n")) {
                sb.append('\n');
            }
        }
        for (int i = 0; i < split.bridgeVars().size(); i++) {
            sb.append("    gl_bridge[").append(i).append("] = ").append(split.bridgeVars().get(i)).append(";\n");
        }
        sb.append("}\n\n");

        sb.append("static void gl_eval_biome_climate6_y(\n");
        sb.append("    const int ").append(split.yParam()).append(",\n");
        sb.append("    const float* restrict gl_bridge,\n");
        sb.append("    float* restrict gl_out6,\n");
        sb.append("    __global const int* restrict gl_lut_spill) {\n");
        sb.append("    (void)gl_lut_spill;\n");
        for (final String chVar : split.chVars()) {
            sb.append("    float ").append(chVar).append(" = 0.0f;\n");
        }
        for (int i = 0; i < split.bridgeVars().size(); i++) {
            final String v = split.bridgeVars().get(i);
            if (chSet.contains(v)) {
                sb.append("    ").append(v).append(" = gl_bridge[").append(i).append("];\n");
            } else {
                sb.append("    const float ").append(v).append(" = gl_bridge[").append(i).append("];\n");
            }
        }
        for (final String st : split.stmtsY()) {
            sb.append(st);
            if (!st.endsWith("\n")) {
                sb.append('\n');
            }
        }
        for (int c = 0; c < 6; c++) {
            sb.append("    gl_out6[").append(c).append("] = ").append(split.chVars()[c]).append(";\n");
        }
        sb.append("}\n\n");
    }

    private static int findMatchingBrace(final String s, final int openBrace) {
        int depth = 0;
        for (int i = openBrace; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static @Nullable String lastIdent(final String param) {
        String last = null;
        final Matcher m = IDENT_PATTERN.matcher(param);
        while (m.find()) {
            last = m.group(1);
        }
        return last;
    }

    private static @Nullable List<String> splitTopLevelStatements(final String body) {
        final String[] lines = body.split("\\r?\\n");
        final List<String> out = new ArrayList<>();
        final StringBuilder cur = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < lines.length; i++) {
            final String line = lines[i];
            if (depth == 0 && line.trim().isEmpty()) {
                continue;
            }
            cur.append(line).append('\n');
            for (int j = 0; j < line.length(); j++) {
                final char ch = line.charAt(j);
                if (ch == '{') {
                    depth++;
                } else if (ch == '}') {
                    depth--;
                    if (depth < 0) {
                        return null;
                    }
                }
            }
            if (depth == 0) {
                // Attach subsequent '} else {' / 'else {' lines to the same if-statement
                int nextIdx = i + 1;
                while (nextIdx < lines.length && lines[nextIdx].trim().isEmpty()) {
                    nextIdx++;
                }
                final boolean nextIsElse = nextIdx < lines.length && lines[nextIdx].trim().startsWith("else");
                if (!nextIsElse) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            }
        }
        if (depth != 0) {
            return null;
        }
        if (cur.length() > 0 && !cur.toString().trim().isEmpty()) {
            out.add(cur.toString());
        }
        return out;
    }

    private static TopStmt analyzeStatement(final String raw) {
        final Set<String> writes = new LinkedHashSet<>();
        final Set<String> reads = new HashSet<>();
        final Map<String, String> declTypes = new HashMap<>();
        for (final String line : raw.split("\\r?\\n")) {
            final String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String rhsPart = trimmed;
            final Matcher dm = DECL_PATTERN.matcher(trimmed);
            if (dm.find()) {
                final String type = dm.group(1);
                final String varName = dm.group(2);
                writes.add(varName);
                declTypes.put(varName, type);
                final int eqIdx = trimmed.indexOf('=', dm.end());
                rhsPart = eqIdx >= 0 ? trimmed.substring(eqIdx + 1) : "";
            } else {
                final Matcher am = ASSIGN_PATTERN.matcher(trimmed);
                if (am.find() && am.start() == 0) {
                    writes.add(am.group(1));
                    rhsPart = trimmed.substring(am.end());
                }
            }
            final Matcher im = IDENT_PATTERN.matcher(rhsPart);
            while (im.find()) {
                final String id = im.group(1);
                if (C_KEYWORDS.contains(id)) {
                    continue;
                }
                final int end = im.end();
                if (end < rhsPart.length() && rhsPart.charAt(end) == '(') {
                    continue;
                }
                reads.add(id);
            }
        }
        return new TopStmt(raw, reads, writes, declTypes);
    }

    private static boolean intersects(final Set<String> a, final Set<String> b) {
        for (final String s : a) {
            if (b.contains(s)) {
                return true;
            }
        }
        return false;
    }

    private static String sha256IntArray(final int[] data) {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            final byte[] buf = new byte[4];
            for (final int v : data) {
                buf[0] = (byte) (v >>> 24);
                buf[1] = (byte) (v >>> 16);
                buf[2] = (byte) (v >>> 8);
                buf[3] = (byte) v;
                md.update(buf);
            }
            return toHex(md.digest());
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String sha256String(final String value) {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String toHex(final byte[] bytes) {
        final StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (final byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
