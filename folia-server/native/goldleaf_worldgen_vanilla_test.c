#include "goldleaf_worldgen_vanilla.h"

#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static uint64_t fnv64_bytes(uint64_t h, const void* data, size_t len) {
    const uint8_t* p = (const uint8_t*)data;
    for (size_t i = 0; i < len; ++i) {
        h ^= (uint64_t)p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

int main(void) {
    assert(goldleaf_worldgen_abi_version() == GOLDLEAF_WORLDGEN_ABI_VERSION);

    const int32_t hw_isa = goldleaf_worldgen_active_isa();
#if defined(__x86_64__) || defined(_M_X64)
    assert(goldleaf_worldgen_set_isa_override(GL_WG_ISA_NEON) == GL_WG_ERR_INVALID_ARG);
    if (hw_isa < GL_WG_ISA_AVX512) {
        assert(goldleaf_worldgen_set_isa_override(GL_WG_ISA_AVX512) == GL_WG_ERR_INVALID_ARG);
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    assert(goldleaf_worldgen_set_isa_override(GL_WG_ISA_AVX2) == GL_WG_ERR_INVALID_ARG);
    assert(goldleaf_worldgen_set_isa_override(GL_WG_ISA_AVX512) == GL_WG_ERR_INVALID_ARG);
    assert(hw_isa == GL_WG_ISA_NEON);
#endif
    assert(goldleaf_worldgen_set_isa_override(GL_WG_ISA_AUTO) == hw_isa);

    int32_t simd_isas[3];
    int32_t n_simd_isas = 0;
    if (hw_isa == GL_WG_ISA_AVX2) {
        simd_isas[n_simd_isas++] = GL_WG_ISA_AVX2;
    } else if (hw_isa == GL_WG_ISA_AVX512) {
        simd_isas[n_simd_isas++] = GL_WG_ISA_AVX2;
        simd_isas[n_simd_isas++] = GL_WG_ISA_AVX512;
    } else if (hw_isa == GL_WG_ISA_NEON) {
        simd_isas[n_simd_isas++] = GL_WG_ISA_NEON;
    }

    float corners[125];
    uint16_t ord_scalar[4096];
    uint16_t ord_simd[4096];
    uint8_t packed[4096 * 2];
    int32_t non_air_scalar = -1;
    int32_t non_air_simd = -1;
    int32_t written = -1;

    /* Bounds and null guard checks */
    assert(gl_wg_vanilla_eval_density_grid(0, 1LL, 0, 0, 0, 4, 4, 5, 5, 5, NULL, 125) == GL_WG_ERR_NULL);
    assert(gl_wg_vanilla_eval_density_grid(99, 1LL, 0, 0, 0, 4, 4, 5, 5, 5, corners, 125) == GL_WG_ERR_INVALID_ARG);
    assert(gl_wg_vanilla_eval_density_grid(0, 1LL, 0, 0, 0, 4, 4, 5, 5, 5, corners, 100) == GL_WG_ERR_OUTPUT_TOO_SMALL);
    assert(gl_wg_vanilla_trilinear_section_fill(corners, 124, 48, 63, ord_scalar, 4096, &non_air_scalar) == GL_WG_ERR_BOUNDS);
    assert(gl_wg_vanilla_pack_section_flat_bitpack(ord_scalar, 4096, 0, packed, sizeof(packed), &written) == GL_WG_ERR_INVALID_ARG);

    uint64_t digest = 1469598103934665603ULL;

    /* Parity across all 3 Vanilla dimensions: trilinear scalar vs active SIMD (AVX2 or NEON) */
    for (int32_t dim = GL_WG_DIM_OVERWORLD; dim <= GL_WG_DIM_END; ++dim) {
        assert(gl_wg_vanilla_eval_density_grid(dim, 0x123456789ABCDEF0LL, -64, 48, 128, 4, 4, 5, 5, 5, corners, 125) == GL_WG_OK);
        for (int i = 0; i < 125; ++i) {
            assert(isfinite(corners[i]));
        }

        goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
        assert(gl_wg_vanilla_trilinear_section_fill(corners, 125, 48, 63, ord_scalar, 4096, &non_air_scalar) == GL_WG_OK);

        goldleaf_worldgen_set_isa_override(GL_WG_ISA_AUTO);
        assert(gl_wg_vanilla_trilinear_section_fill(corners, 125, 48, 63, ord_simd, 4096, &non_air_simd) == GL_WG_OK);

        assert(non_air_scalar == non_air_simd);
        assert(memcmp(ord_scalar, ord_simd, sizeof(ord_scalar)) == 0);
        digest = fnv64_bytes(digest, ord_scalar, sizeof(ord_scalar));

        assert(gl_wg_vanilla_pack_section_flat_bitpack(ord_scalar, 4096, 4, packed, (int32_t)sizeof(packed), &written) == GL_WG_OK);
        assert(written == 2048);
        digest = fnv64_bytes(digest, packed, (size_t)written);
    }

    /* Full Vanilla 26.3 bundle scalar vs active SIMD (AVX2 / NEON) parity across Overworld, Nether, End */
    const size_t kPerlinCount = 512u;
    int32_t* padj = (int32_t*)calloc(kPerlinCount * 256u, sizeof(int32_t));
    double* origins = (double*)calloc(kPerlinCount * 3u, sizeof(double));
    uint8_t clay_bands[384];
    uint64_t rng_seeds[128];
    assert(padj && origins);

    uint64_t s = 0x20261210CAFEBABEULL;
    for (size_t p = 0; p < kPerlinCount; ++p) {
        uint8_t perm[256];
        for (int i = 0; i < 256; ++i) perm[i] = (uint8_t)i;
        for (int i = 255; i > 0; --i) {
            s ^= s >> 12; s ^= s << 25; s ^= s >> 27;
            const int j = (int)((s * 0x2545F4914F6CDD1DULL) % (uint64_t)(i + 1));
            const uint8_t tmp = perm[i]; perm[i] = perm[j]; perm[j] = tmp;
        }
        for (int i = 0; i < 256; ++i) {
            const int32_t p0 = (int32_t)perm[i];
            const int32_t p1 = (int32_t)perm[(i + 1) & 255];
            padj[p * 256u + (size_t)i] = p0 | (p1 << 8);
        }
        for (int c = 0; c < 3; ++c) {
            s ^= s >> 12; s ^= s << 25; s ^= s >> 27;
            origins[p * 3u + (size_t)c] = (double)(s & 0xFFFFULL) * 0.015625;
        }
    }
    for (int i = 0; i < 384; ++i) clay_bands[i] = (uint8_t)(i % 6);
    for (int i = 0; i < 128; ++i) {
        s ^= s >> 12; s ^= s << 25; s ^= s >> 27;
        rng_seeds[i] = s * 0x2545F4914F6CDD1DULL;
    }

    const int32_t sections = 4;
    const int32_t quart_y = sections * 4;
    uint8_t* bio_sc = (uint8_t*)calloc((size_t)(4 * quart_y * 4), 1u);
    uint8_t* bio_vi = (uint8_t*)calloc((size_t)(4 * quart_y * 4), 1u);
    uint8_t* vox_sc = (uint8_t*)calloc((size_t)sections * 4096u, 1u);
    uint8_t* vox_vi = (uint8_t*)calloc((size_t)sections * 4096u, 1u);
    uint16_t* meta_sc = (uint16_t*)calloc((size_t)sections * 8u, sizeof(uint16_t));
    uint16_t* meta_vi = (uint16_t*)calloc((size_t)sections * 8u, sizeof(uint16_t));
    uint16_t* hm_sc = (uint16_t*)calloc(4u * 256u, sizeof(uint16_t));
    uint16_t* hm_vi = (uint16_t*)calloc(4u * 256u, sizeof(uint16_t));
    uint8_t* halo_biomes = (uint8_t*)calloc((size_t)(6 * quart_y * 6), 1u);
    float prelim4[4] = { 64.0f, 68.0f, 60.0f, 66.0f };
    assert(bio_sc && bio_vi && vox_sc && vox_vi && meta_sc && meta_vi && hm_sc && hm_vi && halo_biomes);
    for (size_t i = 0; i < (size_t)(6 * quart_y * 6); ++i) halo_biomes[i] = (uint8_t)(i % 5);

    for (int32_t dim = GL_WG_DIM_OVERWORLD; dim <= GL_WG_DIM_END; ++dim) {
        const int32_t min_y = (dim == GL_WG_DIM_OVERWORLD) ? 32 : 0;
        const int32_t sea = (dim == GL_WG_DIM_OVERWORLD) ? 63 : ((dim == GL_WG_DIM_NETHER) ? 32 : 0);
        const int32_t deep_y = (dim == GL_WG_DIM_OVERWORLD) ? -54 : -64;

        if (dim != GL_WG_DIM_END) {
            goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
            assert(gl_wg_vanilla_biome_rtree_chunk(dim, 16, min_y, -32, quart_y, bio_sc, padj, origins) == GL_WG_OK);
            for (int32_t s_idx = 0; s_idx < n_simd_isas; ++s_idx) {
                assert(goldleaf_worldgen_set_isa_override(simd_isas[s_idx]) == simd_isas[s_idx]);
                assert(gl_wg_vanilla_biome_rtree_chunk(dim, 16, min_y, -32, quart_y, bio_vi, padj, origins) == GL_WG_OK);
                assert(memcmp(bio_sc, bio_vi, (size_t)(4 * quart_y * 4)) == 0);
            }
            digest = fnv64_bytes(digest, bio_sc, (size_t)(4 * quart_y * 4));
        }

        goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
        assert(gl_wg_vanilla_terrain_u8_chunk(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_sc, padj, origins) == GL_WG_OK);
        assert(gl_wg_vanilla_terrain_u8_chunk_beard(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_vi, NULL, 0, padj, origins) == GL_WG_OK);
        assert(memcmp(vox_sc, vox_vi, (size_t)sections * 4096u) == 0);
        assert(gl_wg_vanilla_terrain_u8_chunk_beard(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_vi, NULL, 1, padj, origins) == GL_WG_ERR_INVALID_ARG);
        for (int32_t s_idx = 0; s_idx < n_simd_isas; ++s_idx) {
            assert(goldleaf_worldgen_set_isa_override(simd_isas[s_idx]) == simd_isas[s_idx]);
            assert(gl_wg_vanilla_terrain_u8_chunk(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_vi, padj, origins) == GL_WG_OK);
            assert(memcmp(vox_sc, vox_vi, (size_t)sections * 4096u) == 0);
        }
        digest = fnv64_bytes(digest, vox_sc, (size_t)sections * 4096u);

        const int32_t beard_items[5 * 8] = {
            18, min_y + 12, -30,  24, min_y + 20, -24,  min_y + 14, 1,
            20, min_y + 18, -28,  26, min_y + 26, -22,  min_y + 20, 2,
            16, min_y + 24, -26,  22, min_y + 32, -20,  min_y + 26, 3,
            22, min_y + 8,  -32,  28, min_y + 16, -26,  min_y + 8,  4,
            21, min_y + 22, -25,   0,          0,   0,           0, 5
        };
        goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
        assert(gl_wg_vanilla_terrain_u8_chunk_beard(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_sc, beard_items, 5, padj, origins) == GL_WG_OK);
        for (int32_t s_idx = 0; s_idx < n_simd_isas; ++s_idx) {
            assert(goldleaf_worldgen_set_isa_override(simd_isas[s_idx]) == simd_isas[s_idx]);
            assert(gl_wg_vanilla_terrain_u8_chunk_beard(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_vi, beard_items, 5, padj, origins) == GL_WG_OK);
            assert(memcmp(vox_sc, vox_vi, (size_t)sections * 4096u) == 0);
        }
        digest = fnv64_bytes(digest, vox_sc, (size_t)sections * 4096u);

        goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
        assert(gl_wg_vanilla_terrain_u8_chunk(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_sc, padj, origins) == GL_WG_OK);

        if (dim == GL_WG_DIM_OVERWORLD) {
            assert(gl_wg_vanilla_structural_hash(GL_WG_DIM_OVERWORLD, GL_WG_STAGE_AQUIFER) != 0ULL);
            assert(gl_wg_vanilla_structural_hash(GL_WG_DIM_NETHER, GL_WG_STAGE_AQUIFER) == 0ULL);
            assert(gl_wg_vanilla_structural_hash(GL_WG_DIM_END, GL_WG_STAGE_AQUIFER) == 0ULL);
            uint32_t ev_sc[2048];
            uint32_t ev_vi[2048];
            int32_t cnt_sc = -1, cnt_vi = -1;
            assert(gl_wg_vanilla_apply_aquifer_chunk(GL_WG_DIM_NETHER, vox_sc, 16, min_y, -32, sections, sea, deep_y, 0, 1ULL, 2ULL, ev_sc, 2048, &cnt_sc, padj, origins) == GL_WG_ERR_INVALID_ARG);
            assert(gl_wg_vanilla_apply_aquifer_chunk(GL_WG_DIM_OVERWORLD, NULL, 16, min_y, -32, sections, sea, deep_y, 0, 1ULL, 2ULL, ev_sc, 2048, &cnt_sc, padj, origins) == GL_WG_ERR_NULL);

            goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
            assert(gl_wg_vanilla_terrain_u8_chunk(dim, 16, min_y, -32, sections, sea, deep_y, 2, vox_sc, padj, origins) == GL_WG_OK);
            assert(gl_wg_vanilla_apply_aquifer_chunk(dim, vox_sc, 16, min_y, -32, sections, sea, deep_y, 0, 0x123456789ABCDEF0ULL, 0x0FEDCBA987654321ULL, ev_sc, 2048, &cnt_sc, padj, origins) == GL_WG_OK);
            assert(cnt_sc >= 0 && cnt_sc <= 2048);
            for (size_t vi = 0; vi < (size_t)sections * 4096u; ++vi) {
                assert(vox_sc[vi] < 128u);
            }
            for (int32_t s_idx = 0; s_idx < n_simd_isas; ++s_idx) {
                assert(goldleaf_worldgen_set_isa_override(simd_isas[s_idx]) == simd_isas[s_idx]);
                assert(gl_wg_vanilla_terrain_u8_chunk(dim, 16, min_y, -32, sections, sea, deep_y, 2, vox_vi, padj, origins) == GL_WG_OK);
                assert(gl_wg_vanilla_apply_aquifer_chunk(dim, vox_vi, 16, min_y, -32, sections, sea, deep_y, 0, 0x123456789ABCDEF0ULL, 0x0FEDCBA987654321ULL, ev_vi, 2048, &cnt_vi, padj, origins) == GL_WG_OK);
                assert(cnt_sc == cnt_vi);
                assert(memcmp(vox_sc, vox_vi, (size_t)sections * 4096u) == 0);
                if (cnt_sc > 0) {
                    assert(memcmp(ev_sc, ev_vi, (size_t)cnt_sc * sizeof(uint32_t)) == 0);
                }
            }
            digest = fnv64_bytes(digest, vox_sc, (size_t)sections * 4096u);
            goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
            assert(gl_wg_vanilla_terrain_u8_chunk(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_sc, padj, origins) == GL_WG_OK);
        }

        uint8_t flag_sc = 0u, flag_vi = 0u;
        goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
        assert(gl_wg_vanilla_apply_surface_chunk(
            dim, vox_sc, meta_sc, &flag_sc, 16, min_y, -32, halo_biomes, prelim4,
            sections, min_y, 0x123456789ABCDEF0LL, hm_sc, padj, origins, clay_bands, rng_seeds, 0
        ) == GL_WG_OK);
        for (int32_t s_idx = 0; s_idx < n_simd_isas; ++s_idx) {
            assert(goldleaf_worldgen_set_isa_override(simd_isas[s_idx]) == simd_isas[s_idx]);
            assert(gl_wg_vanilla_terrain_u8_chunk(dim, 16, min_y, -32, sections, sea, deep_y, 0, vox_vi, padj, origins) == GL_WG_OK);
            assert(gl_wg_vanilla_apply_surface_chunk(
                dim, vox_vi, meta_vi, &flag_vi, 16, min_y, -32, halo_biomes, prelim4,
                sections, min_y, 0x123456789ABCDEF0LL, hm_vi, padj, origins, clay_bands, rng_seeds, 0
            ) == GL_WG_OK);
            assert(flag_sc == flag_vi);
            assert(memcmp(vox_sc, vox_vi, (size_t)sections * 4096u) == 0);
            assert(memcmp(meta_sc, meta_vi, (size_t)sections * 8u * sizeof(uint16_t)) == 0);
            assert(memcmp(hm_sc, hm_vi, 4u * 256u * sizeof(uint16_t)) == 0);
        }
        goldleaf_worldgen_set_isa_override(GL_WG_ISA_AUTO);
        digest = fnv64_bytes(digest, vox_sc, (size_t)sections * 4096u);
        digest = fnv64_bytes(digest, hm_sc, 4u * 256u * sizeof(uint16_t));
    }

    free(padj); free(origins); free(bio_sc); free(bio_vi); free(vox_sc); free(vox_vi);
    free(meta_sc); free(meta_vi); free(hm_sc); free(hm_vi); free(halo_biomes);

    /* Native C11 Cave + Canyon carver mask parity & bounds check */
    GlCarverSpec cspecs[2];
    memset(cspecs, 0, sizeof(cspecs));
    cspecs[0].base_seed = 42424242LL;
    cspecs[0].x_scale = 0x5A17B93E12345679LL;
    cspecs[0].z_scale = 0x2F4C81A098765433LL;
    cspecs[0].kind = GL_CARVER_KIND_CAVE;
    cspecs[0].max_dist = 112;
    cspecs[0].probability = 0.25f;
    cspecs[0].y_min = -56;
    cspecs[0].y_max = 180;
    cspecs[0].flags = GL_CARVER_FLAG_WEIRD_THICKNESS_BIAS;
    cspecs[0].count_kind = GL_INT_PROV_VERY_BIASED;
    cspecs[0].count_p0 = 1;
    cspecs[0].count_p1 = 15;
    cspecs[0].fp[0] = (GlFloatProv){ GL_FLT_PROV_UNIFORM, 0.7f, 0.7f, 0.0f, 0.0f };
    cspecs[0].fp[1] = (GlFloatProv){ GL_FLT_PROV_UNIFORM, 0.8f, 0.5f, 0.0f, 0.0f };
    cspecs[0].fp[2] = (GlFloatProv){ GL_FLT_PROV_CONST, 1.0f, 0.0f, 0.0f, 0.0f };
    cspecs[0].fp[3] = (GlFloatProv){ GL_FLT_PROV_UNIFORM, -1.0f, 0.6f, 0.0f, 0.0f };
    cspecs[0].fp[4] = (GlFloatProv){ GL_FLT_PROV_CONST, 0.5f, 0.0f, 0.0f, 0.0f };
    cspecs[0].fp[5] = (GlFloatProv){ GL_FLT_PROV_TRAPEZOID, 0.0f, 2.0f, 0.5f, 0.0f };

    cspecs[1].base_seed = 42424243LL;
    cspecs[1].x_scale = 0x13579BDF2468ACE1LL;
    cspecs[1].z_scale = 0x71B3D5F702468AC5LL;
    cspecs[1].kind = GL_CARVER_KIND_CANYON;
    cspecs[1].max_dist = 112;
    cspecs[1].probability = 0.15f;
    cspecs[1].y_min = 10;
    cspecs[1].y_max = 67;
    cspecs[1].width_smoothness = 3;
    cspecs[1].vrad_default_factor = 1.0f;
    cspecs[1].vrad_center_factor = 0.0f;
    cspecs[1].fp[0] = (GlFloatProv){ GL_FLT_PROV_UNIFORM, -0.125f, 0.25f, 0.0f, 0.0f };
    cspecs[1].fp[1] = (GlFloatProv){ GL_FLT_PROV_CONST, 3.0f, 0.0f, 0.0f, 0.0f };
    cspecs[1].fp[2] = (GlFloatProv){ GL_FLT_PROV_TRAPEZOID, 0.0f, 6.0f, 2.0f, 0.0f };
    cspecs[1].fp[3] = (GlFloatProv){ GL_FLT_PROV_UNIFORM, 0.75f, 0.5f, 0.0f, 0.0f };
    cspecs[1].fp[4] = (GlFloatProv){ GL_FLT_PROV_CLAMPED_NORMAL, 1.0f, 0.1f, 0.75f, 1.25f };

    uint32_t col_masks[256 * 12];
    int32_t any_carved = 0;
    assert(gl_wg_carver_mask_chunk(NULL, 2, 0, 0, -64, 384, -63, 312, 12, col_masks, &any_carved) == GL_WG_ERR_NULL);
    assert(gl_wg_carver_mask_chunk(cspecs, 2, 0, 0, -64, 384, -65, 312, 12, col_masks, &any_carved) == GL_WG_ERR_BOUNDS);
    int32_t carved_chunks = 0;
    for (int32_t cx = -2; cx <= 2; ++cx) {
        for (int32_t cz = -2; cz <= 2; ++cz) {
            assert(gl_wg_carver_mask_chunk(cspecs, 2, cx, cz, -64, 384, -63, 312, 12, col_masks, &any_carved) == GL_WG_OK);
            carved_chunks += any_carved;
            digest = fnv64_bytes(digest, col_masks, sizeof(col_masks));
        }
    }
    assert(carved_chunks > 0);

    printf("goldleaf_worldgen_vanilla_test PASS (active_isa=%d, abi=%d, CROSS_ARCH_WG_FNV64=%016llx)\n",
           goldleaf_worldgen_active_isa(), goldleaf_worldgen_abi_version(), (unsigned long long)digest);
    return 0;
}
