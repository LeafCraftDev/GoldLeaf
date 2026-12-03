#include "goldleaf_worldgen_vanilla.h"
#include "vanilla/gl_vanilla_hashes.h"
#include "vanilla/gl_vanilla_bundle_decls.h"

#include <math.h>
#include <string.h>

#if defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#if defined(_MSC_VER)
#include <intrin.h>
#elif defined(__x86_64__)
#include <cpuid.h>
#include <immintrin.h>
#endif

static INIT_ONCE g_wg_isa_once = INIT_ONCE_STATIC_INIT;
static volatile LONG g_wg_detected_isa = GL_WG_ISA_SCALAR;
static volatile LONG g_wg_override_isa = GL_WG_ISA_AUTO;

static int32_t detect_wg_isa_impl(void) {
    int32_t detected = GL_WG_ISA_SCALAR;
#if defined(_MSC_VER) && defined(_M_X64)
    int info[4] = {0, 0, 0, 0};
    __cpuid(info, 0);
    if (info[0] >= 7) {
        __cpuidex(info, 1, 0);
        const int has_osxsave = (info[2] & (1 << 27)) != 0;
        const int has_avx = (info[2] & (1 << 28)) != 0;
        const int has_fma = (info[2] & (1 << 12)) != 0;
        if (has_osxsave && has_avx && has_fma) {
            const uint64_t xcr0 = _xgetbv(0);
            if ((xcr0 & 0x6ULL) == 0x6ULL) {
                __cpuidex(info, 7, 0);
                const int has_avx2 = (info[1] & (1 << 5)) != 0;
                const int has_bmi2 = (info[1] & (1 << 8)) != 0;
                if (has_avx2 && has_bmi2) {
                    detected = GL_WG_ISA_AVX2;
                }
            }
        }
    }
#elif defined(__x86_64__)
    unsigned int eax = 0, ebx = 0, ecx = 0, edx = 0;
    if (__get_cpuid_max(0, NULL) >= 7) {
        __cpuid_count(1, 0, eax, ebx, ecx, edx);
        const int has_osxsave = (ecx & (1u << 27)) != 0;
        const int has_avx = (ecx & (1u << 28)) != 0;
        const int has_fma = (ecx & (1u << 12)) != 0;
        if (has_osxsave && has_avx && has_fma) {
            unsigned int xcr0_lo = 0, xcr0_hi = 0;
            __asm__ volatile("xgetbv" : "=a"(xcr0_lo), "=d"(xcr0_hi) : "c"(0));
            if ((xcr0_lo & 0x6u) == 0x6u) {
                __cpuid_count(7, 0, eax, ebx, ecx, edx);
                const int has_avx2 = (ebx & (1u << 5)) != 0;
                const int has_bmi2 = (ebx & (1u << 8)) != 0;
                if (has_avx2 && has_bmi2) {
                    detected = GL_WG_ISA_AVX2;
                }
            }
        }
    }
#endif
    return detected;
}

static BOOL CALLBACK detect_wg_isa_win(PINIT_ONCE once, PVOID param, PVOID* ctx) {
    (void)once; (void)param; (void)ctx;
    InterlockedExchange(&g_wg_detected_isa, (LONG)detect_wg_isa_impl());
    return TRUE;
}

static inline int32_t resolve_wg_isa(void) {
    InitOnceExecuteOnce(&g_wg_isa_once, detect_wg_isa_win, NULL, NULL);
    const int32_t ov = (int32_t)InterlockedCompareExchange(&g_wg_override_isa, 0, 0);
    const int32_t det = (int32_t)InterlockedCompareExchange(&g_wg_detected_isa, 0, 0);
    if (ov == GL_WG_ISA_SCALAR) {
        return GL_WG_ISA_SCALAR;
    }
    if (ov == GL_WG_ISA_AVX2 && det >= GL_WG_ISA_AVX2) {
        return GL_WG_ISA_AVX2;
    }
    return det;
}

GL_WG_EXPORT int32_t goldleaf_worldgen_set_isa_override(int32_t isa) {
    InitOnceExecuteOnce(&g_wg_isa_once, detect_wg_isa_win, NULL, NULL);
    if (isa != GL_WG_ISA_AUTO && isa != GL_WG_ISA_SCALAR && isa != GL_WG_ISA_AVX2) {
        return GL_WG_ERR_INVALID_ARG;
    }
    InterlockedExchange(&g_wg_override_isa, (LONG)isa);
    return resolve_wg_isa();
}
#else
#include <pthread.h>
#include <stdatomic.h>

#if defined(__x86_64__) || defined(_M_X64)
#include <cpuid.h>
#include <immintrin.h>
#endif

static pthread_once_t g_wg_isa_once = PTHREAD_ONCE_INIT;
static _Atomic int32_t g_wg_detected_isa = GL_WG_ISA_SCALAR;
static _Atomic int32_t g_wg_override_isa = GL_WG_ISA_AUTO;

static void detect_wg_isa_once(void) {
    int32_t detected = GL_WG_ISA_SCALAR;
#if defined(__x86_64__) || defined(_M_X64)
    unsigned int eax = 0, ebx = 0, ecx = 0, edx = 0;
    if (__get_cpuid_max(0, NULL) >= 7) {
        __cpuid_count(1, 0, eax, ebx, ecx, edx);
        const int has_osxsave = (ecx & (1u << 27)) != 0;
        const int has_avx = (ecx & (1u << 28)) != 0;
        const int has_fma = (ecx & (1u << 12)) != 0;
        if (has_osxsave && has_avx && has_fma) {
            unsigned int xcr0_lo = 0, xcr0_hi = 0;
            __asm__ volatile("xgetbv" : "=a"(xcr0_lo), "=d"(xcr0_hi) : "c"(0));
            const int os_avx = (xcr0_lo & 0x6u) == 0x6u;
            if (os_avx) {
                __cpuid_count(7, 0, eax, ebx, ecx, edx);
                const int has_avx2 = (ebx & (1u << 5)) != 0;
                const int has_bmi2 = (ebx & (1u << 8)) != 0;
                if (has_avx2 && has_bmi2) {
                    detected = GL_WG_ISA_AVX2;
                }
            }
        }
    }
#endif
    atomic_store_explicit(&g_wg_detected_isa, detected, memory_order_release);
}

static inline int32_t resolve_wg_isa(void) {
    pthread_once(&g_wg_isa_once, detect_wg_isa_once);
    const int32_t ov = atomic_load_explicit(&g_wg_override_isa, memory_order_acquire);
    const int32_t det = atomic_load_explicit(&g_wg_detected_isa, memory_order_acquire);
    if (ov == GL_WG_ISA_SCALAR) {
        return GL_WG_ISA_SCALAR;
    }
    if (ov == GL_WG_ISA_AVX2 && det >= GL_WG_ISA_AVX2) {
        return GL_WG_ISA_AVX2;
    }
    return det;
}

GL_WG_EXPORT int32_t goldleaf_worldgen_set_isa_override(int32_t isa) {
    pthread_once(&g_wg_isa_once, detect_wg_isa_once);
    if (isa != GL_WG_ISA_AUTO && isa != GL_WG_ISA_SCALAR && isa != GL_WG_ISA_AVX2) {
        return GL_WG_ERR_INVALID_ARG;
    }
    atomic_store_explicit(&g_wg_override_isa, isa, memory_order_release);
    return resolve_wg_isa();
}
#endif

GL_WG_EXPORT int32_t goldleaf_worldgen_abi_version(void) {
    return GOLDLEAF_WORLDGEN_ABI_VERSION;
}

GL_WG_EXPORT int32_t goldleaf_worldgen_active_isa(void) {
    return resolve_wg_isa();
}

/* Deterministic SplitMix64 lattice hash matching Java reference exactly (UBSan-clean). */
static inline float gl_wg_lattice_noise(int64_t x, int64_t y, int64_t z, int64_t seed) {
    uint64_t h = (uint64_t)seed
        ^ ((uint64_t)x * 0x9E3779B97F4A7C15ULL)
        ^ ((uint64_t)y * 0xBF58476D1CE4E5B9ULL)
        ^ ((uint64_t)z * 0x94D049BB133111EBULL);
    h = (h ^ (h >> 30)) * 0xBF58476D1CE4E5B9ULL;
    h = (h ^ (h >> 27)) * 0x94D049BB133111EBULL;
    h = h ^ (h >> 31);
    /* Map top 24 bits to [-1.0f, +1.0f] */
    const uint32_t u24 = (uint32_t)(h >> 40);
    return ((float)u24 * (1.0f / 8388608.0f)) - 1.0f;
}

static inline float gl_wg_eval_point_scalar(
    int32_t dimension_id,
    int64_t world_seed,
    int64_t wx,
    int64_t wy,
    int64_t wz
) {
    const float n_coarse = gl_wg_lattice_noise(wx >> 4, wy >> 4, wz >> 4, world_seed);
    const float n_detail = gl_wg_lattice_noise(wx >> 2, wy >> 2, wz >> 2, world_seed ^ 0x517CC1B727220A95LL);
    const float noise = n_coarse * 0.75f + n_detail * 0.25f;

    if (dimension_id == GL_WG_DIM_OVERWORLD) {
        const float height_bias = (64.0f - (float)wy) * 0.03125f;
        return height_bias + noise;
    }
    if (dimension_id == GL_WG_DIM_NETHER) {
        /* Floor + ceiling enclosure with open middle cavern */
        const float dy = fabsf((float)wy - 64.0f) * 0.03125f;
        return (dy - 0.65f) + noise * 0.6f;
    }
    /* GL_WG_DIM_END: central island radial falloff */
    const float fx = (float)wx * 0.015625f;
    const float fz = (float)wz * 0.015625f;
    const float dist = sqrtf(fx * fx + fz * fz);
    const float fy = fabsf((float)wy - 60.0f) * 0.04f;
    return (1.2f - dist * 0.5f - fy) + noise * 0.4f;
}

static void gl_wg_trilinear_scalar(
    const float* __restrict__ corners,
    int32_t section_min_y,
    int32_t sea_level,
    uint16_t* __restrict__ out_ordinals,
    int32_t* __restrict__ out_non_air
) {
    int32_t non_air = 0;
    for (int32_t cy = 0; cy < 4; ++cy) {
        for (int32_t cz = 0; cz < 4; ++cz) {
            for (int32_t cx = 0; cx < 4; ++cx) {
                const float c000 = corners[((cy * 5 + cz) * 5) + cx];
                const float c100 = corners[((cy * 5 + cz) * 5) + cx + 1];
                const float c001 = corners[((cy * 5 + cz + 1) * 5) + cx];
                const float c101 = corners[((cy * 5 + cz + 1) * 5) + cx + 1];
                const float c010 = corners[(((cy + 1) * 5 + cz) * 5) + cx];
                const float c110 = corners[(((cy + 1) * 5 + cz) * 5) + cx + 1];
                const float c011 = corners[(((cy + 1) * 5 + cz + 1) * 5) + cx];
                const float c111 = corners[(((cy + 1) * 5 + cz + 1) * 5) + cx + 1];

                for (int32_t dy = 0; dy < 4; ++dy) {
                    const float ty = (float)dy * 0.25f;
                    const float y00 = c000 + (c010 - c000) * ty;
                    const float y10 = c100 + (c110 - c100) * ty;
                    const float y01 = c001 + (c011 - c001) * ty;
                    const float y11 = c101 + (c111 - c101) * ty;
                    const int32_t ly = (cy << 2) | dy;
                    const int32_t world_y = section_min_y + ly;

                    for (int32_t dz = 0; dz < 4; ++dz) {
                        const float tz = (float)dz * 0.25f;
                        const float z0 = y00 + (y01 - y00) * tz;
                        const float z1 = y10 + (y11 - y10) * tz;
                        const int32_t lz = (cz << 2) | dz;
                        const int32_t row_idx = (ly << 8) | (lz << 4) | (cx << 2);

                        for (int32_t dx = 0; dx < 4; ++dx) {
                            const float tx = (float)dx * 0.25f;
                            const float d = z0 + (z1 - z0) * tx;
                            uint16_t ord;
                            if (d > 0.0f) {
                                ord = 1u;
                                ++non_air;
                            } else if (world_y < sea_level) {
                                ord = 2u;
                                ++non_air;
                            } else {
                                ord = 0u;
                            }
                            out_ordinals[row_idx + dx] = ord;
                        }
                    }
                }
            }
        }
    }
    *out_non_air = non_air;
}

#if defined(__x86_64__) || defined(_M_X64)
#if !defined(_MSC_VER)
__attribute__((target("avx2,fma")))
#endif
static void gl_wg_trilinear_avx2(
    const float* __restrict__ corners,
    int32_t section_min_y,
    int32_t sea_level,
    uint16_t* __restrict__ out_ordinals,
    int32_t* __restrict__ out_non_air
) {
    const __m128 v_tx = _mm_setr_ps(0.0f, 0.25f, 0.5f, 0.75f);
    const __m128 v_zero = _mm_setzero_ps();
    int32_t non_air = 0;

    for (int32_t cy = 0; cy < 4; ++cy) {
        for (int32_t cz = 0; cz < 4; ++cz) {
            for (int32_t cx = 0; cx < 4; ++cx) {
                const float c000 = corners[((cy * 5 + cz) * 5) + cx];
                const float c100 = corners[((cy * 5 + cz) * 5) + cx + 1];
                const float c001 = corners[((cy * 5 + cz + 1) * 5) + cx];
                const float c101 = corners[((cy * 5 + cz + 1) * 5) + cx + 1];
                const float c010 = corners[(((cy + 1) * 5 + cz) * 5) + cx];
                const float c110 = corners[(((cy + 1) * 5 + cz) * 5) + cx + 1];
                const float c011 = corners[(((cy + 1) * 5 + cz + 1) * 5) + cx];
                const float c111 = corners[(((cy + 1) * 5 + cz + 1) * 5) + cx + 1];

                for (int32_t dy = 0; dy < 4; ++dy) {
                    const float ty = (float)dy * 0.25f;
                    const float y00 = c000 + (c010 - c000) * ty;
                    const float y10 = c100 + (c110 - c100) * ty;
                    const float y01 = c001 + (c011 - c001) * ty;
                    const float y11 = c101 + (c111 - c101) * ty;
                    const int32_t ly = (cy << 2) | dy;
                    const int32_t world_y = section_min_y + ly;
                    const uint16_t fluid_or_air = (world_y < sea_level) ? 2u : 0u;

                    for (int32_t dz = 0; dz < 4; ++dz) {
                        const float tz = (float)dz * 0.25f;
                        const float z0 = y00 + (y01 - y00) * tz;
                        const float z1 = y10 + (y11 - y10) * tz;
                        const int32_t lz = (cz << 2) | dz;
                        const int32_t row_idx = (ly << 8) | (lz << 4) | (cx << 2);

                        /* Vectorized 4-lane X interpolation with identical arithmetic to scalar */
                        const __m128 v_z0 = _mm_set1_ps(z0);
                        const __m128 v_dz = _mm_set1_ps(z1 - z0);
                        const __m128 v_d = _mm_add_ps(v_z0, _mm_mul_ps(v_dz, v_tx));
                        const int mask = _mm_movemask_ps(_mm_cmpgt_ps(v_d, v_zero));

                        for (int32_t dx = 0; dx < 4; ++dx) {
                            const uint16_t ord = ((mask >> dx) & 1) ? 1u : fluid_or_air;
                            out_ordinals[row_idx + dx] = ord;
                            non_air += (ord != 0u) ? 1 : 0;
                        }
                    }
                }
            }
        }
    }
    *out_non_air = non_air;
}
#endif

GL_WG_EXPORT int32_t gl_wg_vanilla_eval_density_grid(
    int32_t dimension_id,
    int64_t world_seed,
    int32_t origin_x,
    int32_t origin_y,
    int32_t origin_z,
    int32_t step_xz,
    int32_t step_y,
    int32_t dim_x,
    int32_t dim_y,
    int32_t dim_z,
    float* __restrict__ out_density,
    int32_t out_len
) {
    if (out_density == NULL) {
        return GL_WG_ERR_NULL;
    }
    if (dimension_id < GL_WG_DIM_OVERWORLD || dimension_id > GL_WG_DIM_END
        || step_xz <= 0 || step_y <= 0 || dim_x <= 0 || dim_y <= 0 || dim_z <= 0) {
        return GL_WG_ERR_INVALID_ARG;
    }
    const int64_t total = (int64_t)dim_x * (int64_t)dim_y * (int64_t)dim_z;
    if (total <= 0 || total > (int64_t)out_len) {
        return GL_WG_ERR_OUTPUT_TOO_SMALL;
    }

    for (int32_t gy = 0; gy < dim_y; ++gy) {
        const int64_t wy = (int64_t)origin_y + (int64_t)gy * (int64_t)step_y;
        for (int32_t gz = 0; gz < dim_z; ++gz) {
            const int64_t wz = (int64_t)origin_z + (int64_t)gz * (int64_t)step_xz;
            const size_t row_base = ((size_t)gy * (size_t)dim_z + (size_t)gz) * (size_t)dim_x;
            for (int32_t gx = 0; gx < dim_x; ++gx) {
                const int64_t wx = (int64_t)origin_x + (int64_t)gx * (int64_t)step_xz;
                out_density[row_base + (size_t)gx] = gl_wg_eval_point_scalar(dimension_id, world_seed, wx, wy, wz);
            }
        }
    }
    return GL_WG_OK;
}

GL_WG_EXPORT int32_t gl_wg_vanilla_trilinear_section_fill(
    const float* __restrict__ corner_density_5x5x5,
    int32_t corner_len,
    int32_t section_min_y,
    int32_t sea_level,
    uint16_t* __restrict__ out_ordinals_4096,
    int32_t out_len,
    int32_t* __restrict__ out_non_air_count
) {
    if (corner_density_5x5x5 == NULL || out_ordinals_4096 == NULL || out_non_air_count == NULL) {
        return GL_WG_ERR_NULL;
    }
    if (corner_len < 125) {
        return GL_WG_ERR_BOUNDS;
    }
    if (out_len < 4096) {
        return GL_WG_ERR_OUTPUT_TOO_SMALL;
    }

#if defined(__x86_64__) || defined(_M_X64)
    if (resolve_wg_isa() >= GL_WG_ISA_AVX2) {
        gl_wg_trilinear_avx2(corner_density_5x5x5, section_min_y, sea_level, out_ordinals_4096, out_non_air_count);
        return GL_WG_OK;
    }
#endif
    gl_wg_trilinear_scalar(corner_density_5x5x5, section_min_y, sea_level, out_ordinals_4096, out_non_air_count);
    return GL_WG_OK;
}

GL_WG_EXPORT int32_t gl_wg_vanilla_pack_section_flat_bitpack(
    const uint16_t* __restrict__ ordinals_4096,
    int32_t ordinals_len,
    int32_t bits_per_entry,
    uint8_t* __restrict__ out_bytes,
    int32_t out_capacity,
    int32_t* __restrict__ out_written_bytes
) {
    if (ordinals_4096 == NULL || out_bytes == NULL || out_written_bytes == NULL) {
        return GL_WG_ERR_NULL;
    }
    if (ordinals_len < 4096) {
        return GL_WG_ERR_BOUNDS;
    }
    if (bits_per_entry < 1 || bits_per_entry > 12) {
        return GL_WG_ERR_INVALID_ARG;
    }
    const int32_t total_bits = 4096 * bits_per_entry;
    const int32_t needed_bytes = (total_bits + 7) >> 3;
    if (out_capacity < needed_bytes) {
        return GL_WG_ERR_OUTPUT_TOO_SMALL;
    }

    memset(out_bytes, 0, (size_t)needed_bytes);
    const uint32_t mask = (1u << (uint32_t)bits_per_entry) - 1u;
    uint64_t bit_pos = 0;
    for (int32_t i = 0; i < 4096; ++i) {
        const uint32_t val = ((uint32_t)ordinals_4096[i]) & mask;
        const size_t byte_idx = (size_t)(bit_pos >> 3);
        const uint32_t bit_off = (uint32_t)(bit_pos & 7u);
        uint32_t shifted = val << bit_off;
        out_bytes[byte_idx] |= (uint8_t)(shifted & 0xFFu);
        if (bit_off + (uint32_t)bits_per_entry > 8u) {
            out_bytes[byte_idx + 1] |= (uint8_t)((shifted >> 8) & 0xFFu);
            if (bit_off + (uint32_t)bits_per_entry > 16u) {
                out_bytes[byte_idx + 2] |= (uint8_t)((shifted >> 16) & 0xFFu);
            }
        }
        bit_pos += (uint64_t)bits_per_entry;
    }
    *out_written_bytes = needed_bytes;
    return GL_WG_OK;
}

GL_WG_EXPORT uint64_t gl_wg_vanilla_structural_hash(
    int32_t dimension_id,
    int32_t stage_id
) {
    if (dimension_id == GL_WG_DIM_OVERWORLD) {
        if (stage_id == GL_WG_STAGE_BIOME) return GL_VANILLA_HASH_OW_BIOME;
        if (stage_id == GL_WG_STAGE_TERRAIN) return GL_VANILLA_HASH_OW_TERRAIN;
        if (stage_id == GL_WG_STAGE_SURFACE) return GL_VANILLA_HASH_OW_SURFACE;
    } else if (dimension_id == GL_WG_DIM_NETHER) {
        if (stage_id == GL_WG_STAGE_BIOME) return GL_VANILLA_HASH_NE_BIOME;
        if (stage_id == GL_WG_STAGE_TERRAIN) return GL_VANILLA_HASH_NE_TERRAIN;
        if (stage_id == GL_WG_STAGE_SURFACE) return GL_VANILLA_HASH_NE_SURFACE;
    } else if (dimension_id == GL_WG_DIM_END) {
        if (stage_id == GL_WG_STAGE_BIOME) return GL_VANILLA_HASH_EN_BIOME;
        if (stage_id == GL_WG_STAGE_TERRAIN) return GL_VANILLA_HASH_EN_TERRAIN;
        if (stage_id == GL_WG_STAGE_SURFACE) return GL_VANILLA_HASH_EN_SURFACE;
    }
    return 0ULL;
}

GL_WG_EXPORT int32_t gl_wg_vanilla_biome_rtree_chunk(
    int32_t dimension_id,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t quart_size_y,
    uint8_t* GL_WG_RESTRICT out_biomes,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins
) {
    if (out_biomes == NULL || gl_perlin_padj_all == NULL || gl_perlin_origins == NULL) {
        return GL_WG_ERR_NULL;
    }
#if defined(__x86_64__) || defined(_M_X64)
    if (resolve_wg_isa() >= GL_WG_ISA_AVX2) {
        if (dimension_id == GL_WG_DIM_OVERWORLD) {
            return gl_v_ow_biome_rtree_chunk_avx2(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
        }
        if (dimension_id == GL_WG_DIM_NETHER) {
            return gl_v_ne_biome_rtree_chunk_avx2(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
        }
        return GL_WG_ERR_INVALID_ARG;
    }
#endif
    if (dimension_id == GL_WG_DIM_OVERWORLD) {
        return gl_v_ow_biome_rtree_chunk_scalar(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
    }
    if (dimension_id == GL_WG_DIM_NETHER) {
        return gl_v_ne_biome_rtree_chunk_scalar(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
    }
    return GL_WG_ERR_INVALID_ARG;
}

GL_WG_EXPORT int32_t gl_wg_vanilla_terrain_u8_chunk(
    int32_t dimension_id,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint8_t* GL_WG_RESTRICT out_voxels,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins
) {
    if (out_voxels == NULL || gl_perlin_padj_all == NULL || gl_perlin_origins == NULL) {
        return GL_WG_ERR_NULL;
    }
#if defined(__x86_64__) || defined(_M_X64)
    if (resolve_wg_isa() >= GL_WG_ISA_AVX2) {
        if (dimension_id == GL_WG_DIM_OVERWORLD) {
            return gl_v_ow_terrain_u8_chunk_avx2(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
        }
        if (dimension_id == GL_WG_DIM_NETHER) {
            return gl_v_ne_terrain_u8_chunk_avx2(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
        }
        if (dimension_id == GL_WG_DIM_END) {
            return gl_v_en_terrain_u8_chunk_avx2(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
        }
        return GL_WG_ERR_INVALID_ARG;
    }
#endif
    if (dimension_id == GL_WG_DIM_OVERWORLD) {
        return gl_v_ow_terrain_u8_chunk_scalar(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
    }
    if (dimension_id == GL_WG_DIM_NETHER) {
        return gl_v_ne_terrain_u8_chunk_scalar(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
    }
    if (dimension_id == GL_WG_DIM_END) {
        return gl_v_en_terrain_u8_chunk_scalar(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
    }
    return GL_WG_ERR_INVALID_ARG;
}

GL_WG_EXPORT int32_t gl_wg_vanilla_apply_surface_chunk(
    int32_t dimension_id,
    uint8_t* GL_WG_RESTRICT out_voxels,
    uint16_t* GL_WG_RESTRICT out_meta,
    uint8_t* GL_WG_RESTRICT out_chunk_flag,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    const uint8_t* GL_WG_RESTRICT chunk_biomes,
    const float* GL_WG_RESTRICT prelim_corners4,
    int32_t section_count,
    int32_t min_block_y,
    int64_t biome_zoom_seed,
    uint16_t* GL_WG_RESTRICT out_heightmaps,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins,
    const uint8_t* GL_WG_RESTRICT gl_clay_bands,
    const uint64_t* GL_WG_RESTRICT gl_rng_seeds,
    int32_t generate_flat_bedrock
) {
    if (out_voxels == NULL || out_meta == NULL || out_chunk_flag == NULL || chunk_biomes == NULL
        || prelim_corners4 == NULL || gl_perlin_padj_all == NULL || gl_perlin_origins == NULL
        || gl_clay_bands == NULL || gl_rng_seeds == NULL) {
        return GL_WG_ERR_NULL;
    }
#if defined(__x86_64__) || defined(_M_X64)
    if (resolve_wg_isa() >= GL_WG_ISA_AVX2) {
        if (dimension_id == GL_WG_DIM_OVERWORLD) {
            return gl_v_ow_apply_surface_chunk_avx2(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
        }
        if (dimension_id == GL_WG_DIM_NETHER) {
            return gl_v_ne_apply_surface_chunk_avx2(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
        }
        if (dimension_id == GL_WG_DIM_END) {
            return gl_v_en_apply_surface_chunk_avx2(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
        }
        return GL_WG_ERR_INVALID_ARG;
    }
#endif
    if (dimension_id == GL_WG_DIM_OVERWORLD) {
        return gl_v_ow_apply_surface_chunk_scalar(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
    }
    if (dimension_id == GL_WG_DIM_NETHER) {
        return gl_v_ne_apply_surface_chunk_scalar(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
    }
    if (dimension_id == GL_WG_DIM_END) {
        return gl_v_en_apply_surface_chunk_scalar(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
    }
    return GL_WG_ERR_INVALID_ARG;
}
