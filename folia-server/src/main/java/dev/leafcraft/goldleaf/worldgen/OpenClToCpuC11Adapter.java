package dev.leafcraft.goldleaf.worldgen;

import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.CpuSimdCBackendEmitter;
import java.util.Objects;

/**
 * Adapts existing OpenCL C99 worldgen artifacts ({@link GpuBiomeRTree} and
 * {@link GpuVanillaSurfaceCompiler}) to portable host C11 so {@link NativeCpuTerrainAccelerator}
 * reuses GoldLeaf's vanilla-exact biome R-Tree and {@code MaterialRule} surface compilers directly
 * on CPU without duplicating IR lowering or jumping back to Java ({@code goldleaf-ADR-029}).
 *
 * @governedBy goldleaf-ADR-029, goldleaf-ADR-017
 * @trace S-001, S-004
 */
final class OpenClToCpuC11Adapter {

    static final String BIOME_RTREE_KERNEL_NAME = "gl_cpu_biome_rtree_chunk";
    static final String SURFACE_CPU_KERNEL_NAME = "gl_cpu_apply_vanilla_surface_chunk";
    private static final int MAX_STACK_DEPTH = 12;

    private OpenClToCpuC11Adapter() {
    }

    /**
     * Wraps an 8-wide AVX2 {@link CpuSimdCBackendEmitter#BIOME_CLIMATE6_KERNEL_NAME} C11 artifact
     * with {@link GpuBiomeRTree}'s depth-grouped 6D (or 7D fallback) R-Tree lookup, exporting
     * {@value #BIOME_RTREE_KERNEL_NAME} which writes {@code uint8_t} biome palette indices directly.
     */
    static String wrapBiomeRTree(
        final ConceptBackendEmitter.TranspiledArtifact climate6Avx2,
        final GpuBiomeRTree.FlattenedRTree flattened
    ) {
        return wrapBiomeRTree(climate6Avx2, flattened, CpuSimdCBackendEmitter.DynamicSeedConfig.NONE);
    }

    static String wrapBiomeRTree(
        final ConceptBackendEmitter.TranspiledArtifact climate6Avx2,
        final GpuBiomeRTree.FlattenedRTree flattened,
        final CpuSimdCBackendEmitter.DynamicSeedConfig dynamicSeed
    ) {
        Objects.requireNonNull(climate6Avx2, "climate6Avx2");
        Objects.requireNonNull(flattened, "flattened");
        Objects.requireNonNull(dynamicSeed, "dynamicSeed");

        final boolean dyn = dynamicSeed.enabled();
        final String rtreeKernelName = dynamicSeed.symbolPrefix() + BIOME_RTREE_KERNEL_NAME;
        final String climateKernelName = dynamicSeed.symbolPrefix() + CpuSimdCBackendEmitter.BIOME_CLIMATE6_KERNEL_NAME;
        final String baseSrc = climate6Avx2.sourceCode();
        final GpuBiomeRTree.DepthGroupedRTree dg = GpuBiomeRTree.buildDepthGroupedRTree(flattened);
        final StringBuilder sb = new StringBuilder(baseSrc.length() + 16384);
        sb.append(baseSrc);
        sb.append("\n/* === Native CPU Biome R-Tree Lookup (reused from GpuBiomeRTree) === */\n");

        if (dg != null) {
            emitInt32Array(sb, "gl_rtree_nodes6d", dg.flatNodes6D());
            final int gCount = dg.groupCount();
            sb.append("static const int32_t gl_dg_base[").append(gCount).append("] = {");
            for (int g = 0; g < gCount; g++) {
                if (g > 0) sb.append(',');
                sb.append(dg.groupRootOffsets()[g]);
            }
            sb.append("};\n");
            sb.append("static const int64_t gl_dg_min4[").append(gCount).append("] = {");
            for (int g = 0; g < gCount; g++) {
                if (g > 0) sb.append(',');
                sb.append(dg.min4()[g]).append("LL");
            }
            sb.append("};\n");
            sb.append("static const int64_t gl_dg_max4[").append(gCount).append("] = {");
            for (int g = 0; g < gCount; g++) {
                if (g > 0) sb.append(',');
                sb.append(dg.max4()[g]).append("LL");
            }
            sb.append("};\n\n");

            sb.append("static inline int64_t gl_cpu_rtree6d_node_dist(\n")
                .append("    const int32_t* GL_RESTRICT node,\n")
                .append("    const int64_t t0, const int64_t t1, const int64_t t2,\n")
                .append("    const int64_t t3, const int64_t t5,\n")
                .append("    const int64_t max_dist)\n")
                .append("{\n")
                .append("    int64_t a, b, d, sum;\n")
                .append("    a = t0 - (int64_t)node[6];  b = (int64_t)node[0] - t0; d = a > 0 ? a : (b > 0 ? b : 0); sum = d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t1 - (int64_t)node[7];  b = (int64_t)node[1] - t1; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t2 - (int64_t)node[8];  b = (int64_t)node[2] - t2; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t3 - (int64_t)node[9];  b = (int64_t)node[3] - t3; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t5 - (int64_t)node[10]; b = (int64_t)node[4] - t5; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = -(int64_t)node[11];     b = (int64_t)node[5];      d = a > 0 ? a : (b > 0 ? b : 0); return sum + d * d;\n")
                .append("}\n\n");

            sb.append("static inline int64_t gl_cpu_rtree6d_lookup(\n")
                .append("    const int32_t group_base,\n")
                .append("    const int64_t t0, const int64_t t1, const int64_t t2,\n")
                .append("    const int64_t t3, const int64_t t5,\n")
                .append("    int32_t* GL_RESTRICT out_ord,\n")
                .append("    uint8_t* GL_RESTRICT out_bid)\n")
                .append("{\n")
                .append("    const int32_t* root = gl_rtree_nodes6d + group_base;\n")
                .append("    if (root[13] == 0) {\n")
                .append("        *out_ord = root[15];\n")
                .append("        *out_bid = (uint8_t)(root[14] & 0xFF);\n")
                .append("        return gl_cpu_rtree6d_node_dist(root, t0, t1, t2, t3, t5, INT64_MAX);\n")
                .append("    }\n")
                .append("    int64_t best_dist = INT64_MAX;\n")
                .append("    int32_t best_biome = 0;\n")
                .append("    int32_t best_ord = INT32_MAX;\n")
                .append("    int32_t stack_child[").append(MAX_STACK_DEPTH).append("];\n")
                .append("    int32_t stack_end[").append(MAX_STACK_DEPTH).append("];\n")
                .append("    int32_t sp = 0;\n")
                .append("    stack_child[0] = root[12];\n")
                .append("    stack_end[0] = root[12] + root[13];\n")
                .append("    while (sp >= 0) {\n")
                .append("        int32_t c = stack_child[sp];\n")
                .append("        if (c >= stack_end[sp]) { sp--; continue; }\n")
                .append("        stack_child[sp] = c + 1;\n")
                .append("        const int32_t* child = gl_rtree_nodes6d + group_base + c * ").append(GpuBiomeRTree.WORDS_PER_6D_NODE).append(";\n")
                .append("        int64_t d = gl_cpu_rtree6d_node_dist(child, t0, t1, t2, t3, t5, best_dist);\n")
                .append("        if (d >= best_dist) continue;\n")
                .append("        int32_t child_count = child[13];\n")
                .append("        if (child_count == 0) {\n")
                .append("            best_dist = d;\n")
                .append("            best_biome = child[14];\n")
                .append("            best_ord = child[15];\n")
                .append("            if (d == 0) {\n")
                .append("                *out_ord = best_ord;\n")
                .append("                *out_bid = (uint8_t)(best_biome & 0xFF);\n")
                .append("                return 0;\n")
                .append("            }\n")
                .append("        } else if (sp + 1 < ").append(MAX_STACK_DEPTH).append(") {\n")
                .append("            sp++;\n")
                .append("            stack_child[sp] = child[12];\n")
                .append("            stack_end[sp] = child[12] + child_count;\n")
                .append("        }\n")
                .append("    }\n")
                .append("    *out_ord = best_ord;\n")
                .append("    *out_bid = (uint8_t)(best_biome & 0xFF);\n")
                .append("    return best_dist;\n")
                .append("}\n\n");

            sb.append("GL_EXPORT int32_t ").append(rtreeKernelName).append("(\n")
                .append("    int32_t origin_bx,\n")
                .append("    int32_t origin_by,\n")
                .append("    int32_t origin_bz,\n")
                .append("    int32_t quart_size_y,\n")
                .append("    uint8_t* GL_RESTRICT out_biomes");
            if (dyn) {
                sb.append(",\n    const int32_t* GL_RESTRICT gl_perlin_padj_all,\n    const double* GL_RESTRICT gl_perlin_origins");
            }
            sb.append("\n) {\n")
                .append("    if (out_biomes == NULL || quart_size_y <= 0 || quart_size_y > 256) {\n")
                .append("        return -1;\n")
                .append("    }\n")
                .append("    float tmp_climate6[16 * 256 * 6];\n")
                .append("    int32_t rc = ").append(climateKernelName)
                .append("(origin_bx, origin_by, origin_bz, quart_size_y, tmp_climate6")
                .append(dyn ? ", gl_perlin_padj_all, gl_perlin_origins" : "").append(");\n")
                .append("    if (rc != 0) {\n")
                .append("        return rc;\n")
                .append("    }\n")
                .append("    for (int32_t col = 0; col < 16; ++col) {\n")
                .append("        const size_t col_base = (size_t)col * (size_t)quart_size_y;\n")
                .append("        int64_t prev_t0 = 0, prev_t1 = 0, prev_t2 = 0, prev_t3 = 0, prev_t5 = 0;\n")
                .append("        int64_t g_dist[").append(gCount).append("] = {0};\n")
                .append("        int32_t g_ord[").append(gCount).append("] = {0};\n")
                .append("        uint8_t g_bid[").append(gCount).append("] = {0};\n")
                .append("        for (int32_t ly = 0; ly < quart_size_y; ++ly) {\n")
                .append("            const float* p = tmp_climate6 + (col_base + (size_t)ly) * 6u;\n")
                .append("            const int64_t t0 = (int64_t)(p[0] * 10000.0f);\n")
                .append("            const int64_t t1 = (int64_t)(p[1] * 10000.0f);\n")
                .append("            const int64_t t2 = (int64_t)(p[2] * 10000.0f);\n")
                .append("            const int64_t t3 = (int64_t)(p[3] * 10000.0f);\n")
                .append("            const int64_t t4 = (int64_t)(p[4] * 10000.0f);\n")
                .append("            const int64_t t5 = (int64_t)(p[5] * 10000.0f);\n")
                .append("            if (ly == 0 || t0 != prev_t0 || t1 != prev_t1 || t2 != prev_t2 || t3 != prev_t3 || t5 != prev_t5) {\n")
                .append("                prev_t0 = t0; prev_t1 = t1; prev_t2 = t2; prev_t3 = t3; prev_t5 = t5;\n")
                .append("                for (int32_t g = 0; g < ").append(gCount).append("; ++g) {\n")
                .append("                    g_dist[g] = gl_cpu_rtree6d_lookup(gl_dg_base[g], t0, t1, t2, t3, t5, &g_ord[g], &g_bid[g]);\n")
                .append("                }\n")
                .append("            }\n");
            if (gCount == 1) {
                sb.append("            (void)t4;\n")
                    .append("            out_biomes[col_base + (size_t)ly] = g_bid[0];\n");
            } else {
                sb.append("            int64_t best_d = INT64_MAX;\n")
                    .append("            int32_t best_ord = INT32_MAX;\n")
                    .append("            uint8_t bid = g_bid[0];\n")
                    .append("            for (int32_t g = 0; g < ").append(gCount).append("; ++g) {\n")
                    .append("                const int64_t a = t4 - gl_dg_max4[g];\n")
                    .append("                const int64_t b = gl_dg_min4[g] - t4;\n")
                    .append("                const int64_t dd = a > 0 ? a : (b > 0 ? b : 0);\n")
                    .append("                const int64_t d = g_dist[g] + dd * dd;\n")
                    .append("                const int32_t ord = g_ord[g];\n")
                    .append("                if (d < best_d || (d == best_d && ord < best_ord)) {\n")
                    .append("                    best_d = d; best_ord = ord; bid = g_bid[g];\n")
                    .append("                }\n")
                    .append("            }\n")
                    .append("            out_biomes[col_base + (size_t)ly] = bid;\n");
            }
            sb.append("        }\n")
                .append("    }\n")
                .append("    return 0;\n")
                .append("}\n");
        } else {
            emitInt32Array(sb, "gl_rtree_nodes7d", flattened.flatNodes());
            sb.append("static inline int64_t gl_cpu_rtree7d_node_dist(\n")
                .append("    const int32_t* GL_RESTRICT node,\n")
                .append("    const int64_t t0, const int64_t t1, const int64_t t2,\n")
                .append("    const int64_t t3, const int64_t t4, const int64_t t5,\n")
                .append("    const int64_t max_dist)\n")
                .append("{\n")
                .append("    int64_t a, b, d, sum;\n")
                .append("    a = t0 - (int64_t)node[7];  b = (int64_t)node[0] - t0; d = a > 0 ? a : (b > 0 ? b : 0); sum = d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t1 - (int64_t)node[8];  b = (int64_t)node[1] - t1; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t2 - (int64_t)node[9];  b = (int64_t)node[2] - t2; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t3 - (int64_t)node[10]; b = (int64_t)node[3] - t3; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t4 - (int64_t)node[11]; b = (int64_t)node[4] - t4; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = t5 - (int64_t)node[12]; b = (int64_t)node[5] - t5; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;\n")
                .append("    a = -(int64_t)node[13];     b = (int64_t)node[6];      d = a > 0 ? a : (b > 0 ? b : 0); return sum + d * d;\n")
                .append("}\n\n");

            sb.append("static inline uint8_t gl_cpu_rtree7d_lookup(\n")
                .append("    const int64_t t0, const int64_t t1, const int64_t t2,\n")
                .append("    const int64_t t3, const int64_t t4, const int64_t t5)\n")
                .append("{\n")
                .append("    const int32_t* root = gl_rtree_nodes7d;\n")
                .append("    if (root[15] == 0) return (uint8_t)(root[16] & 0xFF);\n")
                .append("    int64_t best_dist = INT64_MAX;\n")
                .append("    int32_t best_biome = 0;\n")
                .append("    int32_t stack_child[").append(MAX_STACK_DEPTH).append("];\n")
                .append("    int32_t stack_end[").append(MAX_STACK_DEPTH).append("];\n")
                .append("    int32_t sp = 0;\n")
                .append("    stack_child[0] = root[14];\n")
                .append("    stack_end[0] = root[14] + root[15];\n")
                .append("    while (sp >= 0) {\n")
                .append("        int32_t c = stack_child[sp];\n")
                .append("        if (c >= stack_end[sp]) { sp--; continue; }\n")
                .append("        stack_child[sp] = c + 1;\n")
                .append("        const int32_t* child = gl_rtree_nodes7d + c * ").append(GpuBiomeRTree.WORDS_PER_NODE).append(";\n")
                .append("        int64_t d = gl_cpu_rtree7d_node_dist(child, t0, t1, t2, t3, t4, t5, best_dist);\n")
                .append("        if (d >= best_dist) continue;\n")
                .append("        int32_t child_count = child[15];\n")
                .append("        if (child_count == 0) {\n")
                .append("            best_dist = d;\n")
                .append("            best_biome = child[16];\n")
                .append("            if (d == 0) return (uint8_t)(best_biome & 0xFF);\n")
                .append("        } else if (sp + 1 < ").append(MAX_STACK_DEPTH).append(") {\n")
                .append("            sp++;\n")
                .append("            stack_child[sp] = child[14];\n")
                .append("            stack_end[sp] = child[14] + child_count;\n")
                .append("        }\n")
                .append("    }\n")
                .append("    return (uint8_t)(best_biome & 0xFF);\n")
                .append("}\n\n");

            sb.append("GL_EXPORT int32_t ").append(rtreeKernelName).append("(\n")
                .append("    int32_t origin_bx,\n")
                .append("    int32_t origin_by,\n")
                .append("    int32_t origin_bz,\n")
                .append("    int32_t quart_size_y,\n")
                .append("    uint8_t* GL_RESTRICT out_biomes");
            if (dyn) {
                sb.append(",\n    const int32_t* GL_RESTRICT gl_perlin_padj_all,\n    const double* GL_RESTRICT gl_perlin_origins");
            }
            sb.append("\n) {\n")
                .append("    if (out_biomes == NULL || quart_size_y <= 0 || quart_size_y > 256) return -1;\n")
                .append("    float tmp_climate6[16 * 256 * 6];\n")
                .append("    int32_t rc = ").append(climateKernelName)
                .append("(origin_bx, origin_by, origin_bz, quart_size_y, tmp_climate6")
                .append(dyn ? ", gl_perlin_padj_all, gl_perlin_origins" : "").append(");\n")
                .append("    if (rc != 0) return rc;\n")
                .append("    const size_t total = (size_t)16u * (size_t)quart_size_y;\n")
                .append("    for (size_t i = 0; i < total; ++i) {\n")
                .append("        const float* p = tmp_climate6 + i * 6u;\n")
                .append("        out_biomes[i] = gl_cpu_rtree7d_lookup(\n")
                .append("            (int64_t)(p[0] * 10000.0f), (int64_t)(p[1] * 10000.0f), (int64_t)(p[2] * 10000.0f),\n")
                .append("            (int64_t)(p[3] * 10000.0f), (int64_t)(p[4] * 10000.0f), (int64_t)(p[5] * 10000.0f));\n")
                .append("    }\n")
                .append("    return 0;\n")
                .append("}\n");
        }
        return sb.toString();
    }

    private static void emitInt32Array(final StringBuilder sb, final String name, final int[] values) {
        sb.append("static const int32_t ").append(name).append('[').append(values.length).append("] = {\n");
        for (int i = 0; i < values.length; i++) {
            if ((i & 15) == 0) {
                sb.append("    ");
            }
            sb.append(values[i]);
            if (i + 1 < values.length) {
                sb.append(',');
            }
            if ((i & 15) == 15 || i + 1 == values.length) {
                sb.append('\n');
            }
        }
        sb.append("};\n");
    }
}
