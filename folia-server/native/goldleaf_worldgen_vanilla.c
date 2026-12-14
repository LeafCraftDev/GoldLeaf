#include "goldleaf_worldgen_vanilla.h"
#include "vanilla/gl_vanilla_hashes.h"
#include "vanilla/gl_vanilla_bundle_decls.h"

#include <math.h>
#include <string.h>

#if defined(__x86_64__) || defined(_M_X64)
static inline int32_t gl_wg_x86_isa_rank(int32_t isa) {
    switch (isa) {
        case GL_WG_ISA_SCALAR: return 0;
        case GL_WG_ISA_AVX2: return 1;
        case GL_WG_ISA_AVX512: return 2;
        default: return -1;
    }
}
#endif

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
                const uint32_t ebx = (uint32_t)info[1];
                const int has_avx2 = (ebx & (1u << 5)) != 0u;
                const int has_bmi2 = (ebx & (1u << 8)) != 0u;
                if (has_avx2 && has_bmi2) {
                    detected = GL_WG_ISA_AVX2;
                    if ((xcr0 & 0xE6ULL) == 0xE6ULL) {
                        const uint32_t avx512_base = (1u << 16) | (1u << 17) | (1u << 28) | (1u << 30) | (1u << 31);
                        if ((ebx & avx512_base) == avx512_base) {
                            detected = GL_WG_ISA_AVX512;
                        }
                    }
                }
            }
        }
    }
#elif defined(__x86_64__)
    unsigned int eax = 0, ebx = 0, ecx = 0, edx = 0;
    if (__get_cpuid_max(0, NULL) >= 7) {
        __cpuid_count(1, 0, eax, ebx, ecx, edx);
        const int has_osxsave = (ecx & (1u << 27)) != 0u;
        const int has_avx = (ecx & (1u << 28)) != 0u;
        const int has_fma = (ecx & (1u << 12)) != 0u;
        if (has_osxsave && has_avx && has_fma) {
            unsigned int xcr0_lo = 0, xcr0_hi = 0;
            __asm__ volatile("xgetbv" : "=a"(xcr0_lo), "=d"(xcr0_hi) : "c"(0));
            if ((xcr0_lo & 0x6u) == 0x6u) {
                __cpuid_count(7, 0, eax, ebx, ecx, edx);
                const int has_avx2 = (ebx & (1u << 5)) != 0u;
                const int has_bmi2 = (ebx & (1u << 8)) != 0u;
                if (has_avx2 && has_bmi2) {
                    detected = GL_WG_ISA_AVX2;
                    if ((xcr0_lo & 0xE6u) == 0xE6u) {
                        const unsigned int avx512_base = (1u << 16) | (1u << 17) | (1u << 28) | (1u << 30) | (1u << 31);
                        if ((ebx & avx512_base) == avx512_base) {
                            detected = GL_WG_ISA_AVX512;
                        }
                    }
                }
            }
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    detected = GL_WG_ISA_NEON;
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
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t ov_rank = gl_wg_x86_isa_rank(ov);
        const int32_t det_rank = gl_wg_x86_isa_rank(det);
        if (ov_rank > 0 && ov_rank <= det_rank) {
            return ov;
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (ov == GL_WG_ISA_NEON && det == GL_WG_ISA_NEON) {
        return GL_WG_ISA_NEON;
    }
#endif
    return det;
}

GL_WG_EXPORT int32_t goldleaf_worldgen_set_isa_override(int32_t isa) {
    InitOnceExecuteOnce(&g_wg_isa_once, detect_wg_isa_win, NULL, NULL);
    const int32_t det = (int32_t)InterlockedCompareExchange(&g_wg_detected_isa, 0, 0);
    if (isa == GL_WG_ISA_AUTO || isa == GL_WG_ISA_SCALAR) {
        InterlockedExchange(&g_wg_override_isa, (LONG)isa);
        return resolve_wg_isa();
    }
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t req_rank = gl_wg_x86_isa_rank(isa);
        const int32_t det_rank = gl_wg_x86_isa_rank(det);
        if (req_rank > 0 && req_rank <= det_rank) {
            InterlockedExchange(&g_wg_override_isa, (LONG)isa);
            return resolve_wg_isa();
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa == GL_WG_ISA_NEON && det == GL_WG_ISA_NEON) {
        InterlockedExchange(&g_wg_override_isa, (LONG)isa);
        return resolve_wg_isa();
    }
#endif
    return GL_WG_ERR_INVALID_ARG;
}
#else
#include <stdatomic.h>

#if defined(__x86_64__) || defined(_M_X64)
#include <cpuid.h>
#include <immintrin.h>
#elif defined(__aarch64__) || defined(_M_ARM64)
#include <arm_neon.h>
#if defined(__linux__)
#include <sys/auxv.h>
#endif
#endif

static inline void gl_wg_call_once(_Atomic int32_t* state, void (*fn)(void)) {
    if (atomic_load_explicit(state, memory_order_acquire) == 2) {
        return;
    }
    int32_t expected = 0;
    if (atomic_compare_exchange_strong_explicit(
            state, &expected, 1, memory_order_acq_rel, memory_order_acquire)) {
        fn();
        atomic_store_explicit(state, 2, memory_order_release);
        return;
    }
    while (atomic_load_explicit(state, memory_order_acquire) != 2) {
#if defined(__x86_64__) || defined(_M_X64)
        __asm__ volatile("pause" ::: "memory");
#elif defined(__aarch64__) || defined(_M_ARM64)
        __asm__ volatile("yield" ::: "memory");
#endif
    }
}

static _Atomic int32_t g_wg_isa_once = 0;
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
                const int has_avx2 = (ebx & (1u << 5)) != 0u;
                const int has_bmi2 = (ebx & (1u << 8)) != 0u;
                if (has_avx2 && has_bmi2) {
                    detected = GL_WG_ISA_AVX2;
                    if ((xcr0_lo & 0xE6u) == 0xE6u) {
                        const unsigned int avx512_base = (1u << 16) | (1u << 17) | (1u << 28) | (1u << 30) | (1u << 31);
                        if ((ebx & avx512_base) == avx512_base) {
                            detected = GL_WG_ISA_AVX512;
                        }
                    }
                }
            }
        }
    }
#elif defined(__aarch64__)
#if defined(__linux__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
    if ((hwcap & (1UL << 1)) != 0UL) {
        detected = GL_WG_ISA_NEON;
    }
#else
    detected = GL_WG_ISA_NEON;
#endif
#endif
    atomic_store_explicit(&g_wg_detected_isa, detected, memory_order_release);
}

static inline int32_t resolve_wg_isa(void) {
    gl_wg_call_once(&g_wg_isa_once, detect_wg_isa_once);
    const int32_t ov = atomic_load_explicit(&g_wg_override_isa, memory_order_acquire);
    const int32_t det = atomic_load_explicit(&g_wg_detected_isa, memory_order_acquire);
    if (ov == GL_WG_ISA_SCALAR) {
        return GL_WG_ISA_SCALAR;
    }
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t ov_rank = gl_wg_x86_isa_rank(ov);
        const int32_t det_rank = gl_wg_x86_isa_rank(det);
        if (ov_rank > 0 && ov_rank <= det_rank) {
            return ov;
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (ov == GL_WG_ISA_NEON && det == GL_WG_ISA_NEON) {
        return GL_WG_ISA_NEON;
    }
#endif
    return det;
}

GL_WG_EXPORT int32_t goldleaf_worldgen_set_isa_override(int32_t isa) {
    gl_wg_call_once(&g_wg_isa_once, detect_wg_isa_once);
    const int32_t det = atomic_load_explicit(&g_wg_detected_isa, memory_order_acquire);
    if (isa == GL_WG_ISA_AUTO || isa == GL_WG_ISA_SCALAR) {
        atomic_store_explicit(&g_wg_override_isa, isa, memory_order_release);
        return resolve_wg_isa();
    }
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t req_rank = gl_wg_x86_isa_rank(isa);
        const int32_t det_rank = gl_wg_x86_isa_rank(det);
        if (req_rank > 0 && req_rank <= det_rank) {
            atomic_store_explicit(&g_wg_override_isa, isa, memory_order_release);
            return resolve_wg_isa();
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa == GL_WG_ISA_NEON && det == GL_WG_ISA_NEON) {
        atomic_store_explicit(&g_wg_override_isa, isa, memory_order_release);
        return resolve_wg_isa();
    }
#endif
    return GL_WG_ERR_INVALID_ARG;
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
#elif defined(__aarch64__) || defined(_M_ARM64)
static void gl_wg_trilinear_neon(
    const float* __restrict__ corners,
    int32_t section_min_y,
    int32_t sea_level,
    uint16_t* __restrict__ out_ordinals,
    int32_t* __restrict__ out_non_air
) {
    static const float kTx4[4] = { 0.0f, 0.25f, 0.5f, 0.75f };
    const float32x4_t v_tx = vld1q_f32(kTx4);
    const float32x4_t v_zero = vdupq_n_f32(0.0f);
    const uint16x4_t v_solid = vdup_n_u16(1u);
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
                    const uint16x4_t v_bg = vdup_n_u16(fluid_or_air);

                    for (int32_t dz = 0; dz < 4; ++dz) {
                        const float tz = (float)dz * 0.25f;
                        const float z0 = y00 + (y01 - y00) * tz;
                        const float z1 = y10 + (y11 - y10) * tz;
                        const int32_t lz = (cz << 2) | dz;
                        const int32_t row_idx = (ly << 8) | (lz << 4) | (cx << 2);

                        /* Unfused mul+add matches scalar -ffp-contract=off bit-for-bit. */
                        const float32x4_t v_d = vaddq_f32(vdupq_n_f32(z0), vmulq_f32(vdupq_n_f32(z1 - z0), v_tx));
                        const uint32x4_t gt = vcgtq_f32(v_d, v_zero);
                        const uint16x4_t gt16 = vmovn_u32(gt);
                        const uint16x4_t ords = vbsl_u16(gt16, v_solid, v_bg);
                        vst1_u16(out_ordinals + row_idx, ords);
                        if (fluid_or_air != 0u) {
                            non_air += 4;
                        } else {
                            non_air += (int32_t)vaddvq_u32(vshrq_n_u32(gt, 31));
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
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (resolve_wg_isa() >= GL_WG_ISA_NEON) {
        gl_wg_trilinear_neon(corner_density_5x5x5, section_min_y, sea_level, out_ordinals_4096, out_non_air_count);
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
        if (stage_id == GL_WG_STAGE_AQUIFER) return GL_VANILLA_HASH_OW_AQUIFER;
    } else if (dimension_id == GL_WG_DIM_NETHER) {
        if (stage_id == GL_WG_STAGE_BIOME) return GL_VANILLA_HASH_NE_BIOME;
        if (stage_id == GL_WG_STAGE_TERRAIN) return GL_VANILLA_HASH_NE_TERRAIN;
        if (stage_id == GL_WG_STAGE_SURFACE) return GL_VANILLA_HASH_NE_SURFACE;
        if (stage_id == GL_WG_STAGE_AQUIFER) return GL_VANILLA_HASH_NE_AQUIFER;
    } else if (dimension_id == GL_WG_DIM_END) {
        if (stage_id == GL_WG_STAGE_BIOME) return GL_VANILLA_HASH_EN_BIOME;
        if (stage_id == GL_WG_STAGE_TERRAIN) return GL_VANILLA_HASH_EN_TERRAIN;
        if (stage_id == GL_WG_STAGE_SURFACE) return GL_VANILLA_HASH_EN_SURFACE;
        if (stage_id == GL_WG_STAGE_AQUIFER) return GL_VANILLA_HASH_EN_AQUIFER;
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
    {
        const int32_t isa = resolve_wg_isa();
        if (isa >= GL_WG_ISA_AVX512) {
            if (dimension_id == GL_WG_DIM_OVERWORLD) {
                return gl_v_ow_biome_rtree_chunk_avx512(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
            }
            if (dimension_id == GL_WG_DIM_NETHER) {
                return gl_v_ne_biome_rtree_chunk_avx512(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
            }
            return GL_WG_ERR_INVALID_ARG;
        }
        if (isa >= GL_WG_ISA_AVX2) {
            if (dimension_id == GL_WG_DIM_OVERWORLD) {
                return gl_v_ow_biome_rtree_chunk_avx2(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
            }
            if (dimension_id == GL_WG_DIM_NETHER) {
                return gl_v_ne_biome_rtree_chunk_avx2(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
            }
            return GL_WG_ERR_INVALID_ARG;
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (resolve_wg_isa() >= GL_WG_ISA_NEON) {
        if (dimension_id == GL_WG_DIM_OVERWORLD) {
            return gl_v_ow_biome_rtree_chunk_neon(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
        }
        if (dimension_id == GL_WG_DIM_NETHER) {
            return gl_v_ne_biome_rtree_chunk_neon(origin_bx, origin_by, origin_bz, quart_size_y, out_biomes, gl_perlin_padj_all, gl_perlin_origins);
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
    {
        const int32_t isa = resolve_wg_isa();
        if (isa >= GL_WG_ISA_AVX512) {
            if (dimension_id == GL_WG_DIM_OVERWORLD) {
                return gl_v_ow_terrain_u8_chunk_avx512(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
            }
            if (dimension_id == GL_WG_DIM_NETHER) {
                return gl_v_ne_terrain_u8_chunk_avx512(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
            }
            if (dimension_id == GL_WG_DIM_END) {
                return gl_v_en_terrain_u8_chunk_avx512(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
            }
            return GL_WG_ERR_INVALID_ARG;
        }
        if (isa >= GL_WG_ISA_AVX2) {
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
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (resolve_wg_isa() >= GL_WG_ISA_NEON) {
        if (dimension_id == GL_WG_DIM_OVERWORLD) {
            return gl_v_ow_terrain_u8_chunk_neon(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
        }
        if (dimension_id == GL_WG_DIM_NETHER) {
            return gl_v_ne_terrain_u8_chunk_neon(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
        }
        if (dimension_id == GL_WG_DIM_END) {
            return gl_v_en_terrain_u8_chunk_neon(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, gl_perlin_padj_all, gl_perlin_origins);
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

GL_WG_EXPORT int32_t gl_wg_vanilla_terrain_u8_chunk_beard(
    int32_t dimension_id,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint8_t* GL_WG_RESTRICT out_voxels,
    const int32_t* GL_WG_RESTRICT beard_items8,
    int32_t beard_count,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins
) {
    if (out_voxels == NULL || gl_perlin_padj_all == NULL || gl_perlin_origins == NULL) {
        return GL_WG_ERR_NULL;
    }
    if (beard_count < 0 || (beard_count > 0 && beard_items8 == NULL)) {
        return GL_WG_ERR_INVALID_ARG;
    }
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t isa = resolve_wg_isa();
        if (isa >= GL_WG_ISA_AVX512) {
            if (dimension_id == GL_WG_DIM_OVERWORLD) {
                return gl_v_ow_terrain_u8_chunk_beard_avx512(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
            }
            if (dimension_id == GL_WG_DIM_NETHER) {
                return gl_v_ne_terrain_u8_chunk_beard_avx512(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
            }
            if (dimension_id == GL_WG_DIM_END) {
                return gl_v_en_terrain_u8_chunk_beard_avx512(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
            }
            return GL_WG_ERR_INVALID_ARG;
        }
        if (isa >= GL_WG_ISA_AVX2) {
            if (dimension_id == GL_WG_DIM_OVERWORLD) {
                return gl_v_ow_terrain_u8_chunk_beard_avx2(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
            }
            if (dimension_id == GL_WG_DIM_NETHER) {
                return gl_v_ne_terrain_u8_chunk_beard_avx2(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
            }
            if (dimension_id == GL_WG_DIM_END) {
                return gl_v_en_terrain_u8_chunk_beard_avx2(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
            }
            return GL_WG_ERR_INVALID_ARG;
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (resolve_wg_isa() >= GL_WG_ISA_NEON) {
        if (dimension_id == GL_WG_DIM_OVERWORLD) {
            return gl_v_ow_terrain_u8_chunk_beard_neon(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
        }
        if (dimension_id == GL_WG_DIM_NETHER) {
            return gl_v_ne_terrain_u8_chunk_beard_neon(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
        }
        if (dimension_id == GL_WG_DIM_END) {
            return gl_v_en_terrain_u8_chunk_beard_neon(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
        }
        return GL_WG_ERR_INVALID_ARG;
    }
#endif
    if (dimension_id == GL_WG_DIM_OVERWORLD) {
        return gl_v_ow_terrain_u8_chunk_beard_scalar(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
    }
    if (dimension_id == GL_WG_DIM_NETHER) {
        return gl_v_ne_terrain_u8_chunk_beard_scalar(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
    }
    if (dimension_id == GL_WG_DIM_END) {
        return gl_v_en_terrain_u8_chunk_beard_scalar(origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
    }
    return GL_WG_ERR_INVALID_ARG;
}

/* ========================================================================= */
/* Native C11 Vanilla-Exact Carver Mask Engine (Cave + Canyon, 48-bit LCG)   */
/* ========================================================================= */

_Static_assert(sizeof(GlFloatProv) == 20, "GlFloatProv ABI size mismatch");
_Static_assert(sizeof(GlCarverSpec) == 192, "GlCarverSpec ABI size mismatch");

static float g_mth_sin[65536];

static void init_mth_sin_table(void) {
    for (int32_t i = 0; i < 65536; ++i) {
        g_mth_sin[i] = (float)sin((double)i / 10430.378350470453);
    }
}

#if defined(_WIN32)
static INIT_ONCE g_mth_sin_once = INIT_ONCE_STATIC_INIT;
static BOOL CALLBACK init_mth_sin_win(PINIT_ONCE once, PVOID param, PVOID* ctx) {
    (void)once; (void)param; (void)ctx;
    init_mth_sin_table();
    return TRUE;
}
static inline void ensure_mth_sin_table(void) {
    InitOnceExecuteOnce(&g_mth_sin_once, init_mth_sin_win, NULL, NULL);
}
#else
static _Atomic int32_t g_mth_sin_once = 0;
static inline void ensure_mth_sin_table(void) {
    gl_wg_call_once(&g_mth_sin_once, init_mth_sin_table);
}
#endif

static inline float gl_mth_sin(const double v) {
    const int64_t idx = (int64_t)(v * 10430.378350470453);
    return g_mth_sin[(uint32_t)((uint64_t)idx & 65535ULL)];
}

static inline float gl_mth_cos(const double v) {
    const int64_t idx = (int64_t)(v * 10430.378350470453 + 16384.0);
    return g_mth_sin[(uint32_t)((uint64_t)idx & 65535ULL)];
}

typedef struct GlLcgRng {
    uint64_t seed;
    int32_t has_next_gaussian;
    double next_gaussian;
} GlLcgRng;

static inline void gl_lcg_set_seed(GlLcgRng* r, const int64_t seed) {
    r->seed = ((uint64_t)seed ^ 0x5DEECE66DULL) & ((1ULL << 48) - 1ULL);
    r->has_next_gaussian = 0;
    r->next_gaussian = 0.0;
}

static inline int32_t gl_lcg_next(GlLcgRng* r, const int32_t bits) {
    r->seed = (r->seed * 0x5DEECE66DULL + 0xBULL) & ((1ULL << 48) - 1ULL);
    return (int32_t)(uint32_t)(r->seed >> (48 - bits));
}

static inline int64_t gl_lcg_next_long(GlLcgRng* r) {
    const int32_t hi = gl_lcg_next(r, 32);
    const int32_t lo = gl_lcg_next(r, 32);
    return (int64_t)(((uint64_t)(int64_t)hi << 32) + (uint64_t)(int64_t)lo);
}

static inline int32_t gl_lcg_next_int(GlLcgRng* r, const int32_t bound) {
    if ((bound & (bound - 1)) == 0) {
        return (int32_t)(((int64_t)bound * (int64_t)gl_lcg_next(r, 31)) >> 31);
    }
    int32_t bits, val;
    do {
        bits = gl_lcg_next(r, 31);
        val = bits % bound;
    } while (bits - val + (bound - 1) < 0);
    return val;
}

static inline float gl_lcg_next_float(GlLcgRng* r) {
    return (float)gl_lcg_next(r, 24) * 5.960464477539063e-8f;
}

static inline double gl_lcg_next_double(GlLcgRng* r) {
    const uint32_t hi = (uint32_t)gl_lcg_next(r, 26);
    const uint32_t lo = (uint32_t)gl_lcg_next(r, 27);
    return (double)(((uint64_t)hi << 27) + (uint64_t)lo) * 1.1102230246251565e-16;
}

static inline double gl_lcg_next_gaussian(GlLcgRng* r) {
    if (r->has_next_gaussian != 0) {
        r->has_next_gaussian = 0;
        return r->next_gaussian;
    }
    double x, y, r2;
    do {
        x = 2.0 * gl_lcg_next_double(r) - 1.0;
        y = 2.0 * gl_lcg_next_double(r) - 1.0;
        r2 = x * x + y * y;
    } while (r2 >= 1.0 || r2 == 0.0);
    const double mult = sqrt(-2.0 * log(r2) / r2);
    r->next_gaussian = y * mult;
    r->has_next_gaussian = 1;
    return x * mult;
}

static inline int32_t gl_sample_int_prov(GlLcgRng* r, const int32_t kind, const int32_t p0, const int32_t p1) {
    if (kind == GL_INT_PROV_CONST) {
        return p0;
    }
    if (kind == GL_INT_PROV_UNIFORM) {
        return (p1 <= p0) ? p0 : (p0 + gl_lcg_next_int(r, p1 - p0 + 1));
    }
    if (kind == GL_INT_PROV_VERY_BIASED) {
        const int32_t b1 = gl_lcg_next_int(r, p1 - p0 + 1);
        const int32_t b2 = gl_lcg_next_int(r, b1 + 1);
        const int32_t b3 = gl_lcg_next_int(r, b2 + 1);
        return p0 + b3;
    }
    return p0;
}

static inline float gl_sample_float_prov(GlLcgRng* r, const GlFloatProv* fp) {
    if (fp->kind == GL_FLT_PROV_CONST) {
        return fp->p0;
    }
    if (fp->kind == GL_FLT_PROV_UNIFORM) {
        return fp->p0 + gl_lcg_next_float(r) * fp->p1;
    }
    if (fp->kind == GL_FLT_PROV_TRAPEZOID) {
        const float range = fp->p1 - fp->p0;
        const float p_start = (range - fp->p2) / 2.0f;
        const float p_end = range - p_start;
        const float r1 = gl_lcg_next_float(r);
        const float r2 = gl_lcg_next_float(r);
        return fp->p0 + r1 * p_end + r2 * p_start;
    }
    if (fp->kind == GL_FLT_PROV_CLAMPED_NORMAL) {
        const float v = fp->p0 + (float)gl_lcg_next_gaussian(r) * fp->p1;
        return (v < fp->p2) ? fp->p2 : ((v > fp->p3) ? fp->p3 : v);
    }
    return fp->p0;
}

static inline int32_t gl_carver_can_reach(
    const double rx,
    const double rz,
    const int32_t cur_step,
    const int32_t total_steps,
    const float thickness
) {
    const double xd = rx - 8.0;
    const double zd = rz - 8.0;
    const double rem = (double)(total_steps - cur_step);
    const double rr = (double)(thickness + 2.0f + 16.0f);
    return (xd * xd + zd * zd - rem * rem <= rr * rr) ? 1 : 0;
}

static int32_t gl_carve_cave_ellipsoid(
    uint32_t* GL_WG_RESTRICT out_col_masks,
    const int32_t words_per_col,
    const int32_t min_gen_y,
    const int32_t min_carve_y,
    const int32_t max_carve_y,
    const double rx,
    const double y,
    const double rz,
    const double h_rad,
    const double v_rad,
    const double floor_level
) {
    const double max_delta = 16.0 + h_rad * 2.0;
    if (fabs(rx - 8.0) > max_delta || fabs(rz - 8.0) > max_delta) {
        return 0;
    }
    int32_t min_xi = (int32_t)floor(rx - h_rad) - 1;
    int32_t max_xi = (int32_t)floor(rx + h_rad);
    int32_t min_y = (int32_t)floor(y - v_rad) - 1;
    int32_t max_y = (int32_t)floor(y + v_rad) + 1;
    int32_t min_zi = (int32_t)floor(rz - h_rad) - 1;
    int32_t max_zi = (int32_t)floor(rz + h_rad);
    if (min_xi < 0) min_xi = 0;
    if (max_xi > 15) max_xi = 15;
    if (min_y < min_carve_y) min_y = min_carve_y;
    if (max_y > max_carve_y) max_y = max_carve_y;
    if (min_zi < 0) min_zi = 0;
    if (max_zi > 15) max_zi = 15;
    if (min_xi > max_xi || min_zi > max_zi || max_y <= min_y) {
        return 0;
    }
    int32_t any = 0;
    for (int32_t xi = min_xi; xi <= max_xi; ++xi) {
        const double xd = ((double)xi + 0.5 - rx) / h_rad;
        const double xd2 = xd * xd;
        if (xd2 >= 1.0) continue;
        for (int32_t zi = min_zi; zi <= max_zi; ++zi) {
            const double zd = ((double)zi + 0.5 - rz) / h_rad;
            const double h2 = xd2 + zd * zd;
            if (h2 >= 1.0) continue;
            uint32_t* col_ptr = out_col_masks + (size_t)(((zi << 4) | xi) * words_per_col);
            for (int32_t wy = max_y; wy > min_y; --wy) {
                const double yd = ((double)wy - 0.5 - y) / v_rad;
                if (!(yd <= floor_level || (h2 + yd * yd) >= 1.0)) {
                    const int32_t ry = wy - min_gen_y;
                    col_ptr[ry >> 5] |= (1u << (ry & 31));
                    any = 1;
                }
            }
        }
    }
    return any;
}

static int32_t gl_carve_canyon_ellipsoid(
    uint32_t* GL_WG_RESTRICT out_col_masks,
    const int32_t words_per_col,
    const int32_t min_gen_y,
    const int32_t gen_depth,
    const int32_t min_carve_y,
    const int32_t max_carve_y,
    const double rx,
    const double y,
    const double rz,
    const double h_rad,
    const double v_rad,
    const float* GL_WG_RESTRICT width_factors
) {
    const double max_delta = 16.0 + h_rad * 2.0;
    if (fabs(rx - 8.0) > max_delta || fabs(rz - 8.0) > max_delta) {
        return 0;
    }
    int32_t min_xi = (int32_t)floor(rx - h_rad) - 1;
    int32_t max_xi = (int32_t)floor(rx + h_rad);
    int32_t min_y = (int32_t)floor(y - v_rad) - 1;
    int32_t max_y = (int32_t)floor(y + v_rad) + 1;
    int32_t min_zi = (int32_t)floor(rz - h_rad) - 1;
    int32_t max_zi = (int32_t)floor(rz + h_rad);
    if (min_xi < 0) min_xi = 0;
    if (max_xi > 15) max_xi = 15;
    if (min_y < min_carve_y) min_y = min_carve_y;
    if (max_y > max_carve_y) max_y = max_carve_y;
    if (min_zi < 0) min_zi = 0;
    if (max_zi > 15) max_zi = 15;
    if (min_xi > max_xi || min_zi > max_zi || max_y <= min_y) {
        return 0;
    }
    int32_t any = 0;
    for (int32_t xi = min_xi; xi <= max_xi; ++xi) {
        const double xd = ((double)xi + 0.5 - rx) / h_rad;
        const double xd2 = xd * xd;
        if (xd2 >= 1.0) continue;
        for (int32_t zi = min_zi; zi <= max_zi; ++zi) {
            const double zd = ((double)zi + 0.5 - rz) / h_rad;
            const double h2 = xd2 + zd * zd;
            if (h2 >= 1.0) continue;
            uint32_t* col_ptr = out_col_masks + (size_t)(((zi << 4) | xi) * words_per_col);
            for (int32_t wy = max_y; wy > min_y; --wy) {
                const double yd = ((double)wy - 0.5 - y) / v_rad;
                const int32_t y_idx = wy - min_gen_y;
                if (y_idx >= 1 && y_idx <= gen_depth) {
                    if (!(h2 * (double)width_factors[y_idx - 1] + (yd * yd) / 6.0 >= 1.0)) {
                        const int32_t ry = wy - min_gen_y;
                        col_ptr[ry >> 5] |= (1u << (ry & 31));
                        any = 1;
                    }
                }
            }
        }
    }
    return any;
}

static int32_t gl_create_cave_tunnel(
    uint32_t* GL_WG_RESTRICT out_col_masks,
    const int32_t words_per_col,
    const int32_t min_gen_y,
    const int32_t min_carve_y,
    const int32_t max_carve_y,
    const int64_t init_seed,
    const double init_rx,
    const double init_y,
    const double init_rz,
    const double h_mult,
    const double v_mult,
    const float init_thick,
    const float init_hrot,
    const float init_vrot,
    const int32_t dist,
    const double init_yscale,
    const double floor_level
) {
    int64_t st_seed[2];
    double st_rx[2], st_y[2], st_rz[2], st_yscale[2];
    float st_thick[2], st_hrot[2], st_vrot[2];
    int32_t st_step[2];
    st_seed[0] = init_seed;
    st_rx[0] = init_rx;
    st_y[0] = init_y;
    st_rz[0] = init_rz;
    st_thick[0] = init_thick;
    st_hrot[0] = init_hrot;
    st_vrot[0] = init_vrot;
    st_step[0] = 0;
    st_yscale[0] = init_yscale;
    int32_t sp = 1;
    int32_t any = 0;

    while (sp > 0) {
        --sp;
        GlLcgRng rng;
        gl_lcg_set_seed(&rng, st_seed[sp]);
        double rx = st_rx[sp], y = st_y[sp], rz = st_rz[sp];
        const float thick = st_thick[sp];
        float hrot = st_hrot[sp], vrot = st_vrot[sp];
        const int32_t start_step = st_step[sp];
        const double yscale = st_yscale[sp];
        const int32_t split_pt = gl_lcg_next_int(&rng, dist / 2) + dist / 4;
        const int32_t steep = (gl_lcg_next_int(&rng, 6) == 0) ? 1 : 0;
        float y_rota = 0.0f;
        float x_rota = 0.0f;
        for (int32_t cur = start_step; cur < dist; ++cur) {
            const double h_rad = 1.5 + (double)(gl_mth_sin((double)(3.1415927f * (float)cur / (float)dist)) * thick);
            const double v_rad = h_rad * yscale;
            const float cos_x = gl_mth_cos((double)vrot);
            rx += (double)(gl_mth_cos((double)hrot) * cos_x);
            y += (double)gl_mth_sin((double)vrot);
            rz += (double)(gl_mth_sin((double)hrot) * cos_x);
            vrot *= (steep != 0) ? 0.92f : 0.7f;
            vrot += x_rota * 0.1f;
            hrot += y_rota * 0.1f;
            x_rota *= 0.9f;
            y_rota *= 0.75f;
            const float xr1 = gl_lcg_next_float(&rng);
            const float xr2 = gl_lcg_next_float(&rng);
            const float xr3 = gl_lcg_next_float(&rng);
            x_rota += (xr1 - xr2) * xr3 * 2.0f;
            const float yr1 = gl_lcg_next_float(&rng);
            const float yr2 = gl_lcg_next_float(&rng);
            const float yr3 = gl_lcg_next_float(&rng);
            y_rota += (yr1 - yr2) * yr3 * 4.0f;
            if (cur == split_pt && thick > 1.0f) {
                const int64_t s_a = gl_lcg_next_long(&rng);
                const float th_a = gl_lcg_next_float(&rng) * 0.5f + 0.5f;
                const int64_t s_b = gl_lcg_next_long(&rng);
                const float th_b = gl_lcg_next_float(&rng) * 0.5f + 0.5f;
                st_seed[0] = s_b; st_rx[0] = rx; st_y[0] = y; st_rz[0] = rz;
                st_thick[0] = th_b; st_hrot[0] = hrot + (3.1415927f / 2.0f); st_vrot[0] = vrot / 3.0f;
                st_step[0] = cur; st_yscale[0] = 1.0;
                st_seed[1] = s_a; st_rx[1] = rx; st_y[1] = y; st_rz[1] = rz;
                st_thick[1] = th_a; st_hrot[1] = hrot - (3.1415927f / 2.0f); st_vrot[1] = vrot / 3.0f;
                st_step[1] = cur; st_yscale[1] = 1.0;
                sp = 2;
                break;
            }
            if (gl_lcg_next_int(&rng, 4) != 0) {
                if (!gl_carver_can_reach(rx, rz, cur, dist, thick)) {
                    break;
                }
                any |= gl_carve_cave_ellipsoid(
                    out_col_masks, words_per_col, min_gen_y, min_carve_y, max_carve_y,
                    rx, y, rz, h_rad * h_mult, v_rad * v_mult, floor_level
                );
            }
        }
    }
    return any;
}

GL_WG_EXPORT int32_t gl_wg_carver_mask_chunk(
    const GlCarverSpec* GL_WG_RESTRICT specs,
    int32_t spec_count,
    int32_t chunk_x,
    int32_t chunk_z,
    int32_t min_gen_y,
    int32_t gen_depth,
    int32_t min_carve_y,
    int32_t max_carve_y,
    int32_t words_per_col,
    uint32_t* GL_WG_RESTRICT out_col_masks,
    int32_t* GL_WG_RESTRICT out_any_carved
) {
    if (specs == NULL || out_col_masks == NULL || out_any_carved == NULL) {
        return GL_WG_ERR_NULL;
    }
    if (spec_count < 0 || spec_count > 16 || gen_depth <= 0 || gen_depth > 512 || words_per_col <= 0) {
        return GL_WG_ERR_INVALID_ARG;
    }
    if (min_carve_y < min_gen_y || max_carve_y >= min_gen_y + words_per_col * 32) {
        return GL_WG_ERR_BOUNDS;
    }
    ensure_mth_sin_table();
    memset(out_col_masks, 0, (size_t)256 * (size_t)words_per_col * sizeof(uint32_t));
    *out_any_carved = 0;
    if (spec_count == 0 || max_carve_y <= min_carve_y) {
        return GL_WG_OK;
    }

    float canyon_wf[512];
    int32_t any = 0;

    for (int32_t dx = -8; dx <= 8; ++dx) {
        const int32_t sx = chunk_x + dx;
        const double base_rx = (double)(dx * 16);
        for (int32_t dz = -8; dz <= 8; ++dz) {
            const int32_t sz = chunk_z + dz;
            const double base_rz = (double)(dz * 16);
            for (int32_t si = 0; si < spec_count; ++si) {
                const GlCarverSpec* sp = &specs[si];
                const int64_t lfs = (int64_t)(
                    ((uint64_t)(int64_t)sx * (uint64_t)sp->x_scale)
                    ^ ((uint64_t)(int64_t)sz * (uint64_t)sp->z_scale)
                    ^ (uint64_t)sp->base_seed
                );
                GlLcgRng rng;
                gl_lcg_set_seed(&rng, lfs);
                if (gl_lcg_next_float(&rng) > sp->probability) {
                    continue;
                }
                if (sp->kind == GL_CARVER_KIND_CAVE) {
                    const int32_t cave_count = gl_sample_int_prov(&rng, sp->count_kind, sp->count_p0, sp->count_p1);
                    for (int32_t ci = 0; ci < cave_count; ++ci) {
                        const double rx = base_rx + (double)gl_lcg_next_int(&rng, 16);
                        const int32_t yi = (sp->y_max <= sp->y_min)
                            ? sp->y_min
                            : (sp->y_min + gl_lcg_next_int(&rng, sp->y_max - sp->y_min + 1));
                        const double y = (double)yi;
                        const double rz = base_rz + (double)gl_lcg_next_int(&rng, 16);
                        const double h_mult = (double)gl_sample_float_prov(&rng, &sp->fp[0]);
                        const double v_mult = (double)gl_sample_float_prov(&rng, &sp->fp[1]);
                        const double start_v_mult = (double)gl_sample_float_prov(&rng, &sp->fp[2]);
                        const double floor_lvl = (double)gl_sample_float_prov(&rng, &sp->fp[3]);
                        int32_t tunnels = 1;
                        if (gl_lcg_next_int(&rng, 4) == 0) {
                            const double r_yscale = (double)gl_sample_float_prov(&rng, &sp->fp[4]);
                            const float r_thick = 1.0f + gl_lcg_next_float(&rng) * 6.0f;
                            const double r_hrad = 1.5 + (double)(gl_mth_sin((double)(float)(3.14159265358979323846 / 2.0)) * r_thick);
                            any |= gl_carve_cave_ellipsoid(
                                out_col_masks, words_per_col, min_gen_y, min_carve_y, max_carve_y,
                                rx + 1.0, y, rz, r_hrad, r_hrad * r_yscale, floor_lvl
                            );
                            tunnels += gl_lcg_next_int(&rng, 4);
                        }
                        for (int32_t ti = 0; ti < tunnels; ++ti) {
                            const float hrot = gl_lcg_next_float(&rng) * 6.2831855f;
                            const float vrot = (gl_lcg_next_float(&rng) - 0.5f) / 4.0f;
                            float thick = gl_sample_float_prov(&rng, &sp->fp[5]);
                            if ((sp->flags & GL_CARVER_FLAG_WEIRD_THICKNESS_BIAS) != 0 && gl_lcg_next_int(&rng, 10) == 0) {
                                const float tb1 = gl_lcg_next_float(&rng);
                                const float tb2 = gl_lcg_next_float(&rng);
                                thick *= tb1 * tb2 * 3.0f + 1.0f;
                            }
                            const int32_t dist = sp->max_dist - gl_lcg_next_int(&rng, sp->max_dist / 4);
                            const int64_t t_seed = gl_lcg_next_long(&rng);
                            any |= gl_create_cave_tunnel(
                                out_col_masks, words_per_col, min_gen_y, min_carve_y, max_carve_y,
                                t_seed, rx, y, rz, h_mult, v_mult, thick, hrot, vrot, dist, start_v_mult, floor_lvl
                            );
                        }
                    }
                } else if (sp->kind == GL_CARVER_KIND_CANYON) {
                    if (sp->width_smoothness <= 0) {
                        return GL_WG_ERR_INVALID_ARG;
                    }
                    double rx = base_rx + (double)gl_lcg_next_int(&rng, 16);
                    const int32_t yi_start = (sp->y_max <= sp->y_min)
                        ? sp->y_min
                        : (sp->y_min + gl_lcg_next_int(&rng, sp->y_max - sp->y_min + 1));
                    double y = (double)yi_start;
                    double rz = base_rz + (double)gl_lcg_next_int(&rng, 16);
                    float hrot = gl_lcg_next_float(&rng) * 6.2831855f;
                    float vrot = gl_sample_float_prov(&rng, &sp->fp[0]);
                    const double yscale = (double)gl_sample_float_prov(&rng, &sp->fp[1]);
                    const float thick = gl_sample_float_prov(&rng, &sp->fp[2]);
                    const int32_t dist = (int32_t)((float)sp->max_dist * gl_sample_float_prov(&rng, &sp->fp[3]));
                    const int64_t t_seed = gl_lcg_next_long(&rng);
                    GlLcgRng crng;
                    gl_lcg_set_seed(&crng, t_seed);
                    float cur_wf = 1.0f;
                    for (int32_t yi = 0; yi < gen_depth; ++yi) {
                        if (yi == 0 || gl_lcg_next_int(&crng, sp->width_smoothness) == 0) {
                            const float w1 = gl_lcg_next_float(&crng);
                            const float w2 = gl_lcg_next_float(&crng);
                            cur_wf = 1.0f + w1 * w2;
                        }
                        canyon_wf[yi] = cur_wf * cur_wf;
                    }
                    float y_rota = 0.0f;
                    float x_rota = 0.0f;
                    for (int32_t cur = 0; cur < dist; ++cur) {
                        double h_rad = 1.5 + (double)(gl_mth_sin((double)((float)cur * 3.1415927f / (float)dist)) * thick);
                        double v_rad = h_rad * yscale;
                        h_rad *= (double)gl_sample_float_prov(&crng, &sp->fp[4]);
                        const float v_mult = 1.0f - fabsf(0.5f - (float)cur / (float)dist) * 2.0f;
                        const float v_fac = sp->vrad_default_factor + sp->vrad_center_factor * v_mult;
                        v_rad = (double)v_fac * v_rad * (double)(0.75f + gl_lcg_next_float(&crng) * 0.25f);
                        const float xc = gl_mth_cos((double)vrot);
                        const float xs = gl_mth_sin((double)vrot);
                        rx += (double)(gl_mth_cos((double)hrot) * xc);
                        y += (double)xs;
                        rz += (double)(gl_mth_sin((double)hrot) * xc);
                        vrot *= 0.7f;
                        vrot += x_rota * 0.05f;
                        hrot += y_rota * 0.05f;
                        x_rota *= 0.8f;
                        y_rota *= 0.5f;
                        const float xr1 = gl_lcg_next_float(&crng);
                        const float xr2 = gl_lcg_next_float(&crng);
                        const float xr3 = gl_lcg_next_float(&crng);
                        x_rota += (xr1 - xr2) * xr3 * 2.0f;
                        const float yr1 = gl_lcg_next_float(&crng);
                        const float yr2 = gl_lcg_next_float(&crng);
                        const float yr3 = gl_lcg_next_float(&crng);
                        y_rota += (yr1 - yr2) * yr3 * 4.0f;
                        if (gl_lcg_next_int(&crng, 4) != 0) {
                            if (!gl_carver_can_reach(rx, rz, cur, dist, thick)) {
                                break;
                            }
                            any |= gl_carve_canyon_ellipsoid(
                                out_col_masks, words_per_col, min_gen_y, gen_depth, min_carve_y, max_carve_y,
                                rx, y, rz, h_rad, v_rad, canyon_wf
                            );
                        }
                    }
                } else {
                    return GL_WG_ERR_INVALID_ARG;
                }
            }
        }
    }

    *out_any_carved = any;
    return GL_WG_OK;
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
    {
        const int32_t isa = resolve_wg_isa();
        if (isa >= GL_WG_ISA_AVX512) {
            if (dimension_id == GL_WG_DIM_OVERWORLD) {
                return gl_v_ow_apply_surface_chunk_avx512(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
            }
            if (dimension_id == GL_WG_DIM_NETHER) {
                return gl_v_ne_apply_surface_chunk_avx512(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
            }
            if (dimension_id == GL_WG_DIM_END) {
                return gl_v_en_apply_surface_chunk_avx512(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
            }
            return GL_WG_ERR_INVALID_ARG;
        }
        if (isa >= GL_WG_ISA_AVX2) {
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
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (resolve_wg_isa() >= GL_WG_ISA_NEON) {
        if (dimension_id == GL_WG_DIM_OVERWORLD) {
            return gl_v_ow_apply_surface_chunk_neon(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
        }
        if (dimension_id == GL_WG_DIM_NETHER) {
            return gl_v_ne_apply_surface_chunk_neon(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
        }
        if (dimension_id == GL_WG_DIM_END) {
            return gl_v_en_apply_surface_chunk_neon(out_voxels, out_meta, out_chunk_flag, origin_bx, origin_by, origin_bz, chunk_biomes, prelim_corners4, section_count, min_block_y, biome_zoom_seed, out_heightmaps, gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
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

GL_WG_EXPORT int32_t gl_wg_vanilla_apply_aquifer_chunk(
    int32_t dimension_id,
    uint8_t* GL_WG_RESTRICT out_voxels,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint64_t aq_seed_lo,
    uint64_t aq_seed_hi,
    uint32_t* GL_WG_RESTRICT out_fluid_events,
    int32_t max_fluid_events,
    int32_t* GL_WG_RESTRICT out_fluid_event_count,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins
) {
    if (out_voxels == NULL || out_fluid_event_count == NULL || gl_perlin_padj_all == NULL || gl_perlin_origins == NULL) {
        return GL_WG_ERR_NULL;
    }
    if (max_fluid_events < 0 || (max_fluid_events > 0 && out_fluid_events == NULL)) {
        return GL_WG_ERR_INVALID_ARG;
    }
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t isa = resolve_wg_isa();
        if (isa >= GL_WG_ISA_AVX512) {
            if (dimension_id == GL_WG_DIM_OVERWORLD) {
                return gl_v_ow_apply_aquifer_chunk_avx512(out_voxels, origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, aq_seed_lo, aq_seed_hi, out_fluid_events, max_fluid_events, out_fluid_event_count, gl_perlin_padj_all, gl_perlin_origins);
            }
            return GL_WG_ERR_INVALID_ARG;
        }
        if (isa >= GL_WG_ISA_AVX2) {
            if (dimension_id == GL_WG_DIM_OVERWORLD) {
                return gl_v_ow_apply_aquifer_chunk_avx2(out_voxels, origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, aq_seed_lo, aq_seed_hi, out_fluid_events, max_fluid_events, out_fluid_event_count, gl_perlin_padj_all, gl_perlin_origins);
            }
            return GL_WG_ERR_INVALID_ARG;
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (resolve_wg_isa() >= GL_WG_ISA_NEON) {
        if (dimension_id == GL_WG_DIM_OVERWORLD) {
            return gl_v_ow_apply_aquifer_chunk_neon(out_voxels, origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, aq_seed_lo, aq_seed_hi, out_fluid_events, max_fluid_events, out_fluid_event_count, gl_perlin_padj_all, gl_perlin_origins);
        }
        return GL_WG_ERR_INVALID_ARG;
    }
#endif
    if (dimension_id == GL_WG_DIM_OVERWORLD) {
        return gl_v_ow_apply_aquifer_chunk_scalar(out_voxels, origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y, default_fluid_is_air, aq_seed_lo, aq_seed_hi, out_fluid_events, max_fluid_events, out_fluid_event_count, gl_perlin_padj_all, gl_perlin_origins);
    }
    return GL_WG_ERR_INVALID_ARG;
}
