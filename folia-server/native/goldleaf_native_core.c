/*
 * Portable C11 baseline and thread-safe runtime ISA dispatcher for libgoldleaf_native
 * (goldleaf-ADR-028). Zero dynamic allocation, zero syscalls/I/O, zero NMS coupling.
 */

#include "goldleaf_native.h"

#include <math.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>

#if defined(__x86_64__) || defined(_M_X64)
static inline int32_t gl_x86_isa_rank(int32_t isa) {
    switch (isa) {
        case GL_ISA_SCALAR: return 0;
        case GL_ISA_AVX2: return 1;
        case GL_ISA_AVX512: return 2;
        case GL_ISA_AVX512_VNNI: return 3;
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
#endif

static INIT_ONCE g_isa_init_once = INIT_ONCE_STATIC_INIT;
static volatile LONG g_hw_isa = GL_ISA_SCALAR;
static volatile LONG g_active_isa = GL_ISA_SCALAR;

static int32_t gl_detect_hw_isa_impl(void) {
    int32_t detected = GL_ISA_SCALAR;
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
                const uint32_t ecx = (uint32_t)info[2];
                const int has_avx2 = (ebx & (1u << 5)) != 0u;
                const int has_bmi2 = (ebx & (1u << 8)) != 0u;
                if (has_avx2 && has_bmi2) {
                    detected = GL_ISA_AVX2;
                    /* OS ZMM/opmask state: XCR0 bits 1(XMM)|2(YMM)|5(opmask)|6(ZMM_Hi256)|7(Hi16_ZMM) = 0xE6. */
                    if ((xcr0 & 0xE6ULL) == 0xE6ULL) {
                        const uint32_t avx512_base = (1u << 16) | (1u << 17) | (1u << 28) | (1u << 30) | (1u << 31);
                        if ((ebx & avx512_base) == avx512_base) {
                            detected = GL_ISA_AVX512;
                            const uint32_t avx512_ext = (1u << 6) | (1u << 11) | (1u << 14);
                            if ((ecx & avx512_ext) == avx512_ext) {
                                detected = GL_ISA_AVX512_VNNI;
                            }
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
                    detected = GL_ISA_AVX2;
                    if ((xcr0_lo & 0xE6u) == 0xE6u) {
                        const unsigned int avx512_base = (1u << 16) | (1u << 17) | (1u << 28) | (1u << 30) | (1u << 31);
                        if ((ebx & avx512_base) == avx512_base) {
                            detected = GL_ISA_AVX512;
                            const unsigned int avx512_ext = (1u << 6) | (1u << 11) | (1u << 14);
                            if ((ecx & avx512_ext) == avx512_ext) {
                                detected = GL_ISA_AVX512_VNNI;
                            }
                        }
                    }
                }
            }
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    detected = GL_ISA_NEON;
#endif
    return detected;
}

static BOOL CALLBACK gl_detect_hw_isa_win(PINIT_ONCE once, PVOID param, PVOID* ctx) {
    (void)once; (void)param; (void)ctx;
    const LONG detected = (LONG)gl_detect_hw_isa_impl();
    InterlockedExchange(&g_hw_isa, detected);
    InterlockedExchange(&g_active_isa, detected);
    return TRUE;
}

static inline int32_t gl_get_active_isa(void) {
    InitOnceExecuteOnce(&g_isa_init_once, gl_detect_hw_isa_win, NULL, NULL);
    return (int32_t)InterlockedCompareExchange(&g_active_isa, 0, 0);
}

GL_EXPORT int32_t goldleaf_native_set_isa_override(int32_t isa) {
    InitOnceExecuteOnce(&g_isa_init_once, gl_detect_hw_isa_win, NULL, NULL);
    const int32_t hw = (int32_t)InterlockedCompareExchange(&g_hw_isa, 0, 0);
    if (isa == GL_ISA_AUTO) {
        InterlockedExchange(&g_active_isa, (LONG)hw);
        return hw;
    }
    if (isa == GL_ISA_SCALAR) {
        InterlockedExchange(&g_active_isa, (LONG)GL_ISA_SCALAR);
        return GL_ISA_SCALAR;
    }
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t req_rank = gl_x86_isa_rank(isa);
        const int32_t hw_rank = gl_x86_isa_rank(hw);
        if (req_rank > 0 && req_rank <= hw_rank) {
            InterlockedExchange(&g_active_isa, (LONG)isa);
            return isa;
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa == GL_ISA_NEON || isa == GL_ISA_NEON_DOTPROD) {
        if (hw < isa) {
            return GL_ERR_INVALID_ARG;
        }
        InterlockedExchange(&g_active_isa, (LONG)isa);
        return isa;
    }
#endif
    return GL_ERR_INVALID_ARG;
}
#else
#include <dlfcn.h>
#include <pthread.h>
#include <stdatomic.h>
#if defined(__x86_64__)
#include <cpuid.h>
#elif defined(__linux__) && defined(__aarch64__)
#include <sys/auxv.h>
#endif

static inline void gl_native_call_once(_Atomic int32_t* state, void (*fn)(void)) {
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

static _Atomic int32_t g_isa_init_once = 0;
static _Atomic int32_t g_hw_isa = GL_ISA_SCALAR;
static _Atomic int32_t g_active_isa = GL_ISA_SCALAR;

static void gl_detect_hw_isa(void) {
    int32_t detected = GL_ISA_SCALAR;
#if defined(__x86_64__)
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
                    detected = GL_ISA_AVX2;
                    /* OS ZMM/opmask state: XCR0 bits 1(XMM)|2(YMM)|5(opmask)|6(ZMM_Hi256)|7(Hi16_ZMM) = 0xE6. */
                    if ((xcr0_lo & 0xE6u) == 0xE6u) {
                        /* Leaf 7.0 EBX: F(16), DQ(17), CD(28), BW(30), VL(31). */
                        const unsigned int avx512_base = (1u << 16) | (1u << 17) | (1u << 28) | (1u << 30) | (1u << 31);
                        if ((ebx & avx512_base) == avx512_base) {
                            detected = GL_ISA_AVX512;
                            /* Leaf 7.0 ECX: VBMI2(6), VNNI(11), VPOPCNTDQ(14). */
                            const unsigned int avx512_ext = (1u << 6) | (1u << 11) | (1u << 14);
                            if ((ecx & avx512_ext) == avx512_ext) {
                                detected = GL_ISA_AVX512_VNNI;
                            }
                        }
                    }
                }
            }
        }
    }
#elif defined(__aarch64__)
#if defined(__linux__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
    /* Linux AArch64 AT_HWCAP ABI bits: HWCAP_ASIMD = (1UL << 1), HWCAP_ASIMDDP = (1UL << 20). */
    if ((hwcap & (1UL << 1)) != 0UL) {
        detected = GL_ISA_NEON;
#if defined(__GNUC__) || defined(__clang__)
        if ((hwcap & (1UL << 20)) != 0UL) {
            detected = GL_ISA_NEON_DOTPROD;
        }
#endif
    }
#else
    /* ARMv8-A AArch64 mandates ASIMD/NEON on Darwin/BSD/other POSIX platforms. */
    detected = GL_ISA_NEON;
#endif
#endif
    atomic_store_explicit(&g_hw_isa, detected, memory_order_release);
    atomic_store_explicit(&g_active_isa, detected, memory_order_release);
}

static inline int32_t gl_get_active_isa(void) {
    gl_native_call_once(&g_isa_init_once, gl_detect_hw_isa);
    return atomic_load_explicit(&g_active_isa, memory_order_acquire);
}

GL_EXPORT int32_t goldleaf_native_set_isa_override(int32_t isa) {
    gl_native_call_once(&g_isa_init_once, gl_detect_hw_isa);
    const int32_t hw = atomic_load_explicit(&g_hw_isa, memory_order_acquire);
    if (isa == GL_ISA_AUTO) {
        atomic_store_explicit(&g_active_isa, hw, memory_order_release);
        return hw;
    }
    if (isa == GL_ISA_SCALAR) {
        atomic_store_explicit(&g_active_isa, GL_ISA_SCALAR, memory_order_release);
        return GL_ISA_SCALAR;
    }
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t req_rank = gl_x86_isa_rank(isa);
        const int32_t hw_rank = gl_x86_isa_rank(hw);
        if (req_rank > 0 && req_rank <= hw_rank) {
            atomic_store_explicit(&g_active_isa, isa, memory_order_release);
            return isa;
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa == GL_ISA_NEON || isa == GL_ISA_NEON_DOTPROD) {
        if (hw < isa) {
            return GL_ERR_INVALID_ARG;
        }
        atomic_store_explicit(&g_active_isa, isa, memory_order_release);
        return isa;
    }
#endif
    return GL_ERR_INVALID_ARG;
}
#endif

GL_EXPORT uint32_t goldleaf_native_abi_version(void) {
    return GOLDLEAF_NATIVE_ABI_VERSION;
}

GL_EXPORT int32_t goldleaf_native_active_isa(void) {
    return gl_get_active_isa();
}

static inline int gl_is_opaque_neighbor(
    const int32_t* block_ids,
    int32_t x,
    int32_t y,
    int32_t z,
    const uint8_t* opaque_mask,
    int32_t opaque_mask_len,
    int32_t assume_boundary_opaque
) {
    if (x < 0 || x >= 16 || y < 0 || y >= 16 || z < 0 || z >= 16) {
        return assume_boundary_opaque != 0;
    }
    const int32_t id = block_ids[(y << 8) | (z << 4) | x];
    return id >= 0 && id < opaque_mask_len && opaque_mask[id] != 0;
}

static inline int gl_is_fully_occluded(
    const int32_t* block_ids,
    int32_t x,
    int32_t y,
    int32_t z,
    const uint8_t* opaque_mask,
    int32_t opaque_mask_len,
    int32_t assume_boundary_opaque
) {
    return gl_is_opaque_neighbor(block_ids, x - 1, y, z, opaque_mask, opaque_mask_len, assume_boundary_opaque)
        && gl_is_opaque_neighbor(block_ids, x + 1, y, z, opaque_mask, opaque_mask_len, assume_boundary_opaque)
        && gl_is_opaque_neighbor(block_ids, x, y - 1, z, opaque_mask, opaque_mask_len, assume_boundary_opaque)
        && gl_is_opaque_neighbor(block_ids, x, y + 1, z, opaque_mask, opaque_mask_len, assume_boundary_opaque)
        && gl_is_opaque_neighbor(block_ids, x, y, z - 1, opaque_mask, opaque_mask_len, assume_boundary_opaque)
        && gl_is_opaque_neighbor(block_ids, x, y, z + 1, opaque_mask, opaque_mask_len, assume_boundary_opaque);
}

int32_t gl_antixray_octree_mask64_scalar(
    const int32_t* block_ids,
    int32_t len,
    int32_t air_id,
    uint64_t* out_mask
) {
    if (block_ids == NULL || out_mask == NULL) {
        return GL_ERR_NULL;
    }
    if (len != GOLDLEAF_SECTION_VOXELS) {
        return GL_ERR_INVALID_ARG;
    }
    uint64_t mask = 0ULL;
    for (int32_t idx = 0; idx < GOLDLEAF_SECTION_VOXELS; idx++) {
        if (block_ids[idx] != air_id) {
            const uint32_t u = (uint32_t)idx;
            const uint32_t x = u & 15u;
            const uint32_t z = (u >> 4) & 15u;
            const uint32_t y = (u >> 8) & 15u;
            const uint32_t sub_cube = ((y >> 2) << 4) | ((z >> 2) << 2) | (x >> 2);
            mask |= (1ULL << sub_cube);
        }
    }
    *out_mask = mask;
    return GL_OK;
}

int32_t gl_antixray_obfuscate_mode1_scalar(
    const int32_t* src_ids,
    int32_t* dst_ids,
    int32_t len,
    uint64_t octree_mask64,
    const uint8_t* hidden_ore_mask,
    int32_t hidden_ore_mask_len,
    const uint8_t* opaque_mask,
    int32_t opaque_mask_len,
    int32_t replacement_id,
    int32_t assume_boundary_opaque,
    int32_t* out_stats3
) {
    if (src_ids == NULL || dst_ids == NULL || hidden_ore_mask == NULL || opaque_mask == NULL || out_stats3 == NULL) {
        return GL_ERR_NULL;
    }
    if (len != GOLDLEAF_SECTION_VOXELS || hidden_ore_mask_len < 0 || opaque_mask_len < 0) {
        return GL_ERR_INVALID_ARG;
    }
    if (dst_ids != src_ids) {
        memcpy(dst_ids, src_ids, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
    }

    int32_t sub_cubes_evaluated = 0;
    int32_t sub_cubes_skipped = 0;
    int32_t blocks_obfuscated = 0;

    for (int32_t sub_cube = 0; sub_cube < 64; sub_cube++) {
        if (((octree_mask64 >> (uint32_t)sub_cube) & 1ULL) == 0ULL) {
            sub_cubes_skipped++;
            continue;
        }
        sub_cubes_evaluated++;
        const int32_t base_x = (sub_cube & 3) << 2;
        const int32_t base_z = ((sub_cube >> 2) & 3) << 2;
        const int32_t base_y = ((sub_cube >> 4) & 3) << 2;

        for (int32_t dy = 0; dy < 4; dy++) {
            const int32_t y = base_y + dy;
            for (int32_t dz = 0; dz < 4; dz++) {
                const int32_t z = base_z + dz;
                const int32_t row_offset = (y << 8) | (z << 4);
                for (int32_t dx = 0; dx < 4; dx++) {
                    const int32_t x = base_x + dx;
                    const int32_t idx = row_offset | x;
                    const int32_t block_id = src_ids[idx];
                    if (block_id >= 0 && block_id < hidden_ore_mask_len && hidden_ore_mask[block_id] != 0) {
                        if (gl_is_fully_occluded(src_ids, x, y, z, opaque_mask, opaque_mask_len, assume_boundary_opaque)) {
                            dst_ids[idx] = replacement_id;
                            blocks_obfuscated++;
                        }
                    }
                }
            }
        }
    }

    out_stats3[0] = sub_cubes_evaluated;
    out_stats3[1] = sub_cubes_skipped;
    out_stats3[2] = blocks_obfuscated;
    return GL_OK;
}

int32_t gl_antixray_obfuscate_mode2_scalar(
    const int32_t* src_ids,
    int32_t* dst_ids,
    int32_t len,
    uint64_t octree_mask64,
    const uint8_t* opaque_mask,
    int32_t opaque_mask_len,
    const int32_t* replacement_ids,
    int32_t replacement_len,
    int32_t assume_boundary_opaque,
    int32_t* out_stats3
) {
    if (src_ids == NULL || dst_ids == NULL || opaque_mask == NULL || replacement_ids == NULL || out_stats3 == NULL) {
        return GL_ERR_NULL;
    }
    if (len != GOLDLEAF_SECTION_VOXELS || opaque_mask_len < 0 || replacement_len <= 0) {
        return GL_ERR_INVALID_ARG;
    }
    if (dst_ids != src_ids) {
        memcpy(dst_ids, src_ids, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
    }

    int32_t sub_cubes_evaluated = 0;
    int32_t sub_cubes_skipped = 0;
    int32_t blocks_obfuscated = 0;

    for (int32_t sub_cube = 0; sub_cube < 64; sub_cube++) {
        if (((octree_mask64 >> (uint32_t)sub_cube) & 1ULL) == 0ULL) {
            sub_cubes_skipped++;
            continue;
        }
        sub_cubes_evaluated++;
        const int32_t base_x = (sub_cube & 3) << 2;
        const int32_t base_z = ((sub_cube >> 2) & 3) << 2;
        const int32_t base_y = ((sub_cube >> 4) & 3) << 2;

        for (int32_t dy = 0; dy < 4; dy++) {
            const int32_t y = base_y + dy;
            for (int32_t dz = 0; dz < 4; dz++) {
                const int32_t z = base_z + dz;
                const int32_t row_offset = (y << 8) | (z << 4);
                for (int32_t dx = 0; dx < 4; dx++) {
                    const int32_t x = base_x + dx;
                    const int32_t idx = row_offset | x;
                    const int32_t block_id = src_ids[idx];
                    if (block_id >= 0 && block_id < opaque_mask_len && opaque_mask[block_id] != 0) {
                        if (gl_is_fully_occluded(src_ids, x, y, z, opaque_mask, opaque_mask_len, assume_boundary_opaque)) {
                            const uint32_t hash_u = ((uint32_t)idx * 0x9E3779B9u)
                                ^ (uint32_t)(x * 31 + y * 17 + z * 13);
                            const int32_t hash = (int32_t)hash_u;
                            int32_t rem = hash % replacement_len;
                            if (rem < 0) {
                                rem += replacement_len;
                            }
                            dst_ids[idx] = replacement_ids[rem];
                            blocks_obfuscated++;
                        }
                    }
                }
            }
        }
    }

    out_stats3[0] = sub_cubes_evaluated;
    out_stats3[1] = sub_cubes_skipped;
    out_stats3[2] = blocks_obfuscated;
    return GL_OK;
}

int32_t gl_lca_encode_flat_bitpack_scalar(
    const int64_t* storage_raw,
    int32_t storage_raw_len,
    int32_t storage_bits,
    int32_t flat_bits,
    int32_t pal_len,
    const int32_t* yzx_to_octant6,
    int32_t yzx_lut_len,
    uint8_t* out_buf,
    int32_t out_offset,
    int32_t out_buf_len,
    uint64_t* out_octree_mask64
) {
    if (storage_raw == NULL || yzx_to_octant6 == NULL || out_buf == NULL || out_octree_mask64 == NULL) {
        return GL_ERR_NULL;
    }
    if (storage_bits < 4 || storage_bits > 8 || flat_bits < 1 || flat_bits > 8
        || pal_len < 2 || pal_len > 256 || yzx_lut_len < GOLDLEAF_SECTION_VOXELS) {
        return GL_ERR_INVALID_ARG;
    }
    const int32_t entries_per_long = 64 / storage_bits;
    const int32_t expected_longs = (GOLDLEAF_SECTION_VOXELS + entries_per_long - 1) / entries_per_long;
    if (storage_raw_len < expected_longs) {
        return GL_ERR_BOUNDS;
    }
    const int32_t flat_byte_count = (GOLDLEAF_SECTION_VOXELS * flat_bits + 7) >> 3;
    if (out_offset < 0 || out_buf_len < 0 || out_offset > out_buf_len || flat_byte_count > out_buf_len - out_offset) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    uint8_t* dst_base = out_buf + out_offset;
    uint64_t octree_mask64 = 0ULL;

    if (storage_bits == 4 && flat_bits == 4) {
        for (int32_t w = 0; w < 256; w++) {
            const uint64_t word = (uint64_t)storage_raw[w];
            if (word != 0ULL) {
                const int32_t base_idx = w << 4;
                if ((word & 0xFFFFULL) != 0ULL) {
                    octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx] & 63);
                }
                if ((word & 0xFFFF0000ULL) != 0ULL) {
                    octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 4] & 63);
                }
                if ((word & 0xFFFF00000000ULL) != 0ULL) {
                    octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 8] & 63);
                }
                if ((word & 0xFFFF000000000000ULL) != 0ULL) {
                    octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 12] & 63);
                }
                if (pal_len < 16) {
                    for (int32_t k = 0; k < 16; k++) {
                        if ((int32_t)((word >> (uint32_t)(k << 2)) & 0xFULL) >= pal_len) {
                            return GL_ERR_BOUNDS;
                        }
                    }
                }
            }
            memcpy(dst_base + ((size_t)w << 3), &word, sizeof(uint64_t));
        }
    } else if (storage_bits == 8 && flat_bits == 8) {
        for (int32_t w = 0; w < 512; w++) {
            const uint64_t word = (uint64_t)storage_raw[w];
            if (word != 0ULL) {
                const int32_t base_idx = w << 3;
                for (int32_t k = 0; k < 8; k++) {
                    const int32_t val = (int32_t)((word >> (uint32_t)(k << 3)) & 0xFFULL);
                    if (val >= pal_len) {
                        return GL_ERR_BOUNDS;
                    }
                    if (val != 0) {
                        octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx + k] & 63);
                    }
                }
            }
            memcpy(dst_base + ((size_t)w << 3), &word, sizeof(uint64_t));
        }
    } else {
        memset(dst_base, 0, (size_t)flat_byte_count);
        const uint64_t mask = (1ULL << (uint32_t)storage_bits) - 1ULL;
        int32_t vox = 0;
        int32_t bit_pos = 0;
        for (int32_t w = 0; w < expected_longs && vox < GOLDLEAF_SECTION_VOXELS; w++) {
            uint64_t word = (uint64_t)storage_raw[w];
            int32_t lim = vox + entries_per_long;
            if (lim > GOLDLEAF_SECTION_VOXELS) {
                lim = GOLDLEAF_SECTION_VOXELS;
            }
            if (word == 0ULL) {
                bit_pos += (lim - vox) * flat_bits;
                vox = lim;
                continue;
            }
            while (vox < lim) {
                const int32_t val = (int32_t)(word & mask);
                word >>= (uint32_t)storage_bits;
                if (val >= pal_len) {
                    return GL_ERR_BOUNDS;
                }
                if (val != 0) {
                    octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[vox] & 63);
                    const int32_t byte_idx = bit_pos >> 3;
                    const int32_t bit_off = bit_pos & 7;
                    const uint32_t shifted = ((uint32_t)val) << (uint32_t)bit_off;
                    dst_base[byte_idx] |= (uint8_t)(shifted & 0xFFu);
                    if (bit_off + flat_bits > 8) {
                        dst_base[byte_idx + 1] |= (uint8_t)((shifted >> 8) & 0xFFu);
                    }
                }
                bit_pos += flat_bits;
                vox++;
            }
        }
    }

    *out_octree_mask64 = octree_mask64;
    return GL_OK;
}

int32_t gl_lca_unpack_flat_ordinals_scalar(
    const uint8_t* flat_payload,
    int32_t payload_len,
    int32_t flat_bits,
    int32_t pal_len,
    int32_t* out_yzx,
    int32_t out_len
) {
    if (flat_payload == NULL || out_yzx == NULL) {
        return GL_ERR_NULL;
    }
    if (flat_bits < 1 || flat_bits > 12 || pal_len < 1) {
        return GL_ERR_INVALID_ARG;
    }
    if (out_len < GOLDLEAF_SECTION_VOXELS) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    const int32_t required_bytes = (GOLDLEAF_SECTION_VOXELS * flat_bits + 7) >> 3;
    if (payload_len < required_bytes) {
        return GL_ERR_BOUNDS;
    }

    if (flat_bits == 1) {
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t ord = (flat_payload[i >> 3] >> (uint32_t)(i & 7)) & 1;
            out_yzx[i] = ord < pal_len ? ord : 0;
        }
        return GL_OK;
    }
    if (flat_bits == 2) {
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t ord = (flat_payload[i >> 2] >> (uint32_t)((i & 3) << 1)) & 3;
            out_yzx[i] = ord < pal_len ? ord : 0;
        }
        return GL_OK;
    }
    if (flat_bits == 4) {
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t ord = (flat_payload[i >> 1] >> (uint32_t)((i & 1) << 2)) & 0xF;
            out_yzx[i] = ord < pal_len ? ord : 0;
        }
        return GL_OK;
    }
    if (flat_bits == 8) {
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t ord = (int32_t)flat_payload[i];
            out_yzx[i] = ord < pal_len ? ord : 0;
        }
        return GL_OK;
    }

    const uint32_t mask = (1u << (uint32_t)flat_bits) - 1u;
    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        const int32_t bit_pos = i * flat_bits;
        const int32_t byte_idx = bit_pos >> 3;
        const uint32_t bit_off = (uint32_t)(bit_pos & 7);
        uint32_t word = (uint32_t)flat_payload[byte_idx];
        if (byte_idx + 1 < payload_len) {
            word |= ((uint32_t)flat_payload[byte_idx + 1]) << 8;
        }
        if (byte_idx + 2 < payload_len) {
            word |= ((uint32_t)flat_payload[byte_idx + 2]) << 16;
        }
        const int32_t ord = (int32_t)((word >> bit_off) & mask);
        out_yzx[i] = ord < pal_len ? ord : 0;
    }
    return GL_OK;
}

/* Public dispatched entry points. */

GL_EXPORT int32_t gl_antixray_octree_mask64(
    const int32_t* block_ids,
    int32_t len,
    int32_t air_id,
    uint64_t* out_mask
) {
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t active_isa = gl_get_active_isa();
        if (active_isa >= GL_ISA_AVX512) {
            return gl_antixray_octree_mask64_avx512(block_ids, len, air_id, out_mask);
        }
        if (active_isa >= GL_ISA_AVX2) {
            return gl_antixray_octree_mask64_avx2(block_ids, len, air_id, out_mask);
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (gl_get_active_isa() >= GL_ISA_NEON) {
        return gl_antixray_octree_mask64_neon(block_ids, len, air_id, out_mask);
    }
#endif
    return gl_antixray_octree_mask64_scalar(block_ids, len, air_id, out_mask);
}

GL_EXPORT int32_t gl_antixray_obfuscate_mode1(
    const int32_t* src_ids,
    int32_t* dst_ids,
    int32_t len,
    uint64_t octree_mask64,
    const uint8_t* hidden_ore_mask,
    int32_t hidden_ore_mask_len,
    const uint8_t* opaque_mask,
    int32_t opaque_mask_len,
    int32_t replacement_id,
    int32_t assume_boundary_opaque,
    int32_t* out_stats3
) {
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t active_isa = gl_get_active_isa();
        if (active_isa >= GL_ISA_AVX512) {
            return gl_antixray_obfuscate_mode1_avx512(
                src_ids, dst_ids, len, octree_mask64,
                hidden_ore_mask, hidden_ore_mask_len,
                opaque_mask, opaque_mask_len,
                replacement_id, assume_boundary_opaque, out_stats3
            );
        }
        if (active_isa >= GL_ISA_AVX2) {
            return gl_antixray_obfuscate_mode1_avx2(
                src_ids, dst_ids, len, octree_mask64,
                hidden_ore_mask, hidden_ore_mask_len,
                opaque_mask, opaque_mask_len,
                replacement_id, assume_boundary_opaque, out_stats3
            );
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (gl_get_active_isa() >= GL_ISA_NEON) {
        return gl_antixray_obfuscate_mode1_neon(
            src_ids, dst_ids, len, octree_mask64,
            hidden_ore_mask, hidden_ore_mask_len,
            opaque_mask, opaque_mask_len,
            replacement_id, assume_boundary_opaque, out_stats3
        );
    }
#endif
    return gl_antixray_obfuscate_mode1_scalar(
        src_ids, dst_ids, len, octree_mask64,
        hidden_ore_mask, hidden_ore_mask_len,
        opaque_mask, opaque_mask_len,
        replacement_id, assume_boundary_opaque, out_stats3
    );
}

GL_EXPORT int32_t gl_antixray_obfuscate_mode2(
    const int32_t* src_ids,
    int32_t* dst_ids,
    int32_t len,
    uint64_t octree_mask64,
    const uint8_t* opaque_mask,
    int32_t opaque_mask_len,
    const int32_t* replacement_ids,
    int32_t replacement_len,
    int32_t assume_boundary_opaque,
    int32_t* out_stats3
) {
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t active_isa = gl_get_active_isa();
        if (active_isa >= GL_ISA_AVX512) {
            return gl_antixray_obfuscate_mode2_avx512(
                src_ids, dst_ids, len, octree_mask64,
                opaque_mask, opaque_mask_len,
                replacement_ids, replacement_len,
                assume_boundary_opaque, out_stats3
            );
        }
        if (active_isa >= GL_ISA_AVX2) {
            return gl_antixray_obfuscate_mode2_avx2(
                src_ids, dst_ids, len, octree_mask64,
                opaque_mask, opaque_mask_len,
                replacement_ids, replacement_len,
                assume_boundary_opaque, out_stats3
            );
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (gl_get_active_isa() >= GL_ISA_NEON) {
        return gl_antixray_obfuscate_mode2_neon(
            src_ids, dst_ids, len, octree_mask64,
            opaque_mask, opaque_mask_len,
            replacement_ids, replacement_len,
            assume_boundary_opaque, out_stats3
        );
    }
#endif
    return gl_antixray_obfuscate_mode2_scalar(
        src_ids, dst_ids, len, octree_mask64,
        opaque_mask, opaque_mask_len,
        replacement_ids, replacement_len,
        assume_boundary_opaque, out_stats3
    );
}

GL_EXPORT int32_t gl_lca_encode_flat_bitpack(
    const int64_t* storage_raw,
    int32_t storage_raw_len,
    int32_t storage_bits,
    int32_t flat_bits,
    int32_t pal_len,
    const int32_t* yzx_to_octant6,
    int32_t yzx_lut_len,
    uint8_t* out_buf,
    int32_t out_offset,
    int32_t out_buf_len,
    uint64_t* out_octree_mask64
) {
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t active_isa = gl_get_active_isa();
        if (active_isa >= GL_ISA_AVX512) {
            return gl_lca_encode_flat_bitpack_avx512(
                storage_raw, storage_raw_len, storage_bits, flat_bits, pal_len,
                yzx_to_octant6, yzx_lut_len, out_buf, out_offset, out_buf_len, out_octree_mask64
            );
        }
        if (active_isa >= GL_ISA_AVX2) {
            return gl_lca_encode_flat_bitpack_avx2(
                storage_raw, storage_raw_len, storage_bits, flat_bits, pal_len,
                yzx_to_octant6, yzx_lut_len, out_buf, out_offset, out_buf_len, out_octree_mask64
            );
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (gl_get_active_isa() >= GL_ISA_NEON) {
        return gl_lca_encode_flat_bitpack_neon(
            storage_raw, storage_raw_len, storage_bits, flat_bits, pal_len,
            yzx_to_octant6, yzx_lut_len, out_buf, out_offset, out_buf_len, out_octree_mask64
        );
    }
#endif
    return gl_lca_encode_flat_bitpack_scalar(
        storage_raw, storage_raw_len, storage_bits, flat_bits, pal_len,
        yzx_to_octant6, yzx_lut_len, out_buf, out_offset, out_buf_len, out_octree_mask64
    );
}

GL_EXPORT int32_t gl_lca_pack_ordinals_flat_bitpack(
    const int32_t* yzx_ordinals,
    int32_t len,
    int32_t flat_bits,
    int32_t pal_len,
    const int32_t* yzx_to_octant6,
    int32_t yzx_lut_len,
    uint8_t* out_buf,
    int32_t out_offset,
    int32_t out_buf_len,
    uint64_t* out_octree_mask64
) {
    if (yzx_ordinals == NULL || out_buf == NULL) {
        return GL_ERR_NULL;
    }
    if (len != GOLDLEAF_SECTION_VOXELS || flat_bits < 1 || flat_bits > 12 || pal_len < 2
        || pal_len > (1 << flat_bits) || out_offset < 0 || out_buf_len < out_offset) {
        return GL_ERR_INVALID_ARG;
    }
    const int32_t required_bytes = (GOLDLEAF_SECTION_VOXELS * flat_bits + 7) >> 3;
    if (out_buf_len - out_offset < required_bytes) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    const int compute_mask = (yzx_to_octant6 != NULL && yzx_lut_len == GOLDLEAF_SECTION_VOXELS && out_octree_mask64 != NULL);
    uint8_t* dst = out_buf + out_offset;
    uint64_t octree_mask = 0ULL;

    if (flat_bits == 1) {
        for (int32_t b = 0; b < 512; b++) {
            const int32_t base = b << 3;
            uint32_t acc = 0u;
            for (int32_t k = 0; k < 8; k++) {
                const int32_t ord = yzx_ordinals[base + k];
                if ((uint32_t)ord >= (uint32_t)pal_len) {
                    return GL_ERR_BOUNDS;
                }
                if (ord != 0) {
                    acc |= (1u << (uint32_t)k);
                    if (compute_mask) {
                        octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[base + k] & 63));
                    }
                }
            }
            dst[b] = (uint8_t)acc;
        }
    } else if (flat_bits == 2) {
        for (int32_t b = 0; b < 1024; b++) {
            const int32_t base = b << 2;
            const int32_t o0 = yzx_ordinals[base + 0];
            const int32_t o1 = yzx_ordinals[base + 1];
            const int32_t o2 = yzx_ordinals[base + 2];
            const int32_t o3 = yzx_ordinals[base + 3];
            if ((uint32_t)o0 >= (uint32_t)pal_len || (uint32_t)o1 >= (uint32_t)pal_len
                || (uint32_t)o2 >= (uint32_t)pal_len || (uint32_t)o3 >= (uint32_t)pal_len) {
                return GL_ERR_BOUNDS;
            }
            dst[b] = (uint8_t)((uint32_t)o0 | ((uint32_t)o1 << 2u) | ((uint32_t)o2 << 4u) | ((uint32_t)o3 << 6u));
            if (compute_mask) {
                if (o0 != 0) octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[base + 0] & 63));
                if (o1 != 0) octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[base + 1] & 63));
                if (o2 != 0) octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[base + 2] & 63));
                if (o3 != 0) octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[base + 3] & 63));
            }
        }
    } else if (flat_bits == 4) {
        for (int32_t b = 0; b < 2048; b++) {
            const int32_t base = b << 1;
            const int32_t o0 = yzx_ordinals[base + 0];
            const int32_t o1 = yzx_ordinals[base + 1];
            if ((uint32_t)o0 >= (uint32_t)pal_len || (uint32_t)o1 >= (uint32_t)pal_len) {
                return GL_ERR_BOUNDS;
            }
            dst[b] = (uint8_t)((uint32_t)o0 | ((uint32_t)o1 << 4u));
            if (compute_mask) {
                if (o0 != 0) octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[base + 0] & 63));
                if (o1 != 0) octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[base + 1] & 63));
            }
        }
    } else if (flat_bits == 8) {
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t ord = yzx_ordinals[i];
            if ((uint32_t)ord >= (uint32_t)pal_len) {
                return GL_ERR_BOUNDS;
            }
            dst[i] = (uint8_t)ord;
            if (compute_mask && ord != 0) {
                octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[i] & 63));
            }
        }
    } else {
        memset(dst, 0, (size_t)required_bytes);
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t ord = yzx_ordinals[i];
            if ((uint32_t)ord >= (uint32_t)pal_len) {
                return GL_ERR_BOUNDS;
            }
            if (ord != 0) {
                if (compute_mask) {
                    octree_mask |= (1ULL << (uint32_t)(yzx_to_octant6[i] & 63));
                }
                const int32_t bit_pos = i * flat_bits;
                const int32_t byte_idx = bit_pos >> 3;
                const uint32_t bit_off = (uint32_t)(bit_pos & 7);
                const uint32_t shifted = ((uint32_t)ord) << bit_off;
                dst[byte_idx] |= (uint8_t)(shifted & 0xFFu);
                if (byte_idx + 1 < required_bytes) {
                    dst[byte_idx + 1] |= (uint8_t)((shifted >> 8u) & 0xFFu);
                }
                if (byte_idx + 2 < required_bytes && (bit_off + (uint32_t)flat_bits) > 16u) {
                    dst[byte_idx + 2] |= (uint8_t)((shifted >> 16u) & 0xFFu);
                }
            }
        }
    }

    if (out_octree_mask64 != NULL) {
        *out_octree_mask64 = octree_mask;
    }
    return GL_OK;
}

GL_EXPORT int32_t gl_lca_unpack_flat_ordinals(
    const uint8_t* flat_payload,
    int32_t payload_len,
    int32_t flat_bits,
    int32_t pal_len,
    int32_t* out_yzx,
    int32_t out_len
) {
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t active_isa = gl_get_active_isa();
        if (active_isa >= GL_ISA_AVX512) {
            return gl_lca_unpack_flat_ordinals_avx512(
                flat_payload, payload_len, flat_bits, pal_len, out_yzx, out_len,
                active_isa >= GL_ISA_AVX512_VNNI ? 1 : 0
            );
        }
        if (active_isa >= GL_ISA_AVX2) {
            return gl_lca_unpack_flat_ordinals_avx2(flat_payload, payload_len, flat_bits, pal_len, out_yzx, out_len);
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (gl_get_active_isa() >= GL_ISA_NEON) {
        return gl_lca_unpack_flat_ordinals_neon(flat_payload, payload_len, flat_bits, pal_len, out_yzx, out_len);
    }
#endif
    return gl_lca_unpack_flat_ordinals_scalar(flat_payload, payload_len, flat_bits, pal_len, out_yzx, out_len);
}

static inline uint64_t gl_rotl64(uint64_t x, unsigned int k) {
    return (x << k) | (x >> (64u - k));
}

static inline uint64_t gl_xoro_next_long(uint64_t* s0p, uint64_t* s1p) {
    const uint64_t s0 = *s0p;
    uint64_t s1 = *s1p;
    const uint64_t result = gl_rotl64(s0 + s1, 17u) + s0;
    s1 ^= s0;
    *s0p = gl_rotl64(s0, 49u) ^ s1 ^ (s1 << 21u);
    *s1p = gl_rotl64(s1, 28u);
    return result;
}

static inline double gl_xoro_next_double(uint64_t* s0p, uint64_t* s1p) {
    const uint64_t upper = gl_xoro_next_long(s0p, s1p) >> 38u;
    const uint64_t lower = gl_xoro_next_long(s0p, s1p) >> 37u;
    return (double)((upper << 27u) + lower) * 1.1102230246251565e-16;
}

GL_EXPORT int32_t gl_ore_rasterize_veins_batch(
    const int32_t* vein_meta4,
    const float* vein_rel6,
    const uint64_t* vein_seeds2,
    int32_t vein_count,
    int32_t region_min_x,
    int32_t region_min_z,
    int32_t min_build_y,
    int32_t max_build_y,
    int32_t* out_slices2,
    uint32_t* out_voxels,
    int32_t out_max_voxels,
    int32_t* out_total_voxels
) {
    if (vein_meta4 == NULL || vein_rel6 == NULL || vein_seeds2 == NULL
        || out_slices2 == NULL || out_voxels == NULL || out_total_voxels == NULL) {
        return GL_ERR_NULL;
    }
    if (vein_count < 0 || out_max_voxels < 0 || min_build_y > max_build_y) {
        return GL_ERR_INVALID_ARG;
    }
    if (vein_count == 0) {
        *out_total_voxels = 0;
        return GL_OK;
    }

    int32_t total_voxels = 0;
    uint64_t tested[1024]; /* 65,536 bits on stack; zero malloc (S-002). */

    for (int32_t v = 0; v < vein_count; v++) {
        const int32_t x_start = vein_meta4[v * 4 + 0];
        const int32_t y_start = vein_meta4[v * 4 + 1];
        const int32_t z_start = vein_meta4[v * 4 + 2];
        const uint32_t packed_meta = (uint32_t)vein_meta4[v * 4 + 3];
        const int32_t size = (int32_t)(packed_meta & 0xFFu);
        const int32_t size_xz = (int32_t)((packed_meta >> 8u) & 0xFFu);
        const int32_t size_y = (int32_t)((packed_meta >> 16u) & 0xFFu);

        if (size <= 0 || size > 64 || size_xz <= 0 || size_y <= 0) {
            out_slices2[v * 2 + 0] = 0;
            out_slices2[v * 2 + 1] = -1;
            continue;
        }
        const int64_t total_bits64 = (int64_t)size_xz * (int64_t)size_xz * (int64_t)size_y;
        if (total_bits64 <= 0 || total_bits64 > 65536) {
            out_slices2[v * 2 + 0] = 0;
            out_slices2[v * 2 + 1] = -1;
            continue;
        }

        const double x0 = (double)x_start + (double)vein_rel6[v * 6 + 0];
        const double x1 = (double)x_start + (double)vein_rel6[v * 6 + 1];
        const double y0 = (double)y_start + (double)vein_rel6[v * 6 + 2];
        const double y1 = (double)y_start + (double)vein_rel6[v * 6 + 3];
        const double z0 = (double)z_start + (double)vein_rel6[v * 6 + 4];
        const double z1 = (double)z_start + (double)vein_rel6[v * 6 + 5];
        uint64_t s0 = vein_seeds2[v * 2 + 0];
        uint64_t s1 = vein_seeds2[v * 2 + 1];

        double spheres[64 * 4];
        const double size_div16 = (double)size * 0.0625;
        for (int32_t i = 0; i < size; i++) {
            const float step = (float)i / (float)size;
            const double dstep = (double)step;
            const double xx = x0 + dstep * (x1 - x0);
            const double yy = y0 + dstep * (y1 - y0);
            const double zz = z0 + dstep * (z1 - z0);
            const double ss = gl_xoro_next_double(&s0, &s1) * size_div16;
            const double r = ((double)(sinf(3.141592653589793f * step) + 1.0f) * ss + 1.0) * 0.5;
            spheres[i * 4 + 0] = xx;
            spheres[i * 4 + 1] = yy;
            spheres[i * 4 + 2] = zz;
            spheres[i * 4 + 3] = r;
        }

        for (int32_t i1 = 0; i1 < size - 1; i1++) {
            if (spheres[i1 * 4 + 3] <= 0.0) {
                continue;
            }
            for (int32_t i2 = i1 + 1; i2 < size; i2++) {
                if (spheres[i2 * 4 + 3] <= 0.0) {
                    continue;
                }
                const double dx = spheres[i1 * 4 + 0] - spheres[i2 * 4 + 0];
                const double dy = spheres[i1 * 4 + 1] - spheres[i2 * 4 + 1];
                const double dz = spheres[i1 * 4 + 2] - spheres[i2 * 4 + 2];
                const double dr = spheres[i1 * 4 + 3] - spheres[i2 * 4 + 3];
                if (dr * dr > dx * dx + dy * dy + dz * dz) {
                    if (dr > 0.0) {
                        spheres[i2 * 4 + 3] = -1.0;
                    } else {
                        spheres[i1 * 4 + 3] = -1.0;
                    }
                }
            }
        }

        const size_t clear_words = (size_t)((total_bits64 + 63) >> 6);
        memset(tested, 0, clear_words * sizeof(uint64_t));

        const int32_t z_stride = size_xz * size_y;
        const int32_t slice_base = total_voxels;
        int32_t count = 0;
        int overflowed = 0;

        for (int32_t i = 0; i < size && !overflowed; i++) {
            const double r = spheres[i * 4 + 3];
            if (r <= 0.0) {
                continue;
            }
            const double xx = spheres[i * 4 + 0];
            const double yy = spheres[i * 4 + 1];
            const double zz = spheres[i * 4 + 2];
            const double inv_r = 1.0 / r;

            int32_t x_min = (int32_t)floor(xx - r);
            if (x_min < x_start) x_min = x_start;
            int32_t y_min = (int32_t)floor(yy - r);
            if (y_min < y_start) y_min = y_start;
            int32_t z_min = (int32_t)floor(zz - r);
            if (z_min < z_start) z_min = z_start;

            int32_t x_max = (int32_t)floor(xx + r);
            if (x_max < x_min) x_max = x_min;
            int32_t y_max = (int32_t)floor(yy + r);
            if (y_max < y_min) y_max = y_min;
            int32_t z_max = (int32_t)floor(zz + r);
            if (z_max < z_min) z_max = z_min;

            if (x_min < region_min_x) x_min = region_min_x;
            if (x_max > region_min_x + 47) x_max = region_min_x + 47;
            if (z_min < region_min_z) z_min = region_min_z;
            if (z_max > region_min_z + 47) z_max = region_min_z + 47;
            if (y_min < min_build_y) y_min = min_build_y;
            if (y_max > max_build_y) y_max = max_build_y;

            for (int32_t x = x_min; x <= x_max && !overflowed; x++) {
                const double xd = ((double)x + 0.5 - xx) * inv_r;
                const double xd_sq = xd * xd;
                if (xd_sq >= 1.0) {
                    continue;
                }
                const int32_t rx = x - region_min_x;
                const int32_t x_bit_base = x - x_start;
                for (int32_t z = z_min; z <= z_max && !overflowed; z++) {
                    const double zd = ((double)z + 0.5 - zz) * inv_r;
                    const double xzd_sq = xd_sq + zd * zd;
                    if (xzd_sq >= 1.0) {
                        continue;
                    }
                    const int32_t rz = z - region_min_z;
                    const int32_t xz_bit_base = x_bit_base + (z - z_start) * z_stride;
                    const uint32_t xz_packed = (uint32_t)(rx & 63) | ((uint32_t)(rz & 63) << 6u);
                    for (int32_t y = y_min; y <= y_max; y++) {
                        const double yd = ((double)y + 0.5 - yy) * inv_r;
                        if (xzd_sq + yd * yd >= 1.0) {
                            continue;
                        }
                        const int32_t bit_idx = xz_bit_base + (y - y_start) * size_xz;
                        if (bit_idx >= 0 && (int64_t)bit_idx < total_bits64) {
                            const uint64_t bit = 1ULL << (uint32_t)(bit_idx & 63);
                            if ((tested[bit_idx >> 6] & bit) != 0ULL) {
                                continue;
                            }
                            tested[bit_idx >> 6] |= bit;
                        }
                        const int32_t ry = y - min_build_y;
                        if (ry < 0 || ry > 511) {
                            continue;
                        }
                        if (slice_base + count >= out_max_voxels) {
                            overflowed = 1;
                            break;
                        }
                        out_voxels[slice_base + count] = xz_packed | ((uint32_t)(ry & 511) << 12u);
                        count++;
                    }
                }
            }
        }

        if (overflowed) {
            out_slices2[v * 2 + 0] = 0;
            out_slices2[v * 2 + 1] = -1;
        } else {
            out_slices2[v * 2 + 0] = slice_base;
            out_slices2[v * 2 + 1] = count;
            total_voxels += count;
        }
    }

    *out_total_voxels = total_voxels;
    return GL_OK;
}

GL_EXPORT int32_t gl_light_compute_chunk(
    const uint8_t* voxel_info,
    int32_t active_secs,
    int32_t has_blk,
    uint8_t* scratch_light_grid,
    int32_t scratch_len,
    uint8_t* out_sky_nibbles,
    uint8_t* out_blk_nibbles,
    uint8_t* out_sec_flags
) {
#if defined(__x86_64__) || defined(_M_X64)
    if (gl_get_active_isa() >= GL_ISA_AVX512) {
        return gl_light_compute_chunk_avx512(
            voxel_info, active_secs, has_blk, scratch_light_grid, scratch_len,
            out_sky_nibbles, out_blk_nibbles, out_sec_flags
        );
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (gl_get_active_isa() >= GL_ISA_NEON) {
        return gl_light_compute_chunk_neon(
            voxel_info, active_secs, has_blk, scratch_light_grid, scratch_len,
            out_sky_nibbles, out_blk_nibbles, out_sec_flags
        );
    }
#endif
    if (voxel_info == NULL || scratch_light_grid == NULL
        || out_sky_nibbles == NULL || out_sec_flags == NULL) {
        return GL_ERR_NULL;
    }
    if (has_blk != 0 && out_blk_nibbles == NULL) {
        return GL_ERR_NULL;
    }
    if (active_secs <= 0 || active_secs > 64) {
        return GL_ERR_INVALID_ARG;
    }
    const int32_t total_voxels = active_secs * GOLDLEAF_SECTION_VOXELS;
    if (scratch_len < total_voxels) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    const int32_t H = active_secs << 4;

    /* Pass 1: Vertical sky-column drop + block emission seeding. */
    for (int32_t col = 0; col < 256; col++) {
        int32_t sky_open = 1;
        for (int32_t y = H - 1; y >= 0; y--) {
            const int32_t idx = (y << 8) | col;
            const uint8_t info = voxel_info[idx];
            const uint32_t op = (uint32_t)(info & 15u);
            const uint32_t em = (uint32_t)(info >> 4u);
            uint32_t sky = 0u;
            if (sky_open) {
                if (op == 0u) {
                    sky = 15u;
                } else {
                    sky_open = 0;
                }
            }
            const uint32_t blk = has_blk ? em : 0u;
            scratch_light_grid[idx] = (uint8_t)((blk << 4u) | sky);
        }
    }

    /* Pass 2: Exact 3D monotone fixed-point propagation (max 14 passes, early exit). */
    for (int32_t iter = 0; iter < 14; iter++) {
        int32_t changed = 0;

        /* Top-down + 4-horizontal sweep (in-place Gauss-Seidel converges to identical fixed point). */
        for (int32_t y = H - 1; y >= 0; y--) {
            const int32_t row_base = y << 8;
            for (int32_t lz = 0; lz < 16; lz++) {
                const int32_t z_base = row_base | (lz << 4);
                for (int32_t lx = 0; lx < 16; lx++) {
                    const int32_t idx = z_base | lx;
                    const uint32_t op = (uint32_t)(voxel_info[idx] & 15u);
                    if (op >= 15u) {
                        continue;
                    }
                    const int32_t atten = op > 1u ? (int32_t)op : 1;
                    const uint8_t cur = scratch_light_grid[idx];
                    int32_t cur_sky = (int32_t)(cur & 15u);
                    int32_t cur_blk = (int32_t)(cur >> 4u);

                    int32_t max_sky = (y == H - 1) ? 15 : (int32_t)(scratch_light_grid[idx + 256] & 15u);
                    int32_t max_blk = (y == H - 1) ? 0 : (int32_t)(scratch_light_grid[idx + 256] >> 4u);

                    if (y > 0) {
                        const uint8_t dn = scratch_light_grid[idx - 256];
                        const int32_t ds = (int32_t)(dn & 15u);
                        const int32_t db = (int32_t)(dn >> 4u);
                        if (ds > max_sky) max_sky = ds;
                        if (db > max_blk) max_blk = db;
                    }
                    if (lx > 0) {
                        const uint8_t nb = scratch_light_grid[idx - 1];
                        const int32_t ns = (int32_t)(nb & 15u);
                        const int32_t nbk = (int32_t)(nb >> 4u);
                        if (ns > max_sky) max_sky = ns;
                        if (nbk > max_blk) max_blk = nbk;
                    }
                    if (lx < 15) {
                        const uint8_t nb = scratch_light_grid[idx + 1];
                        const int32_t ns = (int32_t)(nb & 15u);
                        const int32_t nbk = (int32_t)(nb >> 4u);
                        if (ns > max_sky) max_sky = ns;
                        if (nbk > max_blk) max_blk = nbk;
                    }
                    if (lz > 0) {
                        const uint8_t nb = scratch_light_grid[idx - 16];
                        const int32_t ns = (int32_t)(nb & 15u);
                        const int32_t nbk = (int32_t)(nb >> 4u);
                        if (ns > max_sky) max_sky = ns;
                        if (nbk > max_blk) max_blk = nbk;
                    }
                    if (lz < 15) {
                        const uint8_t nb = scratch_light_grid[idx + 16];
                        const int32_t ns = (int32_t)(nb & 15u);
                        const int32_t nbk = (int32_t)(nb >> 4u);
                        if (ns > max_sky) max_sky = ns;
                        if (nbk > max_blk) max_blk = nbk;
                    }

                    const int32_t cand_sky = max_sky - atten;
                    int32_t updated = 0;
                    if (cand_sky > cur_sky) {
                        cur_sky = cand_sky;
                        updated = 1;
                    }
                    if (has_blk) {
                        const int32_t cand_blk = max_blk - atten;
                        if (cand_blk > cur_blk) {
                            cur_blk = cand_blk;
                            updated = 1;
                        }
                    }
                    if (updated) {
                        scratch_light_grid[idx] = (uint8_t)((cur_blk << 4) | cur_sky);
                        changed = 1;
                    }
                }
            }
        }

        /* Bottom-up + reverse-horizontal sweep (resolves upward & -X/-Z propagation in 1 pass). */
        for (int32_t y = 0; y < H; y++) {
            const int32_t row_base = y << 8;
            for (int32_t lz = 15; lz >= 0; lz--) {
                const int32_t z_base = row_base | (lz << 4);
                for (int32_t lx = 15; lx >= 0; lx--) {
                    const int32_t idx = z_base | lx;
                    const uint32_t op = (uint32_t)(voxel_info[idx] & 15u);
                    if (op >= 15u) {
                        continue;
                    }
                    const int32_t atten = op > 1u ? (int32_t)op : 1;
                    const uint8_t cur = scratch_light_grid[idx];
                    int32_t cur_sky = (int32_t)(cur & 15u);
                    int32_t cur_blk = (int32_t)(cur >> 4u);

                    int32_t max_sky = 0;
                    int32_t max_blk = 0;
                    if (y > 0) {
                        const uint8_t dn = scratch_light_grid[idx - 256];
                        max_sky = (int32_t)(dn & 15u);
                        max_blk = (int32_t)(dn >> 4u);
                    }
                    if (lx < 15) {
                        const uint8_t nb = scratch_light_grid[idx + 1];
                        const int32_t ns = (int32_t)(nb & 15u);
                        const int32_t nbk = (int32_t)(nb >> 4u);
                        if (ns > max_sky) max_sky = ns;
                        if (nbk > max_blk) max_blk = nbk;
                    }
                    if (lz < 15) {
                        const uint8_t nb = scratch_light_grid[idx + 16];
                        const int32_t ns = (int32_t)(nb & 15u);
                        const int32_t nbk = (int32_t)(nb >> 4u);
                        if (ns > max_sky) max_sky = ns;
                        if (nbk > max_blk) max_blk = nbk;
                    }

                    const int32_t cand_sky = max_sky - atten;
                    int32_t updated = 0;
                    if (cand_sky > cur_sky) {
                        cur_sky = cand_sky;
                        updated = 1;
                    }
                    if (has_blk) {
                        const int32_t cand_blk = max_blk - atten;
                        if (cand_blk > cur_blk) {
                            cur_blk = cand_blk;
                            updated = 1;
                        }
                    }
                    if (updated) {
                        scratch_light_grid[idx] = (uint8_t)((cur_blk << 4) | cur_sky);
                        changed = 1;
                    }
                }
            }
        }

        if (!changed) {
            break;
        }
    }

    /* Pass 3: Pack Starlight byte[2048] nibbles + per-section summary flags. */
    for (int32_t s = 0; s < active_secs; s++) {
        const int32_t y_base = s << 4;
        const int32_t out_sec_off = s * 2048;
        int32_t s_sky_or = 0;
        int32_t s_sky_and = 15;
        int32_t s_blk_or = 0;
        int32_t s_leak = 0;

        for (int32_t ly = 0; ly < 16; ly++) {
            const uint8_t* row = scratch_light_grid + ((y_base + ly) << 8);
            uint8_t* sky_out = out_sky_nibbles + out_sec_off + (ly << 7);
            uint8_t* blk_out = has_blk ? (out_blk_nibbles + out_sec_off + (ly << 7)) : NULL;
            for (int32_t pair = 0; pair < 128; pair++) {
                const uint8_t v0 = row[pair << 1];
                const uint8_t v1 = row[(pair << 1) | 1];
                const int32_t sky0 = (int32_t)(v0 & 15u);
                const int32_t sky1 = (int32_t)(v1 & 15u);
                const int32_t blk0 = (int32_t)(v0 >> 4u);
                const int32_t blk1 = (int32_t)(v1 >> 4u);
                sky_out[pair] = (uint8_t)((sky1 << 4) | sky0);
                if (blk_out != NULL) {
                    blk_out[pair] = (uint8_t)((blk1 << 4) | blk0);
                }
                s_sky_or |= sky0 | sky1;
                s_sky_and &= sky0 & sky1;
                s_blk_or |= blk0 | blk1;
                if (s == 0 && ly == 0 && ((sky0 | sky1 | blk0 | blk1) != 0)) {
                    s_leak = 1;
                }
            }
        }
        uint8_t f = 0u;
        if (s_sky_or == 0) f |= 1u;
        if (s_sky_and == 15) f |= 2u;
        if (s_blk_or == 0) f |= 4u;
        if (s_leak != 0) f |= 8u;
        out_sec_flags[s] = f;
    }

    return GL_OK;
}

static inline uint64_t gl_read_u64_be(const uint8_t* p) {
    return ((uint64_t)p[0] << 56u)
        | ((uint64_t)p[1] << 48u)
        | ((uint64_t)p[2] << 40u)
        | ((uint64_t)p[3] << 32u)
        | ((uint64_t)p[4] << 24u)
        | ((uint64_t)p[5] << 16u)
        | ((uint64_t)p[6] << 8u)
        | (uint64_t)p[7];
}

static inline int32_t gl_lca_emit_run(
    int32_t start,
    int32_t end,
    int32_t ord,
    const int32_t* curve_to_yzx,
    const int32_t* chunk_base,
    int32_t chunk_base_len,
    int32_t chunk_shift,
    int32_t chunk_mask,
    int32_t* out_yzx
) {
    if (start < 0 || end < start || end > GOLDLEAF_SECTION_VOXELS) {
        return GL_ERR_BOUNDS;
    }
    if (chunk_base_len == 0) {
        for (int32_t c = start; c < end; c++) {
            const int32_t yzx = curve_to_yzx[c];
            if (yzx < 0 || yzx >= GOLDLEAF_SECTION_VOXELS) {
                return GL_ERR_BOUNDS;
            }
            out_yzx[yzx] = ord;
        }
        return GL_OK;
    }
    int32_t c = start;
    while (c < end) {
        const int32_t chunk_idx = c >> chunk_shift;
        if (chunk_idx < 0 || chunk_idx >= chunk_base_len) {
            return GL_ERR_BOUNDS;
        }
        const int32_t base = chunk_base[chunk_idx];
        const int32_t next_chunk = (chunk_idx + 1) << chunk_shift;
        const int32_t seg_end = end < next_chunk ? end : next_chunk;
        for (; c < seg_end; c++) {
            const int32_t h = base | (c & chunk_mask);
            if (h < 0 || h >= GOLDLEAF_SECTION_VOXELS) {
                return GL_ERR_BOUNDS;
            }
            const int32_t yzx = curve_to_yzx[h];
            if (yzx < 0 || yzx >= GOLDLEAF_SECTION_VOXELS) {
                return GL_ERR_BOUNDS;
            }
            out_yzx[yzx] = ord;
        }
    }
    return GL_OK;
}

GL_EXPORT int32_t gl_lca_unpack_delta_roaring(
    const uint8_t* payload,
    int32_t payload_len,
    const int16_t* container_offsets,
    int32_t container_count,
    int32_t curve_id,
    uint64_t octree_mask64,
    const int32_t* curve_to_yzx,
    int32_t curve_lut_len,
    int32_t* out_yzx,
    int32_t out_len
) {
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t active_isa = gl_get_active_isa();
        if (active_isa >= GL_ISA_AVX512) {
            return gl_lca_unpack_delta_roaring_avx512(
                payload, payload_len, container_offsets, container_count,
                curve_id, octree_mask64, curve_to_yzx, curve_lut_len,
                out_yzx, out_len, active_isa >= GL_ISA_AVX512_VNNI ? 1 : 0
            );
        }
    }
#endif
    if (payload == NULL || curve_to_yzx == NULL || out_yzx == NULL) {
        return GL_ERR_NULL;
    }
    if (container_count > 0 && container_offsets == NULL) {
        return GL_ERR_NULL;
    }
    if (payload_len < 0 || container_count < 0 || curve_id < 0 || curve_id > 3
        || curve_lut_len < GOLDLEAF_SECTION_VOXELS || out_len < GOLDLEAF_SECTION_VOXELS) {
        return GL_ERR_INVALID_ARG;
    }

    memset(out_yzx, 0, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));

    /* Build compact chunkBase on stack matching LcaBlockSection#buildChunkBase. */
    int32_t chunk_base[64];
    int32_t chunk_base_len = 0;
    if (octree_mask64 != ~0ULL && octree_mask64 != 0ULL) {
        if (curve_id == 1) { /* CURVE_H3 */
            uint64_t m = octree_mask64;
            while (m != 0ULL) {
                const int32_t tz = gl_ctz64(m);
                chunk_base[chunk_base_len++] = tz << 6;
                m &= (m - 1ULL);
            }
        } else if (curve_id == 0 || curve_id == 2) { /* CURVE_YZX or CURVE_Y_H2 */
            int32_t s_count = 0;
            for (int32_t oct_y = 0; oct_y < 4; oct_y++) {
                if (((octree_mask64 >> (uint32_t)(oct_y << 4)) & 0xFFFFULL) != 0ULL) {
                    s_count++;
                }
            }
            if (s_count < 4) {
                for (int32_t oct_y = 0; oct_y < 4; oct_y++) {
                    if (((octree_mask64 >> (uint32_t)(oct_y << 4)) & 0xFFFFULL) != 0ULL) {
                        chunk_base[chunk_base_len++] = oct_y << 10;
                    }
                }
            }
        }
    }

    const int32_t chunk_shift = (curve_id == 1) ? 6 : 10;
    const int32_t chunk_mask = (1 << chunk_shift) - 1;

    for (int32_t i = 0; i < container_count; i++) {
        const int32_t ord = i + 1;
        int32_t pos = (int32_t)((uint16_t)container_offsets[i] & 0x7FFFu);
        if (pos + 2 > payload_len) {
            return GL_ERR_BOUNDS;
        }
        const int32_t word16 = ((int32_t)payload[pos] << 8) | (int32_t)payload[pos + 1];
        pos += 2;
        const int32_t tag = (word16 >> 14) & 3;
        const int32_t count_or_idx = word16 & 0x3FFF;

        if (tag == 0) { /* TAG_SINGLETON */
            const int32_t sub_tag = (count_or_idx >> 12) & 3;
            const int32_t idx12 = count_or_idx & 0x0FFF;
            if (sub_tag == 0) {
                int32_t h = idx12;
                if (chunk_base_len > 0) {
                    const int32_t ci = idx12 >> chunk_shift;
                    if (ci < 0 || ci >= chunk_base_len) return GL_ERR_BOUNDS;
                    h = chunk_base[ci] | (idx12 & chunk_mask);
                }
                if (h < 0 || h >= GOLDLEAF_SECTION_VOXELS) return GL_ERR_BOUNDS;
                const int32_t yzx = curve_to_yzx[h];
                if (yzx < 0 || yzx >= GOLDLEAF_SECTION_VOXELS) return GL_ERR_BOUNDS;
                out_yzx[yzx] = ord;
            } else if (sub_tag == 1 || sub_tag == 2) {
                int32_t run_len;
                if (sub_tag == 1) {
                    if (pos >= payload_len) return GL_ERR_BOUNDS;
                    run_len = (int32_t)payload[pos++] + 2;
                } else {
                    if (pos + 2 > payload_len) return GL_ERR_BOUNDS;
                    run_len = (((int32_t)payload[pos] << 8) | (int32_t)payload[pos + 1]) + 2;
                }
                const int32_t rc = gl_lca_emit_run(
                    idx12, idx12 + run_len, ord, curve_to_yzx,
                    chunk_base, chunk_base_len, chunk_shift, chunk_mask, out_yzx);
                if (rc != GL_OK) return rc;
            } else {
                if (pos + 2 > payload_len) return GL_ERR_BOUNDS;
                const int32_t lens = (int32_t)payload[pos++];
                const int32_t run_len0 = (lens >> 4) + 1;
                const int32_t run_len1 = (lens & 0x0F) + 1;
                int32_t adj_gap = (int32_t)payload[pos++];
                if (adj_gap >= 240) {
                    if (pos >= payload_len) return GL_ERR_BOUNDS;
                    adj_gap = ((adj_gap & 0x0F) << 8) | (int32_t)payload[pos++];
                }
                const int32_t end0 = idx12 + run_len0;
                int32_t rc = gl_lca_emit_run(
                    idx12, end0, ord, curve_to_yzx,
                    chunk_base, chunk_base_len, chunk_shift, chunk_mask, out_yzx);
                if (rc != GL_OK) return rc;
                const int32_t start1 = end0 + 1 + adj_gap;
                rc = gl_lca_emit_run(
                    start1, start1 + run_len1, ord, curve_to_yzx,
                    chunk_base, chunk_base_len, chunk_shift, chunk_mask, out_yzx);
                if (rc != GL_OK) return rc;
            }
        } else if (tag == 3) { /* TAG_BITMAP */
            if (count_or_idx == 512 || (count_or_idx & 0x1000) != 0) {
                const int32_t byte_len = (count_or_idx == 512) ? 512 : (count_or_idx & 0x0FFF);
                const int32_t word_count = byte_len >> 3;
                if (pos + word_count * 8 > payload_len) return GL_ERR_BOUNDS;
                for (int32_t w = 0; w < word_count; w++) {
                    uint64_t bits64 = gl_read_u64_be(payload + pos);
                    pos += 8;
                    if (bits64 == 0ULL) continue;
                    const int32_t base_c = w << 6;
                    int32_t base_h = base_c;
                    if (chunk_base_len > 0) {
                        const int32_t ci = base_c >> chunk_shift;
                        if (ci < 0 || ci >= chunk_base_len) return GL_ERR_BOUNDS;
                        base_h = chunk_base[ci] | (base_c & chunk_mask);
                    }
                    while (bits64 != 0ULL) {
                        const int32_t bit = gl_ctz64(bits64);
                        bits64 &= (bits64 - 1ULL);
                        const int32_t h = base_h + bit;
                        if (h < 0 || h >= GOLDLEAF_SECTION_VOXELS) return GL_ERR_BOUNDS;
                        const int32_t yzx = curve_to_yzx[h];
                        if (yzx < 0 || yzx >= GOLDLEAF_SECTION_VOXELS) return GL_ERR_BOUNDS;
                        out_yzx[yzx] = ord;
                    }
                }
            } else {
                if (pos + 8 > payload_len) return GL_ERR_BOUNDS;
                uint64_t word_mask64 = gl_read_u64_be(payload + pos);
                pos += 8;
                while (word_mask64 != 0ULL) {
                    const int32_t w = gl_ctz64(word_mask64);
                    word_mask64 &= (word_mask64 - 1ULL);
                    if (pos + 8 > payload_len) return GL_ERR_BOUNDS;
                    uint64_t bits64 = gl_read_u64_be(payload + pos);
                    pos += 8;
                    const int32_t base_c = w << 6;
                    int32_t base_h = base_c;
                    if (chunk_base_len > 0) {
                        const int32_t ci = base_c >> chunk_shift;
                        if (ci < 0 || ci >= chunk_base_len) return GL_ERR_BOUNDS;
                        base_h = chunk_base[ci] | (base_c & chunk_mask);
                    }
                    while (bits64 != 0ULL) {
                        const int32_t bit = gl_ctz64(bits64);
                        bits64 &= (bits64 - 1ULL);
                        const int32_t h = base_h + bit;
                        if (h < 0 || h >= GOLDLEAF_SECTION_VOXELS) return GL_ERR_BOUNDS;
                        const int32_t yzx = curve_to_yzx[h];
                        if (yzx < 0 || yzx >= GOLDLEAF_SECTION_VOXELS) return GL_ERR_BOUNDS;
                        out_yzx[yzx] = ord;
                    }
                }
            }
        } else if (tag == 2) { /* TAG_DELTA_ARRAY */
            int32_t cursor = 0;
            for (int32_t r = 0; r < count_or_idx; r++) {
                if (pos >= payload_len) return GL_ERR_BOUNDS;
                int32_t adj_gap = (int32_t)payload[pos++];
                if (adj_gap >= 240) {
                    if (pos >= payload_len) return GL_ERR_BOUNDS;
                    adj_gap = ((adj_gap & 0x0F) << 8) | (int32_t)payload[pos++];
                }
                cursor += (r == 0) ? adj_gap : (adj_gap + 1);
                const int32_t c = cursor++;
                int32_t h = c;
                if (chunk_base_len > 0) {
                    const int32_t ci = c >> chunk_shift;
                    if (ci < 0 || ci >= chunk_base_len) return GL_ERR_BOUNDS;
                    h = chunk_base[ci] | (c & chunk_mask);
                }
                if (h < 0 || h >= GOLDLEAF_SECTION_VOXELS) return GL_ERR_BOUNDS;
                const int32_t yzx = curve_to_yzx[h];
                if (yzx < 0 || yzx >= GOLDLEAF_SECTION_VOXELS) return GL_ERR_BOUNDS;
                out_yzx[yzx] = ord;
            }
        } else { /* TAG_DELTA_RUN (1) */
            const int32_t sub_mode = (count_or_idx >> 12) & 3;
            const int32_t run_count = count_or_idx & 0x0FFF;
            const int32_t l_bits = 4 - sub_mode;
            const int32_t g_max = (1 << (4 + sub_mode)) - 1;
            const int32_t l_max = (1 << l_bits) - 1;
            int32_t cursor = 0;
            for (int32_t r = 0; r < run_count; r++) {
                if (pos >= payload_len) return GL_ERR_BOUNDS;
                const int32_t tok = (int32_t)payload[pos++];
                int32_t adj_gap = (tok >> l_bits) & g_max;
                int32_t len_m1 = tok & l_max;
                if (adj_gap == g_max) {
                    if (pos >= payload_len) return GL_ERR_BOUNDS;
                    const int32_t b0 = (int32_t)payload[pos++];
                    if (b0 < 240) {
                        adj_gap += b0;
                    } else {
                        if (pos >= payload_len) return GL_ERR_BOUNDS;
                        adj_gap += ((b0 & 0x0F) << 8) | (int32_t)payload[pos++];
                    }
                }
                if (len_m1 == l_max) {
                    int32_t extra = 0;
                    int32_t shift = 0;
                    for (;;) {
                        if (pos >= payload_len || shift >= 28) return GL_ERR_BOUNDS;
                        const uint8_t b = payload[pos++];
                        extra |= ((int32_t)(b & 0x7Fu)) << shift;
                        if ((b & 0x80u) == 0u) break;
                        shift += 7;
                    }
                    len_m1 += extra;
                }
                cursor += (r == 0) ? adj_gap : (adj_gap + 1);
                const int32_t run_end = cursor + len_m1 + 1;
                const int32_t rc = gl_lca_emit_run(
                    cursor, run_end, ord, curve_to_yzx,
                    chunk_base, chunk_base_len, chunk_shift, chunk_mask, out_yzx);
                if (rc != GL_OK) return rc;
                cursor = run_end;
            }
        }
    }

    return GL_OK;
}

static inline float gl_fabsf_inline(const float v) {
    return v < 0.0f ? -v : v;
}

static inline int32_t gl_floor_i32_inline(const float v) {
    const int32_t iv = (int32_t)v;
    return v < (float)iv ? (iv - 1) : iv;
}

typedef struct {
    float pos_x;
    float pos_y;
    float pos_z;
    float half_w;
    float half_y;
    float half_z;
    float track_d2;
    uint32_t flags;
} GlEntityIn32;

typedef struct {
    float x;
    float y;
    float z;
    float pad;
} GlPlayerIn16;

typedef struct {
    float push_dx;
    float push_dz;
    int32_t cram_count;
    int32_t np_idx;
    float np_d2;
    uint32_t pad;
    uint64_t beh_mask;
} GlEntityOut32;

#if defined(_MSC_VER)
static __declspec(thread) int32_t g_entity_cell_head[GL_ENTITY_SLAB_MAX_CELL_BUCKETS];
static __declspec(thread) int32_t g_entity_cell_next[65536];
#else
static _Thread_local int32_t g_entity_cell_head[GL_ENTITY_SLAB_MAX_CELL_BUCKETS];
static _Thread_local int32_t g_entity_cell_next[65536];
#endif

GL_EXPORT int32_t gl_entity_slab_build_cells(
    const uint8_t* in_buf,
    int32_t cap,
    int32_t n_entities,
    int32_t mode_flags,
    int32_t* out_cell_head,
    int32_t* out_cell_next,
    int32_t* out_bucket_mask
) {
    if (in_buf == NULL || out_cell_head == NULL || out_cell_next == NULL || out_bucket_mask == NULL) {
        return GL_ERR_NULL;
    }
    if (cap <= 0 || cap > 65536 || (cap & 63) != 0 || n_entities < 0 || n_entities > cap) {
        return GL_ERR_INVALID_ARG;
    }
    const int do_k2 = (mode_flags & GL_ENTITY_MODE_K2) != 0;
    const int region_has_oversized = (mode_flags & GL_ENTITY_MODE_REGION_HAS_OVERSIZED) != 0;
    if (!do_k2 || region_has_oversized || n_entities <= 0) {
        *out_bucket_mask = 0;
        return GL_OK;
    }

    int32_t buckets = GL_ENTITY_SLAB_CELL_BUCKETS;
    while (buckets < GL_ENTITY_SLAB_MAX_CELL_BUCKETS && buckets < (n_entities << 1)) {
        buckets <<= 1;
    }
    const uint32_t bucket_mask = (uint32_t)(buckets - 1);
    for (int32_t h = 0; h < buckets; h++) {
        out_cell_head[h] = -1;
    }
    const GlEntityIn32* in_ent = (const GlEntityIn32*)in_buf;
    for (int32_t i = 0; i < n_entities; i++) {
        const uint32_t f = in_ent[i].flags;
        if ((f & GL_ENTITY_FLAG_PUSHABLE) != 0u && (f & GL_ENTITY_FLAG_OVERSIZED) == 0u) {
            const int32_t cx = gl_floor_i32_inline(in_ent[i].pos_x * 0.25f);
            const int32_t cz = gl_floor_i32_inline(in_ent[i].pos_z * 0.25f);
            const uint32_t h = (((uint32_t)cx * 73856093u) ^ ((uint32_t)cz * 19349663u))
                & bucket_mask;
            out_cell_next[i] = out_cell_head[h];
            out_cell_head[h] = i;
        } else {
            out_cell_next[i] = -1;
        }
    }
    *out_bucket_mask = (int32_t)bucket_mask;
    return GL_OK;
}

static inline int32_t gl_xy_to_hilbert2d_4(int32_t x, int32_t z) {
    int32_t d = 0;
    for (int32_t s = 2; s > 0; s >>= 1) {
        const int32_t rx = (((uint32_t)x & (uint32_t)s) != 0u) ? 1 : 0;
        const int32_t rz = (((uint32_t)z & (uint32_t)s) != 0u) ? 1 : 0;
        d += s * s * ((3 * rx) ^ rz);
        if (rz == 0) {
            if (rx == 1) {
                x = s - 1 - x;
                z = s - 1 - z;
            }
            const int32_t t = x;
            x = z;
            z = t;
        }
    }
    return d;
}

static inline int32_t gl_xy_to_hilbert2d_16(int32_t x, int32_t z) {
    int32_t d = 0;
    for (int32_t s = 8; s > 0; s >>= 1) {
        const int32_t rx = (((uint32_t)x & (uint32_t)s) != 0u) ? 1 : 0;
        const int32_t rz = (((uint32_t)z & (uint32_t)s) != 0u) ? 1 : 0;
        d += s * s * ((3 * rx) ^ rz);
        if (rz == 0) {
            if (rx == 1) {
                x = s - 1 - x;
                z = s - 1 - z;
            }
            const int32_t t = x;
            x = z;
            z = t;
        }
    }
    return d;
}

/* Maps YZX voxel index [0..4095] to active-domain curve index matching
 * GoldLeafOffHeapBlockSectionBacking#mapYzxToActiveCurveIdx, returning -1 if the voxel
 * falls in a pure-majority octant/slab. */
static inline int32_t gl_map_yzx_to_active_curve_idx(
    const int32_t v,
    const uint8_t curve_id,
    const uint64_t octree_mask64,
    const uint8_t active_slab_mask4
) {
    const int32_t x = v & 15;
    const int32_t z = (v >> 4) & 15;
    const int32_t y = (v >> 8) & 15;
    const int32_t octant6 = ((y >> 2) << 4) | gl_xy_to_hilbert2d_4(x >> 2, z >> 2);
    if (((octree_mask64 >> (uint32_t)octant6) & 1ULL) == 0ULL) {
        return -1;
    }
    int32_t curve_pos;
    switch (curve_id & 3u) {
        case 0u: /* CURVE_YZX */
            curve_pos = v;
            break;
        case 1u: /* CURVE_H3 */
            curve_pos = (octant6 << 6) | ((y & 3) << 4) | gl_xy_to_hilbert2d_4(x & 3, z & 3);
            break;
        case 2u: /* CURVE_Y_H2 */
            curve_pos = (y << 8) | gl_xy_to_hilbert2d_16(x, z);
            break;
        default: /* CURVE_XZY (3) */
            curve_pos = (x << 8) | (z << 4) | y;
            break;
    }
    if (octree_mask64 == ~0ULL || octree_mask64 == 0ULL || (curve_id & 3u) == 3u) {
        return curve_pos;
    }
    if ((curve_id & 3u) == 1u) { /* CURVE_H3 */
        const uint32_t oct = (uint32_t)(curve_pos >> 6);
        const uint64_t lower_mask = (oct == 0u) ? 0ULL : ((1ULL << oct) - 1ULL);
        return (gl_popcount64(octree_mask64 & lower_mask) << 6) | (curve_pos & 63);
    }
    const uint32_t slab_mask = (uint32_t)(active_slab_mask4 & 0x0Fu);
    if (slab_mask == 0x0Fu) {
        return curve_pos;
    }
    const uint32_t oct_y = (uint32_t)(curve_pos >> 10);
    if ((slab_mask & (1u << oct_y)) == 0u) {
        return -1;
    }
    const int32_t slab_rank = gl_popcount64((uint64_t)(slab_mask & ((1u << oct_y) - 1u)));
    return (slab_rank << 10) | (curve_pos & 1023);
}

/* Zero-decode point-membership test for a single Mode A DELTA_ROARING container.
 * Returns 1 if target is present, 0 if absent, or -1 on out-of-bounds/malformed payload (S-004). */
static inline int32_t gl_delta_roaring_container_contains(
    const uint8_t* payload,
    const int32_t payload_len,
    int32_t pos,
    const int32_t target
) {
    if (pos < 0 || pos + 2 > payload_len) {
        return -1;
    }
    const int32_t word16 = ((int32_t)payload[pos] << 8) | (int32_t)payload[pos + 1];
    pos += 2;
    const int32_t tag = (word16 >> 14) & 3;
    const int32_t count_or_idx = word16 & 0x3FFF;

    if (tag == 0) { /* TAG_SINGLETON */
        const int32_t sub_tag = (count_or_idx >> 12) & 3;
        const int32_t idx12 = count_or_idx & 0x0FFF;
        if (sub_tag == 0) {
            return target == idx12 ? 1 : 0;
        }
        if (sub_tag == 1 || sub_tag == 2) {
            int32_t run_len;
            if (sub_tag == 1) {
                if (pos >= payload_len) return -1;
                run_len = (int32_t)payload[pos] + 2;
            } else {
                if (pos + 2 > payload_len) return -1;
                run_len = (((int32_t)payload[pos] << 8) | (int32_t)payload[pos + 1]) + 2;
            }
            return (target >= idx12 && target < idx12 + run_len) ? 1 : 0;
        }
        if (pos + 2 > payload_len) return -1;
        const int32_t lens = (int32_t)payload[pos++];
        const int32_t run_len0 = (lens >> 4) + 1;
        const int32_t run_len1 = (lens & 0x0F) + 1;
        int32_t adj_gap = (int32_t)payload[pos++];
        if (adj_gap >= 240) {
            if (pos >= payload_len) return -1;
            adj_gap = ((adj_gap & 0x0F) << 8) | (int32_t)payload[pos++];
        }
        const int32_t end0 = idx12 + run_len0;
        if (target >= idx12 && target < end0) {
            return 1;
        }
        const int32_t start1 = end0 + 1 + adj_gap;
        return (target >= start1 && target < start1 + run_len1) ? 1 : 0;
    }

    if (tag == 3) { /* TAG_BITMAP */
        const int32_t w = target >> 6;
        const uint32_t bit = (uint32_t)(target & 63);
        if (count_or_idx == 512 || (count_or_idx & 0x1000) != 0) {
            const int32_t byte_len = (count_or_idx == 512) ? 512 : (count_or_idx & 0x0FFF);
            const int32_t word_count = byte_len >> 3;
            if (pos + word_count * 8 > payload_len) return -1;
            if (w < 0 || w >= word_count) return 0;
            const uint64_t bits64 = gl_read_u64_be(payload + pos + (w << 3));
            return ((bits64 >> bit) & 1ULL) != 0ULL ? 1 : 0;
        }
        if (pos + 8 > payload_len) return -1;
        const uint64_t word_mask64 = gl_read_u64_be(payload + pos);
        pos += 8;
        if (w < 0 || w >= 64) return 0;
        if (((word_mask64 >> (uint32_t)w) & 1ULL) == 0ULL) return 0;
        const uint64_t lower = (w == 0) ? 0ULL : ((1ULL << (uint32_t)w) - 1ULL);
        const int32_t rank = gl_popcount64(word_mask64 & lower);
        if (pos + (rank + 1) * 8 > payload_len) return -1;
        const uint64_t bits64 = gl_read_u64_be(payload + pos + (rank << 3));
        return ((bits64 >> bit) & 1ULL) != 0ULL ? 1 : 0;
    }

    if (tag == 2) { /* TAG_DELTA_ARRAY */
        int32_t cursor = 0;
        for (int32_t r = 0; r < count_or_idx; r++) {
            if (pos >= payload_len) return -1;
            int32_t adj_gap = (int32_t)payload[pos++];
            if (adj_gap >= 240) {
                if (pos >= payload_len) return -1;
                adj_gap = ((adj_gap & 0x0F) << 8) | (int32_t)payload[pos++];
            }
            cursor += (r == 0) ? adj_gap : (adj_gap + 1);
            if (cursor == target) return 1;
            if (cursor > target) return 0;
            cursor++;
        }
        return 0;
    }

    /* tag == 1: TAG_DELTA_RUN */
    const int32_t sub_mode = (count_or_idx >> 12) & 3;
    const int32_t run_count = count_or_idx & 0x0FFF;
    const int32_t l_bits = 4 - sub_mode;
    const int32_t g_max = (1 << (4 + sub_mode)) - 1;
    const int32_t l_max = (1 << l_bits) - 1;
    int32_t cursor = 0;
    for (int32_t r = 0; r < run_count; r++) {
        if (pos >= payload_len) return -1;
        const int32_t tok = (int32_t)payload[pos++];
        int32_t adj_gap = (tok >> l_bits) & g_max;
        int32_t len_m1 = tok & l_max;
        if (adj_gap == g_max) {
            if (pos >= payload_len) return -1;
            const int32_t b0 = (int32_t)payload[pos++];
            if (b0 < 240) {
                adj_gap += b0;
            } else {
                if (pos >= payload_len) return -1;
                adj_gap += ((b0 & 0x0F) << 8) | (int32_t)payload[pos++];
            }
        }
        if (len_m1 == l_max) {
            int32_t extra = 0;
            int32_t shift = 0;
            for (;;) {
                if (pos >= payload_len || shift >= 28) return -1;
                const uint8_t b = payload[pos++];
                extra |= ((int32_t)(b & 0x7Fu)) << shift;
                if ((b & 0x80u) == 0u) break;
                shift += 7;
            }
            len_m1 += extra;
        }
        cursor += (r == 0) ? adj_gap : (adj_gap + 1);
        if (target < cursor) return 0;
        const int32_t run_end = cursor + len_m1 + 1;
        if (target < run_end) return 1;
        cursor = run_end;
    }
    return 0;
}

static inline uint64_t gl_load_u64_acquire(const uint64_t* ptr) {
#if defined(_WIN32)
#if defined(_MSC_VER)
    const uint64_t val = *(const volatile uint64_t*)ptr;
    _ReadBarrier();
    return val;
#else
    return __atomic_load_n(ptr, __ATOMIC_ACQUIRE);
#endif
#else
    return atomic_load_explicit((const _Atomic uint64_t*)(const void*)ptr, memory_order_acquire);
#endif
}

static inline int32_t gl_lookup_live_dirty_flags64(const GlLiveSectionDesc* d, const int32_t v) {
    const uint16_t cap = d->dirty_slot_cap;
    if (cap == 0u || d->dirty_entries == NULL) {
        return -1;
    }
    const uint64_t target_key = (uint64_t)(uint32_t)v + 1ULL;
    if (d->dirty_is_linear != 0u) {
        for (uint16_t i = 0u; i < cap; i++) {
            const uint64_t e = gl_load_u64_acquire(&d->dirty_entries[i]);
            if ((e >> GL_DIRTY64_POS_SHIFT) == target_key) {
                return (int32_t)((e >> GL_DIRTY64_FLAGS_SHIFT) & 0x0Fu);
            }
        }
        return -1;
    }
    if ((cap & (uint16_t)(cap - 1u)) != 0u || cap > 4096u) {
        return -2;
    }
    const uint32_t mask = (uint32_t)cap - 1u;
    uint32_t slot = (((uint32_t)v * 0x9E3779B9u) >> 20u) & mask;
    for (uint16_t probes = 0u; probes < cap; probes++) {
        const uint64_t e = gl_load_u64_acquire(&d->dirty_entries[slot]);
        const uint64_t key = e >> GL_DIRTY64_POS_SHIFT;
        if (key == 0ULL) {
            return -1;
        }
        if (key == target_key) {
            return (int32_t)((e >> GL_DIRTY64_FLAGS_SHIFT) & 0x0Fu);
        }
        slot = (slot + 1u) & mask;
    }
    return -1;
}

static inline int32_t gl_sample_live_delta_roaring_voxel_flags(const GlLiveSectionDesc* d, const int32_t v) {
    const int32_t dirty_hit = gl_lookup_live_dirty_flags64(d, v);
    if (dirty_hit != -1) {
        return dirty_hit;
    }
    if (d->palette_flags == NULL) {
        return -2;
    }
    const GlDeltaRoaringAuxHeader* aux = (const GlDeltaRoaringAuxHeader*)(const void*)d->palette_flags;
    const int32_t maj_flags = (int32_t)(aux->palette_flags[0] & 0x0Fu);
    if (aux->diff_container_count == 0u) {
        return maj_flags;
    }
    if (d->payload_ptr == NULL || aux->curve_id > 3u || aux->diff_container_count > 255u) {
        return -2;
    }
    const int32_t active_idx = gl_map_yzx_to_active_curve_idx(
        v, aux->curve_id, aux->octree_mask64, aux->active_slab_mask4
    );
    if (active_idx < 0) {
        return maj_flags;
    }
    const uint32_t* diff_entries = (const uint32_t*)(const void*)(d->palette_flags + sizeof(GlDeltaRoaringAuxHeader));
    const int32_t payload_len = (int32_t)aux->payload_len;
    if (payload_len < 0) {
        return -2;
    }
    for (uint16_t i = 0u; i < aux->diff_container_count; i++) {
        const uint32_t de = diff_entries[i];
        const int32_t off = (int32_t)(de & 0x7FFFu);
        const int32_t hit = gl_delta_roaring_container_contains(d->payload_ptr, payload_len, off, active_idx);
        if (hit > 0) {
            return (int32_t)((de >> 24u) & 0x0Fu);
        }
        if (hit < 0) {
            return -2;
        }
    }
    return maj_flags;
}

static inline int32_t gl_sample_live_flat_voxel_flags(const GlLiveSectionDesc* d, const int32_t v) {
    const int32_t dirty_hit = gl_lookup_live_dirty_flags64(d, v);
    if (dirty_hit != -1) {
        return dirty_hit;
    }
    if (d->payload_ptr == NULL || d->palette_flags == NULL) {
        return -2;
    }
    uint32_t ord;
    switch (d->flat_bits) {
        case 1u:
            ord = (uint32_t)((d->payload_ptr[v >> 3] >> (v & 7)) & 1u);
            break;
        case 2u:
            ord = (uint32_t)((d->payload_ptr[v >> 2] >> ((v & 3) << 1)) & 3u);
            break;
        case 4u:
            ord = (uint32_t)((d->payload_ptr[v >> 1] >> ((v & 1) << 2)) & 0x0Fu);
            break;
        case 8u:
            ord = (uint32_t)d->payload_ptr[v];
            break;
        default:
            return -2;
    }
    if (ord >= (uint32_t)d->pal_len) {
        return -2;
    }
    return (int32_t)(d->palette_flags[ord] & 0x0Fu);
}

static inline int32_t gl_sample_voxel_flags(const GlVoxelGridView* grid, const int32_t idx, const int32_t v) {
    if (grid->live_descs != NULL) {
        const GlLiveSectionDesc* d = &grid->live_descs[idx];
        const uint8_t mode = d->mode;
        if (mode == GL_TILE_MODE_UNIFORM) {
            return (int32_t)(d->summary_mask & 0x0Fu);
        }
        if (mode == GL_TILE_MODE_LIVE_FLAT_BITPACK) {
            return gl_sample_live_flat_voxel_flags(d, v);
        }
        if (mode == GL_TILE_MODE_LIVE_DELTA_ROARING) {
            return gl_sample_live_delta_roaring_voxel_flags(d, v);
        }
        if (mode == GL_TILE_MODE_EMPTY) {
            return -2;
        }
    }
    if (grid->tile_ptrs == NULL || grid->tile_summary_masks == NULL) {
        return -2;
    }
    const uint8_t* tile = grid->tile_ptrs[idx];
    if (tile == NULL) {
        return -2;
    }
    if ((grid->tile_summary_masks[idx] & GL_TILE_SUMMARY_ALL_AIR) != 0u) {
        return 0;
    }
    const uint8_t b = tile[v >> 1];
    return (v & 1) == 0 ? (int32_t)(b & 0x0Fu) : (int32_t)(b >> 4);
}

static inline uint32_t gl_k5_eval_entity_voxel_flags(
    const GlVoxelGridView* grid,
    const GlEntityIn32 ei
) {
    if (grid == NULL || (grid->live_descs == NULL && (grid->tile_ptrs == NULL || grid->tile_summary_masks == NULL))
        || grid->dim_x <= 0 || grid->dim_y <= 0 || grid->dim_z <= 0) {
        return 0u;
    }
    const int32_t x0 = gl_floor_i32_inline(ei.pos_x - ei.half_w - 0.1f);
    const int32_t y0 = gl_floor_i32_inline(ei.pos_y - ei.half_y - 0.1f);
    const int32_t z0 = gl_floor_i32_inline(ei.pos_z - ei.half_z - 0.1f);
    const int32_t x1 = gl_floor_i32_inline(ei.pos_x + ei.half_w + 0.1f);
    const int32_t y1 = gl_floor_i32_inline(ei.pos_y + ei.half_y + 0.1f);
    const int32_t z1 = gl_floor_i32_inline(ei.pos_z + ei.half_z + 0.1f);

    const int32_t sx0 = (x0 >> 4) - grid->origin_sec_x;
    const int32_t sy0 = (y0 >> 4) - grid->origin_sec_y;
    const int32_t sz0 = (z0 >> 4) - grid->origin_sec_z;
    const int32_t sx1 = (x1 >> 4) - grid->origin_sec_x;
    const int32_t sy1 = (y1 >> 4) - grid->origin_sec_y;
    const int32_t sz1 = (z1 >> 4) - grid->origin_sec_z;

    if (sx0 < 0 || sy0 < 0 || sz0 < 0
        || sx1 >= grid->dim_x || sy1 >= grid->dim_y || sz1 >= grid->dim_z) {
        return 0u; /* fail-closed when out of local section grid bounds */
    }

    uint32_t union_nibble = 0u;
    const int32_t stride_y = grid->dim_x * grid->dim_z;
    for (int32_t sy = sy0; sy <= sy1; sy++) {
        const int32_t sec_y_world = (sy + grid->origin_sec_y) << 4;
        const int32_t ly0 = (y0 > sec_y_world ? y0 : sec_y_world) & 15;
        const int32_t ly1 = (y1 < (sec_y_world + 15) ? y1 : (sec_y_world + 15)) & 15;
        for (int32_t sz = sz0; sz <= sz1; sz++) {
            const int32_t sec_z_world = (sz + grid->origin_sec_z) << 4;
            const int32_t lz0 = (z0 > sec_z_world ? z0 : sec_z_world) & 15;
            const int32_t lz1 = (z1 < (sec_z_world + 15) ? z1 : (sec_z_world + 15)) & 15;
            for (int32_t sx = sx0; sx <= sx1; sx++) {
                const int32_t idx = sy * stride_y + sz * grid->dim_x + sx;
                if (grid->live_descs != NULL) {
                    const GlLiveSectionDesc* d = &grid->live_descs[idx];
                    if (d->mode == GL_TILE_MODE_UNIFORM) {
                        union_nibble |= (uint32_t)(d->summary_mask & 0x0Fu);
                        continue;
                    }
                    if (d->mode == GL_TILE_MODE_EMPTY) {
                        return 0u;
                    }
                    if (d->mode == GL_TILE_MODE_LIVE_FLAT_BITPACK || d->mode == GL_TILE_MODE_LIVE_DELTA_ROARING) {
                        if (d->dirty_slot_cap == 0u && (d->summary_mask & GL_TILE_SUMMARY_ALL_AIR) != 0u) {
                            continue;
                        }
                        const int32_t sec_x_world = (sx + grid->origin_sec_x) << 4;
                        const int32_t lx0 = (x0 > sec_x_world ? x0 : sec_x_world) & 15;
                        const int32_t lx1 = (x1 < (sec_x_world + 15) ? x1 : (sec_x_world + 15)) & 15;
                        for (int32_t ly = ly0; ly <= ly1; ly++) {
                            const int32_t y_off = ly << 8;
                            for (int32_t lz = lz0; lz <= lz1; lz++) {
                                const int32_t yz_off = y_off | (lz << 4);
                                for (int32_t lx = lx0; lx <= lx1; lx++) {
                                    const int32_t nib = (d->mode == GL_TILE_MODE_LIVE_FLAT_BITPACK)
                                        ? gl_sample_live_flat_voxel_flags(d, yz_off | lx)
                                        : gl_sample_live_delta_roaring_voxel_flags(d, yz_off | lx);
                                    if (nib < 0) {
                                        return 0u;
                                    }
                                    union_nibble |= (uint32_t)nib;
                                }
                            }
                        }
                        continue;
                    }
                }
                if (grid->tile_ptrs == NULL || grid->tile_summary_masks == NULL) {
                    return 0u;
                }
                const uint8_t summary = grid->tile_summary_masks[idx];
                const uint8_t* tile = grid->tile_ptrs[idx];
                if (tile == NULL) {
                    return 0u; /* fail-closed on missing/evicted section tile */
                }
                if ((summary & GL_TILE_SUMMARY_ALL_AIR) != 0u) {
                    continue;
                }
                const int32_t sec_x_world = (sx + grid->origin_sec_x) << 4;
                const int32_t lx0 = (x0 > sec_x_world ? x0 : sec_x_world) & 15;
                const int32_t lx1 = (x1 < (sec_x_world + 15) ? x1 : (sec_x_world + 15)) & 15;
                for (int32_t ly = ly0; ly <= ly1; ly++) {
                    const int32_t y_off = ly << 8;
                    for (int32_t lz = lz0; lz <= lz1; lz++) {
                        const int32_t yz_off = y_off | (lz << 4);
                        for (int32_t lx = lx0; lx <= lx1; lx++) {
                            const int32_t v = yz_off | lx;
                            const uint8_t b = tile[v >> 1];
                            const uint32_t nib = (v & 1) == 0 ? (uint32_t)(b & 0x0Fu) : (uint32_t)(b >> 4);
                            union_nibble |= nib;
                        }
                    }
                }
            }
        }
    }

    uint32_t out_flags = 0u;
    if ((union_nibble & GL_VOXEL_FLUID) == 0u) {
        out_flags |= GL_K5_OUT_FLUID_FREE;
    }
    if ((union_nibble & (GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL | GL_VOXEL_HAZARD_SPECIAL)) == 0u) {
        out_flags |= GL_K5_OUT_COLLISION_FREE;
    }
    if ((union_nibble & GL_VOXEL_HAZARD_SPECIAL) == 0u) {
        out_flags |= GL_K5_OUT_SPECIAL_FREE;
    }
    return out_flags;
}

GL_EXPORT int32_t gl_entity_slab_eval_k1k2k3_range(
    const uint8_t* in_buf,
    uint8_t* out_buf,
    int32_t cap,
    int32_t n_entities,
    int32_t start_idx,
    int32_t end_idx,
    int32_t n_players,
    int32_t n_archetypes,
    int32_t mode_flags,
    const int32_t* ext_cell_head,
    const int32_t* ext_cell_next,
    uint32_t ext_bucket_mask,
    const GlVoxelGridView* opt_voxel_grid
) {
    if (in_buf == NULL || out_buf == NULL) {
        return GL_ERR_NULL;
    }
    if (cap <= 0 || cap > 65536 || (cap & 63) != 0 || n_entities < 0 || n_entities > cap
        || start_idx < 0 || end_idx < start_idx || end_idx > n_entities
        || n_players < 0 || n_players > GL_ENTITY_SLAB_MAX_PLAYERS
        || n_archetypes < 0 || n_archetypes > GL_ENTITY_SLAB_MAX_ARCHETYPES) {
        return GL_ERR_INVALID_ARG;
    }

    const GlEntityIn32* in_ent = (const GlEntityIn32*)in_buf;
    const size_t off_pl = (((size_t)n_entities * sizeof(GlEntityIn32)) + 63u) & ~63u;
    const GlPlayerIn16* pl = (const GlPlayerIn16*)(in_buf + off_pl);

    const int do_k1 = (mode_flags & GL_ENTITY_MODE_K1) != 0;
    const int do_k2 = (mode_flags & GL_ENTITY_MODE_K2) != 0;
    const int do_k3 = (mode_flags & GL_ENTITY_MODE_K3) != 0;
    const int do_k5 = (mode_flags & GL_ENTITY_MODE_K5_VOXEL) != 0 && opt_voxel_grid != NULL;
    const int filter_k3_mobs = (mode_flags & GL_ENTITY_MODE_K3_FILTER_MOBS) != 0;
    const int region_has_oversized = (mode_flags & GL_ENTITY_MODE_REGION_HAS_OVERSIZED) != 0;
    int32_t max_collisions = (mode_flags >> 16) & 0xFF;
    if (max_collisions <= 0) {
        max_collisions = 8;
    }

    const uint64_t* mem_p0 = NULL;
    const uint64_t* mem_p1 = NULL;
    const uint64_t* beh_cand = NULL;
    const uint64_t* req_p0 = NULL;
    const uint64_t* req_p1 = NULL;
    const uint64_t* req_a0 = NULL;
    const uint64_t* req_a1 = NULL;
    if (do_k1 && n_archetypes > 0) {
        const size_t off_k1 = (off_pl + (size_t)GL_ENTITY_SLAB_MAX_PLAYERS * sizeof(GlPlayerIn16) + 63u) & ~63u;
        const size_t off_m0 = off_k1;
        const size_t off_m1 = off_m0 + (size_t)n_entities * 8u;
        const size_t off_bc = off_m1 + (size_t)n_entities * 8u;
        const size_t off_rp0 = (off_bc + (size_t)n_entities * 8u + 63u) & ~63u;
        const size_t rules_bytes = (size_t)n_archetypes * (size_t)GL_ENTITY_SLAB_MAX_BEHAVIORS * 8u;
        mem_p0 = (const uint64_t*)(in_buf + off_m0);
        mem_p1 = (const uint64_t*)(in_buf + off_m1);
        beh_cand = (const uint64_t*)(in_buf + off_bc);
        req_p0 = (const uint64_t*)(in_buf + off_rp0);
        req_p1 = (const uint64_t*)(in_buf + off_rp0 + rules_bytes);
        req_a0 = (const uint64_t*)(in_buf + off_rp0 + rules_bytes * 2u);
        req_a1 = (const uint64_t*)(in_buf + off_rp0 + rules_bytes * 3u);
    }

    GlEntityOut32* out_ent = (GlEntityOut32*)out_buf;

    const int32_t* cell_head = NULL;
    const int32_t* cell_next = NULL;
    uint32_t bucket_mask = (uint32_t)(GL_ENTITY_SLAB_CELL_BUCKETS - 1);
    if (do_k2 && !region_has_oversized && n_entities > 0) {
        if (ext_cell_head != NULL && ext_cell_next != NULL && ext_bucket_mask > 0u) {
            cell_head = ext_cell_head;
            cell_next = ext_cell_next;
            bucket_mask = ext_bucket_mask;
        } else {
            int32_t built_mask = 0;
            const int32_t brc = gl_entity_slab_build_cells(
                in_buf, cap, n_entities, mode_flags, g_entity_cell_head, g_entity_cell_next, &built_mask
            );
            if (brc != GL_OK) {
                return brc;
            }
            cell_head = g_entity_cell_head;
            cell_next = g_entity_cell_next;
            bucket_mask = (uint32_t)built_mask;
        }
    }

    for (int32_t i = start_idx; i < end_idx; i++) {
        const GlEntityIn32 ei = in_ent[i];
        const uint32_t f = ei.flags;
        GlEntityOut32 o;
        o.push_dx = 0.0f;
        o.push_dz = 0.0f;
        o.cram_count = -1;
        o.np_idx = -1;
        o.np_d2 = 3.402823466e+38f;
        o.pad = do_k5 ? gl_k5_eval_entity_voxel_flags(opt_voxel_grid, ei) : 0u;
        o.beh_mask = 0ULL;

        /* K1: Exact Brain 128-bit precondition gate */
        if (do_k1 && n_archetypes > 0 && (f & GL_ENTITY_FLAG_HAS_BRAIN) != 0u) {
            const uint32_t arch = (f >> 8u) & 63u;
            uint64_t cand = beh_cand[i];
            if (arch < (uint32_t)n_archetypes && cand != 0ULL) {
                const uint64_t p0 = mem_p0[i];
                const uint64_t p1 = mem_p1[i];
                const size_t base = (size_t)arch * (size_t)GL_ENTITY_SLAB_MAX_BEHAVIORS;
                uint64_t active = 0ULL;
                while (cand != 0ULL) {
                    const int32_t b = gl_ctz64(cand);
                    cand &= (cand - 1ULL);
                    const size_t idx = base + (size_t)b;
                    const uint64_t rp0 = req_p0[idx];
                    const uint64_t rp1 = req_p1[idx];
                    const uint64_t ra0 = req_a0[idx];
                    const uint64_t ra1 = req_a1[idx];
                    if (((p0 & rp0) == rp0) && ((p1 & rp1) == rp1)
                        && ((p0 & ra0) == 0ULL) && ((p1 & ra1) == 0ULL)) {
                        active |= (1ULL << (uint32_t)b);
                    }
                }
                o.beh_mask = active;
            }
        }

        /* K2: Exact vanilla 3D AABB push repulsion + cramming count */
        if (do_k2 && (f & GL_ENTITY_FLAG_SIMPLE_PUSHABLE) != 0u) {
            if (!region_has_oversized && (f & GL_ENTITY_FLAG_OVERSIZED) == 0u && cell_next != NULL) {
                int32_t cram = 0;
                int32_t pushed = 0;
                float pdx = 0.0f;
                float pdz = 0.0f;
                int fallback = 0;
                const int32_t cx = gl_floor_i32_inline(ei.pos_x * 0.25f);
                const int32_t cz = gl_floor_i32_inline(ei.pos_z * 0.25f);
                uint32_t seen_buckets[9];
                int32_t seen_count = 0;
                for (int32_t dz = -1; dz <= 1 && !fallback; dz++) {
                    const uint32_t hz = (uint32_t)(cz + dz) * 19349663u;
                    for (int32_t dx = -1; dx <= 1 && !fallback; dx++) {
                        const uint32_t h = (((uint32_t)(cx + dx) * 73856093u) ^ hz) & bucket_mask;
                        int32_t j = cell_head[h];
                        if (j < 0 || (j == i && cell_next[j] < 0)) {
                            continue;
                        }
                        int dup = 0;
                        for (int32_t s = 0; s < seen_count; s++) {
                            if (seen_buckets[s] == h) {
                                dup = 1;
                                break;
                            }
                        }
                        if (dup) {
                            continue;
                        }
                        seen_buckets[seen_count++] = h;
                        int32_t guard = 0;
                        while (j >= 0 && guard < 256) {
                            if (j != i) {
                                const GlEntityIn32 ej = in_ent[j];
                                if ((ej.flags & GL_ENTITY_FLAG_PUSHABLE) != 0u) {
                                    if (gl_fabsf_inline(ei.pos_x - ej.pos_x) < (ei.half_w + ej.half_w)
                                        && gl_fabsf_inline(ei.pos_z - ej.pos_z) < (ei.half_z + ej.half_z)
                                        && gl_fabsf_inline(ei.pos_y - ej.pos_y) < (ei.half_y + ej.half_y)) {
                                        if ((ej.flags & GL_ENTITY_FLAG_SIMPLE_PUSHABLE) == 0u) {
                                            fallback = 1;
                                            break;
                                        }
                                        cram++;
                                        if (pushed < max_collisions) {
                                            float xa = ei.pos_x - ej.pos_x;
                                            float za = ei.pos_z - ej.pos_z;
                                            const float ax = gl_fabsf_inline(xa);
                                            const float az = gl_fabsf_inline(za);
                                            float dd = ax > az ? ax : az;
                                            if (dd >= 0.01f) {
                                                dd = sqrtf(dd);
                                                xa /= dd;
                                                za /= dd;
                                                float pw = 1.0f / dd;
                                                if (pw > 1.0f) {
                                                    pw = 1.0f;
                                                }
                                                xa *= pw * 0.10f;
                                                za *= pw * 0.10f;
                                                pdx += xa;
                                                pdz += za;
                                            }
                                            pushed++;
                                        }
                                    }
                                }
                            }
                            j = cell_next[j];
                            guard++;
                        }
                        if (j >= 0) {
                            fallback = 1;
                        }
                    }
                }
                if (!fallback) {
                    o.push_dx = pdx;
                    o.push_dz = pdz;
                    o.cram_count = cram;
                }
            }
        }

        /* K3: Exact N x P nearest-player 3D squared distance (4-way unrolled, Mob-filtered) */
        if (do_k3 && (!filter_k3_mobs || (f & GL_ENTITY_FLAG_DESPAWN_ELIGIBLE) != 0u)) {
            int32_t best_p = -1;
            float best_d2 = 3.402823466e+38f;
            const float ex = ei.pos_x;
            const float ey = ei.pos_y;
            const float ez = ei.pos_z;
            int32_t p = 0;
            for (; p + 3 < n_players; p += 4) {
                const float dx0 = ex - pl[p].x;
                const float dy0 = ey - pl[p].y;
                const float dz0 = ez - pl[p].z;
                const float dx1 = ex - pl[p + 1].x;
                const float dy1 = ey - pl[p + 1].y;
                const float dz1 = ez - pl[p + 1].z;
                const float dx2 = ex - pl[p + 2].x;
                const float dy2 = ey - pl[p + 2].y;
                const float dz2 = ez - pl[p + 2].z;
                const float dx3 = ex - pl[p + 3].x;
                const float dy3 = ey - pl[p + 3].y;
                const float dz3 = ez - pl[p + 3].z;
                const float d0 = dx0 * dx0 + dy0 * dy0 + dz0 * dz0;
                const float d1 = dx1 * dx1 + dy1 * dy1 + dz1 * dz1;
                const float d2 = dx2 * dx2 + dy2 * dy2 + dz2 * dz2;
                const float d3 = dx3 * dx3 + dy3 * dy3 + dz3 * dz3;
                if (d0 < best_d2) { best_d2 = d0; best_p = p; }
                if (d1 < best_d2) { best_d2 = d1; best_p = p + 1; }
                if (d2 < best_d2) { best_d2 = d2; best_p = p + 2; }
                if (d3 < best_d2) { best_d2 = d3; best_p = p + 3; }
            }
            for (; p < n_players; p++) {
                const float dx = ex - pl[p].x;
                const float dy = ey - pl[p].y;
                const float dz = ez - pl[p].z;
                const float d2 = dx * dx + dy * dy + dz * dz;
                if (d2 < best_d2) {
                    best_d2 = d2;
                    best_p = p;
                }
            }
            o.np_idx = best_p;
            o.np_d2 = best_d2;
        }

        out_ent[i] = o;
    }

    return GL_OK;
}

GL_EXPORT int32_t gl_entity_slab_eval_k1k2k3(
    const uint8_t* in_buf,
    uint8_t* out_buf,
    int32_t cap,
    int32_t n_entities,
    int32_t n_players,
    int32_t n_archetypes,
    int32_t mode_flags
) {
    return gl_entity_slab_eval_k1k2k3_range(
        in_buf, out_buf, cap, n_entities, 0, n_entities,
        n_players, n_archetypes, mode_flags,
        NULL, NULL, 0u, NULL
    );
}

GL_EXPORT int32_t gl_entity_k4_mlp_eval_batch(
    const int8_t* x_in,
    const int8_t* w1,
    const int32_t* b1,
    const int8_t* w2,
    const int32_t* b2,
    const int8_t* w3,
    const int32_t* b3,
    int32_t* out_logits,
    int32_t* out_packed,
    int32_t n,
    int32_t d_in,
    int32_t h1,
    int32_t h2,
    int32_t d_out,
    int32_t m1,
    int32_t sh1,
    int32_t m2,
    int32_t sh2
) {
#if defined(__x86_64__) || defined(_M_X64)
    {
        const int32_t active_isa = gl_get_active_isa();
        if (active_isa >= GL_ISA_AVX512) {
            return gl_entity_k4_mlp_eval_batch_avx512(
                x_in, w1, b1, w2, b2, w3, b3, out_logits, out_packed,
                n, d_in, h1, h2, d_out, m1, sh1, m2, sh2,
                active_isa >= GL_ISA_AVX512_VNNI ? 1 : 0
            );
        }
        if (active_isa >= GL_ISA_AVX2) {
            return gl_entity_k4_mlp_eval_batch_avx2(
                x_in, w1, b1, w2, b2, w3, b3, out_logits, out_packed,
                n, d_in, h1, h2, d_out, m1, sh1, m2, sh2
            );
        }
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    {
        const int32_t active_isa = gl_get_active_isa();
        if (active_isa >= GL_ISA_NEON) {
            return gl_entity_k4_mlp_eval_batch_neon(
                x_in, w1, b1, w2, b2, w3, b3, out_logits, out_packed,
                n, d_in, h1, h2, d_out, m1, sh1, m2, sh2,
                active_isa >= GL_ISA_NEON_DOTPROD ? 1 : 0
            );
        }
    }
#endif
    if (n == 0) {
        return GL_OK;
    }
    if (x_in == NULL || w1 == NULL || b1 == NULL || w2 == NULL || b2 == NULL || w3 == NULL || b3 == NULL) {
        return GL_ERR_NULL;
    }
    if (out_logits == NULL && out_packed == NULL) {
        return GL_ERR_NULL;
    }
    if (n < 0 || d_in <= 0 || d_in > 128 || h1 <= 0 || h1 > 128 || h2 <= 0 || h2 > 128
        || d_out < 11 || d_out > 64 || sh1 < 0 || sh1 > 31 || sh2 < 0 || sh2 > 31 || m1 < 0 || m2 < 0) {
        return GL_ERR_INVALID_ARG;
    }

    int32_t a1[128];
    int32_t a2[128];
    int32_t logits[64];

    for (int32_t i = 0; i < n; i++) {
        const int8_t* xi = x_in + (size_t)i * (size_t)d_in;
        for (int32_t o = 0; o < h1; o++) {
            int32_t acc = b1[o];
            const int8_t* wo = w1 + (size_t)o * (size_t)d_in;
            for (int32_t k = 0; k < d_in; k++) {
                acc += (int32_t)xi[k] * (int32_t)wo[k];
            }
            if (acc < 0) {
                acc = 0;
            }
            const int64_t sc = ((int64_t)acc * (int64_t)m1) >> (uint32_t)sh1;
            a1[o] = sc > 127 ? 127 : (int32_t)sc;
        }
        for (int32_t o = 0; o < h2; o++) {
            int32_t acc = b2[o];
            const int8_t* wo = w2 + (size_t)o * (size_t)h1;
            for (int32_t k = 0; k < h1; k++) {
                acc += a1[k] * (int32_t)wo[k];
            }
            if (acc < 0) {
                acc = 0;
            }
            const int64_t sc = ((int64_t)acc * (int64_t)m2) >> (uint32_t)sh2;
            a2[o] = sc > 127 ? 127 : (int32_t)sc;
        }
        int32_t* dst = (out_logits != NULL) ? (out_logits + (size_t)i * (size_t)d_out) : logits;
        for (int32_t o = 0; o < d_out; o++) {
            int32_t acc = b3[o];
            const int8_t* wo = w3 + (size_t)o * (size_t)h2;
            for (int32_t k = 0; k < h2; k++) {
                acc += a2[k] * (int32_t)wo[k];
            }
            dst[o] = acc;
        }
        if (out_packed != NULL) {
            int32_t best_a = 0;
            int32_t second_a = 4;
            int32_t best_v = dst[0];
            int32_t second_v = INT32_MIN;
            for (int32_t a = 1; a < 9; a++) {
                const int32_t v = dst[a];
                if (v > best_v) {
                    second_v = best_v;
                    second_a = best_a;
                    best_v = v;
                    best_a = a;
                } else if (v > second_v) {
                    second_v = v;
                    second_a = a;
                }
            }
            const int32_t jump_bit = dst[9] > 0 ? 1 : 0;
            const int32_t reach_bit = dst[10] > 0 ? 1 : 0;
            out_packed[i] = (best_a & 0xF) | (jump_bit << 4) | (reach_bit << 5) | ((second_a & 0xF) << 8);
        }
    }
    return GL_OK;
}

typedef struct {
    double cur_x;
    double cur_y;
    double cur_z;
    double base_x;
    double base_y;
    double base_z;
    float y_rot;
    float x_rot;
    float y_head_rot;
    int8_t last_y_rot;
    int8_t last_x_rot;
    int8_t last_y_head_rot;
    uint8_t pad;
} GlTrackerEntity64;

_Static_assert(sizeof(GlTrackerEntity64) == 64, "GlTrackerEntity64 must be 64 bytes");

static inline int8_t gl_pack_degrees(float angle) {
    const float scaled = (angle * 256.0f) / 360.0f;
    const int32_t i = (int32_t)scaled;
    const int32_t fl = (scaled < (float)i) ? (i - 1) : i;
    return (int8_t)(fl & 0xFF);
}

GL_EXPORT int32_t gl_entity_tracker_eval_batch(
    const uint8_t* in_records64,
    uint8_t* out_flags,
    int32_t count
) {
#if defined(__x86_64__) || defined(_M_X64)
    if (gl_get_active_isa() >= GL_ISA_AVX512) {
        return gl_entity_tracker_eval_batch_avx512(in_records64, out_flags, count);
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (gl_get_active_isa() >= GL_ISA_NEON) {
        return gl_entity_tracker_eval_batch_neon(in_records64, out_flags, count);
    }
#endif
    if (count == 0) {
        return GL_OK;
    }
    if (in_records64 == NULL || out_flags == NULL) {
        return GL_ERR_NULL;
    }
    if (count < 0) {
        return GL_ERR_INVALID_ARG;
    }
    const GlTrackerEntity64* recs = (const GlTrackerEntity64*)in_records64;
    for (int32_t i = 0; i < count; i++) {
        const GlTrackerEntity64 r = recs[i];
        const double dx = r.cur_x - r.base_x;
        const double dy = r.cur_y - r.base_y;
        const double dz = r.cur_z - r.base_z;
        uint8_t flags = 0u;
        if (dx * dx + dy * dy + dz * dz >= 7.62939453125E-6) {
            flags |= 1u;
        }
        const int32_t yr = (int32_t)gl_pack_degrees(r.y_rot);
        const int32_t xr = (int32_t)gl_pack_degrees(r.x_rot);
        int32_t dyr = yr - (int32_t)r.last_y_rot;
        if (dyr < 0) dyr = -dyr;
        int32_t dxr = xr - (int32_t)r.last_x_rot;
        if (dxr < 0) dxr = -dxr;
        if (dyr >= 1 || dxr >= 1) {
            flags |= 2u;
        }
        const int32_t hr = (int32_t)gl_pack_degrees(r.y_head_rot);
        int32_t dhr = hr - (int32_t)r.last_y_head_rot;
        if (dhr < 0) dhr = -dhr;
        if (dhr >= 1) {
            flags |= 4u;
        }
        out_flags[i] = flags;
    }
    return GL_OK;
}

/* ============================================================================
 * Persistent Off-Heap C11 Voxel Arena: Whole WalkNodeEvaluator A* (goldleaf-ADR-039 Pillar 4)
 * ============================================================================ */
#define GL_ASTAR_ARENA_NODES 2048
#define GL_ASTAR_HASH_CAP    4096
#define GL_ASTAR_HASH_MASK   (GL_ASTAR_HASH_CAP - 1)

typedef struct {
    int32_t x, y, z;
    int32_t parent;
    int32_t heap_idx;
    float g;
    float f;
    uint8_t closed;
} GlAStarNode;

typedef struct {
    uint64_t key;
    int32_t node_idx;
    uint32_t gen;
} GlAStarHashEntry;

#if defined(_MSC_VER)
static __declspec(thread) GlAStarNode g_astar_nodes[GL_ASTAR_ARENA_NODES];
static __declspec(thread) int32_t g_astar_heap[GL_ASTAR_ARENA_NODES];
static __declspec(thread) GlAStarHashEntry g_astar_hash[GL_ASTAR_HASH_CAP];
static __declspec(thread) uint32_t g_astar_gen = 0u;
#else
static _Thread_local GlAStarNode g_astar_nodes[GL_ASTAR_ARENA_NODES];
static _Thread_local int32_t g_astar_heap[GL_ASTAR_ARENA_NODES];
static _Thread_local GlAStarHashEntry g_astar_hash[GL_ASTAR_HASH_CAP];
static _Thread_local uint32_t g_astar_gen = 0u;
#endif

static inline uint64_t gl_astar_pack_key(const int32_t x, const int32_t y, const int32_t z) {
    return (((uint64_t)(uint32_t)x & 0x3FFFFFFULL) << 38)
         | (((uint64_t)(uint32_t)z & 0x3FFFFFFULL) << 12)
         | ((uint64_t)(uint32_t)(y + 2048) & 0xFFFULL);
}

static inline int32_t gl_astar_voxel_get(const GlVoxelGridView* grid, const int32_t x, const int32_t y, const int32_t z) {
    const int32_t sx = (x >> 4) - grid->origin_sec_x;
    const int32_t sy = (y >> 4) - grid->origin_sec_y;
    const int32_t sz = (z >> 4) - grid->origin_sec_z;
    if (sx < 0 || sy < 0 || sz < 0 || sx >= grid->dim_x || sy >= grid->dim_y || sz >= grid->dim_z) {
        return -1; /* out of local grid bounds */
    }
    const int32_t idx = sy * (grid->dim_x * grid->dim_z) + sz * grid->dim_x + sx;
    const int32_t v = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    return gl_sample_voxel_flags(grid, idx, v);
}

/* Returns: 0 = passable empty air, 1 = blocked solid, 2 = special/fluid/missing fallback, 3 = bounds fallback */
static inline int32_t gl_astar_body_clear(
    const GlVoxelGridView* grid,
    const int32_t x, const int32_t y, const int32_t z,
    const int32_t w_blocks, const int32_t h_blocks
) {
    for (int32_t dy = 0; dy < h_blocks; dy++) {
        for (int32_t dz = 0; dz < w_blocks; dz++) {
            for (int32_t dx = 0; dx < w_blocks; dx++) {
                const int32_t nib = gl_astar_voxel_get(grid, x + dx, y + dy, z + dz);
                if (nib == -1) return 3;
                if (nib == -2) return 2;
                if ((nib & (GL_VOXEL_HAZARD_SPECIAL | GL_VOXEL_FLUID)) != 0) return 2;
                if ((nib & (GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL)) != 0) return 1;
            }
        }
    }
    return 0;
}

/* Returns: 0 = air floor (can drop), 1 = solid walkable floor, 2 = special/fluid/missing fallback, 3 = bounds fallback */
static inline int32_t gl_astar_floor_state(
    const GlVoxelGridView* grid,
    const int32_t x, const int32_t y, const int32_t z,
    const int32_t w_blocks
) {
    int32_t any_solid = 0;
    for (int32_t dz = 0; dz < w_blocks; dz++) {
        for (int32_t dx = 0; dx < w_blocks; dx++) {
            const int32_t nib = gl_astar_voxel_get(grid, x + dx, y - 1, z + dz);
            if (nib == -1) return 3;
            if (nib == -2) return 2;
            if ((nib & (GL_VOXEL_HAZARD_SPECIAL | GL_VOXEL_FLUID)) != 0) return 2;
            if ((nib & GL_VOXEL_SOLID_FULL) != 0) {
                any_solid = 1;
            } else if ((nib & GL_VOXEL_NON_EMPTY_COL) != 0) {
                return 2;
            }
        }
    }
    return any_solid ? 1 : 0;
}

static inline void gl_astar_heap_up(int32_t idx) {
    const int32_t node_id = g_astar_heap[idx];
    const float f = g_astar_nodes[node_id].f;
    while (idx > 0) {
        const int32_t parent_idx = (idx - 1) >> 1;
        const int32_t parent_id = g_astar_heap[parent_idx];
        if (f >= g_astar_nodes[parent_id].f) {
            break;
        }
        g_astar_heap[idx] = parent_id;
        g_astar_nodes[parent_id].heap_idx = idx;
        idx = parent_idx;
    }
    g_astar_heap[idx] = node_id;
    g_astar_nodes[node_id].heap_idx = idx;
}

static inline void gl_astar_heap_down(int32_t idx, const int32_t heap_size) {
    const int32_t node_id = g_astar_heap[idx];
    const float f = g_astar_nodes[node_id].f;
    while (1) {
        const int32_t left = (idx << 1) + 1;
        if (left >= heap_size) {
            break;
        }
        int32_t best = left;
        float best_f = g_astar_nodes[g_astar_heap[left]].f;
        const int32_t right = left + 1;
        if (right < heap_size) {
            const float rf = g_astar_nodes[g_astar_heap[right]].f;
            if (rf < best_f) {
                best = right;
                best_f = rf;
            }
        }
        if (f <= best_f) {
            break;
        }
        const int32_t child_id = g_astar_heap[best];
        g_astar_heap[idx] = child_id;
        g_astar_nodes[child_id].heap_idx = idx;
        idx = best;
    }
    g_astar_heap[idx] = node_id;
    g_astar_nodes[node_id].heap_idx = idx;
}

static inline int32_t gl_astar_get_or_create_node(
    const int32_t x, const int32_t y, const int32_t z,
    int32_t* node_count, const uint32_t gen
) {
    const uint64_t key = gl_astar_pack_key(x, y, z);
    uint32_t slot = (uint32_t)((key ^ (key >> 17) ^ (key >> 33)) * 11400714819323198485ULL >> 52) & GL_ASTAR_HASH_MASK;
    for (int32_t probe = 0; probe < GL_ASTAR_HASH_CAP; probe++) {
        GlAStarHashEntry* e = &g_astar_hash[slot];
        if (e->gen != gen) {
            if (*node_count >= GL_ASTAR_ARENA_NODES) {
                return -1;
            }
            const int32_t nid = (*node_count)++;
            e->key = key;
            e->node_idx = nid;
            e->gen = gen;
            GlAStarNode* n = &g_astar_nodes[nid];
            n->x = x;
            n->y = y;
            n->z = z;
            n->parent = -1;
            n->heap_idx = -1;
            n->g = 1.0e30f;
            n->f = 1.0e30f;
            n->closed = 0u;
            return nid;
        }
        if (e->key == key) {
            return e->node_idx;
        }
        slot = (slot + 1u) & GL_ASTAR_HASH_MASK;
    }
    return -1;
}

static inline float gl_astar_heuristic(const int32_t x, const int32_t y, const int32_t z,
                                       const int32_t gx, const int32_t gy, const int32_t gz) {
    const float dx = (float)(gx - x);
    const float dy = (float)(gy - y);
    const float dz = (float)(gz - z);
    return sqrtf(dx * dx + dy * dy + dz * dz) * 1.5f;
}

/* Resolves step target Y from (cx, cy, cz) to (nx, nz):
 * Returns: 0 = blocked, 1 = found valid standable *out_ny, 2 = special/missing fallback, 3 = bounds fallback */
static inline int32_t gl_astar_find_step_y(
    const GlVoxelGridView* grid,
    const int32_t cx, const int32_t cy, const int32_t cz,
    const int32_t nx, const int32_t nz,
    const int32_t w_blocks, const int32_t h_blocks, const int32_t max_fall,
    int32_t* out_ny
) {
    const int32_t body_same = gl_astar_body_clear(grid, nx, cy, nz, w_blocks, h_blocks);
    if (body_same >= 2) {
        return body_same;
    }
    if (body_same == 0) {
        const int32_t floor_same = gl_astar_floor_state(grid, nx, cy, nz, w_blocks);
        if (floor_same >= 2) {
            return floor_same;
        }
        if (floor_same == 1) {
            *out_ny = cy;
            return 1;
        }
        /* Air below: scan downward up to max_fall */
        for (int32_t drop = 1; drop <= max_fall; drop++) {
            const int32_t ty = cy - drop;
            /* Only check the newly entered bottom voxel slice at ty */
            const int32_t bottom = gl_astar_body_clear(grid, nx, ty, nz, w_blocks, 1);
            if (bottom >= 2) {
                return bottom;
            }
            if (bottom == 1) {
                return 0;
            }
            const int32_t fl = gl_astar_floor_state(grid, nx, ty, nz, w_blocks);
            if (fl >= 2) {
                return fl;
            }
            if (fl == 1) {
                *out_ny = ty;
                return 1;
            }
        }
        return 0;
    }

    /* Blocked at same Y: try 1-block step-up if headroom at current pos is clear */
    const int32_t headroom = gl_astar_body_clear(grid, cx, cy + h_blocks, cz, w_blocks, 1);
    if (headroom >= 2) {
        return headroom;
    }
    if (headroom == 1) {
        return 0;
    }
    const int32_t body_up = gl_astar_body_clear(grid, nx, cy + 1, nz, w_blocks, h_blocks);
    if (body_up >= 2) {
        return body_up;
    }
    if (body_up == 0) {
        const int32_t fl_up = gl_astar_floor_state(grid, nx, cy + 1, nz, w_blocks);
        if (fl_up >= 2) {
            return fl_up;
        }
        if (fl_up == 1) {
            *out_ny = cy + 1;
            return 1;
        }
    }
    return 0;
}

static inline int32_t gl_astar_reconstruct_path(
    const int32_t reached_id,
    int32_t* out_xyz,
    const int32_t max_out_nodes,
    int32_t* out_len
) {
    if (reached_id < 0) {
        return GL_ASTAR_NO_PATH;
    }
    int32_t len = 0;
    for (int32_t p = reached_id; p >= 0; p = g_astar_nodes[p].parent) {
        len++;
        if (len > GL_ASTAR_ARENA_NODES) {
            return GL_ASTAR_FALLBACK_BOUNDS;
        }
    }
    if (len > max_out_nodes) {
        return GL_ASTAR_FALLBACK_BOUNDS;
    }
    int32_t idx = len - 1;
    for (int32_t p = reached_id; p >= 0; p = g_astar_nodes[p].parent) {
        const size_t base = (size_t)idx * 3u;
        out_xyz[base]      = g_astar_nodes[p].x;
        out_xyz[base + 1u] = g_astar_nodes[p].y;
        out_xyz[base + 2u] = g_astar_nodes[p].z;
        idx--;
    }
    *out_len = len;
    return GL_ASTAR_OK;
}

GL_EXPORT int32_t gl_voxel_astar_walk(
    const GlVoxelGridView* grid,
    const int32_t start_x, const int32_t start_y, const int32_t start_z,
    const int32_t goal_x, const int32_t goal_y, const int32_t goal_z,
    const float mob_width, const float mob_height, const int32_t max_fall,
    const int32_t max_nodes, const int32_t reach_dist,
    int32_t* out_xyz, const int32_t max_out_nodes, int32_t* out_len
) {
    if (grid == NULL || (grid->live_descs == NULL && (grid->tile_ptrs == NULL || grid->tile_summary_masks == NULL))
        || out_xyz == NULL || out_len == NULL) {
        return GL_ERR_NULL;
    }
    *out_len = 0;
    if (grid->dim_x <= 0 || grid->dim_y <= 0 || grid->dim_z <= 0
        || max_out_nodes <= 0 || max_nodes <= 0 || mob_width <= 0.0f || mob_height <= 0.0f) {
        return GL_ERR_INVALID_ARG;
    }

    const int32_t w_blocks = (int32_t)floorf(mob_width) + 1;
    const int32_t h_blocks = (int32_t)floorf(mob_height) + 1;
    const int32_t clamped_fall = max_fall < 0 ? 0 : (max_fall > 16 ? 16 : max_fall);
    const int32_t node_budget = max_nodes > GL_ASTAR_ARENA_NODES ? GL_ASTAR_ARENA_NODES : max_nodes;
    const int32_t eff_reach = reach_dist < 0 ? 0 : reach_dist;

    /* Validate start voxel standability before entering A* */
    const int32_t start_body = gl_astar_body_clear(grid, start_x, start_y, start_z, w_blocks, h_blocks);
    if (start_body == 2) return GL_ASTAR_FALLBACK_SPECIAL;
    if (start_body == 3) return GL_ASTAR_FALLBACK_BOUNDS;
    if (start_body == 1) return GL_ASTAR_FALLBACK_SPECIAL;
    const int32_t start_fl = gl_astar_floor_state(grid, start_x, start_y, start_z, w_blocks);
    if (start_fl == 2) return GL_ASTAR_FALLBACK_SPECIAL;
    if (start_fl == 3) return GL_ASTAR_FALLBACK_BOUNDS;

    g_astar_gen++;
    if (g_astar_gen == 0u) {
        memset(g_astar_hash, 0, sizeof(g_astar_hash));
        g_astar_gen = 1u;
    }
    const uint32_t gen = g_astar_gen;

    int32_t node_count = 0;
    int32_t heap_size = 0;

    const int32_t start_id = gl_astar_get_or_create_node(start_x, start_y, start_z, &node_count, gen);
    if (start_id < 0) {
        return GL_ASTAR_FALLBACK_BOUNDS;
    }
    g_astar_nodes[start_id].g = 0.0f;
    g_astar_nodes[start_id].f = gl_astar_heuristic(start_x, start_y, start_z, goal_x, goal_y, goal_z);
    g_astar_heap[heap_size] = start_id;
    g_astar_nodes[start_id].heap_idx = heap_size;
    gl_astar_heap_up(heap_size++);

    static const int32_t k_card_dx[4] = { 0, -1, 1, 0 };
    static const int32_t k_card_dz[4] = { 1, 0, 0, -1 };
    static const int32_t k_diag_dx[4] = { -1, 1, -1, 1 };
    static const int32_t k_diag_dz[4] = { 1, 1, -1, -1 };
    static const int32_t k_diag_c1[4] = { 0, 0, 3, 3 };
    static const int32_t k_diag_c2[4] = { 1, 2, 1, 2 };

    int32_t reached_id = -1;
    int32_t expanded = 0;

    while (heap_size > 0 && expanded < node_budget) {
        const int32_t cur_id = g_astar_heap[0];
        heap_size--;
        if (heap_size > 0) {
            g_astar_heap[0] = g_astar_heap[heap_size];
            g_astar_nodes[g_astar_heap[0]].heap_idx = 0;
            gl_astar_heap_down(0, heap_size);
        }
        GlAStarNode* cur = &g_astar_nodes[cur_id];
        cur->heap_idx = -1;
        cur->closed = 1u;
        expanded++;

        const int32_t manhattan =
            (cur->x > goal_x ? cur->x - goal_x : goal_x - cur->x) +
            (cur->y > goal_y ? cur->y - goal_y : goal_y - cur->y) +
            (cur->z > goal_z ? cur->z - goal_z : goal_z - cur->z);
        if (manhattan <= eff_reach) {
            reached_id = cur_id;
            break;
        }

        const int32_t cx = cur->x;
        const int32_t cy = cur->y;
        const int32_t cz = cur->z;
        const float cur_g = cur->g;

        int32_t card_ok[4] = { 0, 0, 0, 0 };
        int32_t card_ny[4] = { cy, cy, cy, cy };

        /* 4 cardinal neighbors */
        for (int32_t d = 0; d < 4; d++) {
            const int32_t nx = cx + k_card_dx[d];
            const int32_t nz = cz + k_card_dz[d];
            int32_t ny = cy;
            const int32_t st = gl_astar_find_step_y(grid, cx, cy, cz, nx, nz, w_blocks, h_blocks, clamped_fall, &ny);
            if (st == 2) return GL_ASTAR_FALLBACK_SPECIAL;
            if (st == 3) return GL_ASTAR_FALLBACK_BOUNDS;
            if (st == 1) {
                card_ok[d] = 1;
                card_ny[d] = ny;
                const int32_t nid = gl_astar_get_or_create_node(nx, ny, nz, &node_count, gen);
                if (nid >= 0 && !g_astar_nodes[nid].closed) {
                    const float dy = (float)(ny - cy);
                    const float step_cost = dy == 0.0f ? 1.0f : sqrtf(1.0f + dy * dy);
                    const float ng = cur_g + step_cost;
                    GlAStarNode* nb = &g_astar_nodes[nid];
                    if (ng < nb->g) {
                        nb->parent = cur_id;
                        nb->g = ng;
                        nb->f = ng + gl_astar_heuristic(nx, ny, nz, goal_x, goal_y, goal_z);
                        if (nb->heap_idx >= 0) {
                            gl_astar_heap_up(nb->heap_idx);
                        } else {
                            g_astar_heap[heap_size] = nid;
                            nb->heap_idx = heap_size;
                            gl_astar_heap_up(heap_size++);
                        }
                    }
                }
            }
        }

        /* 4 diagonal neighbors (strictly guarded by both adjacent same-level cardinals) */
        for (int32_t d = 0; d < 4; d++) {
            const int32_t c1 = k_diag_c1[d];
            const int32_t c2 = k_diag_c2[d];
            if (!card_ok[c1] || !card_ok[c2] || card_ny[c1] > cy || card_ny[c2] > cy) {
                continue;
            }
            const int32_t nx = cx + k_diag_dx[d];
            const int32_t nz = cz + k_diag_dz[d];
            int32_t ny = cy;
            const int32_t st = gl_astar_find_step_y(grid, cx, cy, cz, nx, nz, w_blocks, h_blocks, clamped_fall, &ny);
            if (st == 2) return GL_ASTAR_FALLBACK_SPECIAL;
            if (st == 3) return GL_ASTAR_FALLBACK_BOUNDS;
            if (st == 1 && ny <= cy) {
                const int32_t nid = gl_astar_get_or_create_node(nx, ny, nz, &node_count, gen);
                if (nid >= 0 && !g_astar_nodes[nid].closed) {
                    const float dy = (float)(ny - cy);
                    const float step_cost = sqrtf(2.0f + dy * dy);
                    const float ng = cur_g + step_cost;
                    GlAStarNode* nb = &g_astar_nodes[nid];
                    if (ng < nb->g) {
                        nb->parent = cur_id;
                        nb->g = ng;
                        nb->f = ng + gl_astar_heuristic(nx, ny, nz, goal_x, goal_y, goal_z);
                        if (nb->heap_idx >= 0) {
                            gl_astar_heap_up(nb->heap_idx);
                        } else {
                            g_astar_heap[heap_size] = nid;
                            nb->heap_idx = heap_size;
                            gl_astar_heap_up(heap_size++);
                        }
                    }
                }
            }
        }
    }

    /* Reconstruct path in forward order [start .. reached] */
    return gl_astar_reconstruct_path(reached_id, out_xyz, max_out_nodes, out_len);
}

/* =========================================================================
 * Track 3: Region-wide GlSparseVoxelGrid & Parallel Mob Step Engine
 * (goldleaf-ADR-041)
 * ========================================================================= */

static inline int32_t gl_floor_i32_f64(const double v) {
    const int32_t i = (int32_t)v;
    return (v < (double)i) ? (i - 1) : i;
}

static inline int64_t gl_pack_section_key(const int32_t sec_x, const int32_t sec_y, const int32_t sec_z) {
    const uint64_t ux = ((uint64_t)(uint32_t)sec_x) & 0x3FFFFFULL;
    const uint64_t uz = ((uint64_t)(uint32_t)sec_z) & 0x3FFFFFULL;
    const uint64_t uy = ((uint64_t)(uint32_t)sec_y) & 0xFFFFFULL;
    int64_t k = (int64_t)((ux << 42u) | (uz << 20u) | uy);
    if (k == GL_SPARSE_KEY_EMPTY) {
        k ^= 1LL;
    }
    return k;
}

static inline int32_t gl_sample_desc_voxel_flags(const GlLiveSectionDesc* d, const int32_t v) {
    const uint8_t mode = d->mode;
    if (mode == GL_TILE_MODE_UNIFORM) {
        return (int32_t)(d->summary_mask & 0x0Fu);
    }
    if (mode == GL_TILE_MODE_LIVE_FLAT_BITPACK) {
        return gl_sample_live_flat_voxel_flags(d, v);
    }
    if (mode == GL_TILE_MODE_LIVE_DELTA_ROARING) {
        return gl_sample_live_delta_roaring_voxel_flags(d, v);
    }
    if (mode == GL_TILE_MODE_NIBBLE_2KIB) {
        if ((d->summary_mask & GL_TILE_SUMMARY_ALL_AIR) != 0u) {
            return 0;
        }
        if (d->payload_ptr == NULL) {
            return -2;
        }
        const uint8_t b = d->payload_ptr[v >> 1];
        return (v & 1) == 0 ? (int32_t)(b & 0x0Fu) : (int32_t)(b >> 4);
    }
    return -2;
}

GL_EXPORT int32_t gl_sample_live_desc_batch(
    const GlLiveSectionDesc* desc,
    uint8_t* out_flags4096
) {
    if (desc == NULL || out_flags4096 == NULL) {
        return GL_ERR_NULL;
    }
    for (int32_t v = 0; v < GOLDLEAF_SECTION_VOXELS; v++) {
        const int32_t f = gl_sample_desc_voxel_flags(desc, v);
        if (f < 0) {
            return GL_ERR_BOUNDS;
        }
        out_flags4096[v] = (uint8_t)(f & 0x0Fu);
    }
    return GL_OK;
}

static inline int32_t gl_sparse_sample_voxel_flags(
    const GlSparseVoxelGrid* grid,
    const int32_t bx,
    const int32_t by,
    const int32_t bz
) {
    if (grid == NULL || grid->keys == NULL || grid->descs == NULL || grid->table_mask == 0u) {
        return -2;
    }
    const int32_t sec_x = bx >> 4;
    const int32_t sec_y = by >> 4;
    const int32_t sec_z = bz >> 4;
    const int64_t key = gl_pack_section_key(sec_x, sec_y, sec_z);
    const uint32_t mask = grid->table_mask;
    uint32_t slot = (uint32_t)(((uint64_t)key * 11400714819323198485ULL) >> 32u) & mask;
    for (uint32_t probes = 0u; probes <= mask; probes++) {
        const int64_t k = grid->keys[slot];
        if (k == key) {
            const int32_t v = ((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15);
            return gl_sample_desc_voxel_flags(&grid->descs[slot], v);
        }
        if (k == GL_SPARSE_KEY_EMPTY) {
            return -2;
        }
        slot = (slot + 1u) & mask;
    }
    return -2;
}

static inline int32_t gl_sparse_astar_body_clear(
    const GlSparseVoxelGrid* grid,
    const int32_t world_min_y,
    const int32_t world_max_y,
    const int32_t x, const int32_t y, const int32_t z,
    const int32_t w_blocks, const int32_t h_blocks
) {
    for (int32_t dy = 0; dy < h_blocks; dy++) {
        const int32_t yy = y + dy;
        if (yy < world_min_y || yy >= world_max_y) {
            return 3;
        }
        for (int32_t dz = 0; dz < w_blocks; dz++) {
            for (int32_t dx = 0; dx < w_blocks; dx++) {
                const int32_t nib = gl_sparse_sample_voxel_flags(grid, x + dx, yy, z + dz);
                if (nib < 0) return 3;
                if ((nib & (int32_t)(GL_VOXEL_HAZARD_SPECIAL | GL_VOXEL_FLUID)) != 0) return 2;
                if ((nib & (int32_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL)) != 0) return 1;
            }
        }
    }
    return 0;
}

static inline int32_t gl_sparse_astar_floor_state(
    const GlSparseVoxelGrid* grid,
    const int32_t world_min_y,
    const int32_t world_max_y,
    const int32_t x, const int32_t y, const int32_t z,
    const int32_t w_blocks
) {
    const int32_t fy = y - 1;
    if (fy < world_min_y || fy >= world_max_y) {
        return 3;
    }
    int32_t any_solid = 0;
    for (int32_t dz = 0; dz < w_blocks; dz++) {
        for (int32_t dx = 0; dx < w_blocks; dx++) {
            const int32_t nib = gl_sparse_sample_voxel_flags(grid, x + dx, fy, z + dz);
            if (nib < 0) return 3;
            if ((nib & (int32_t)(GL_VOXEL_HAZARD_SPECIAL | GL_VOXEL_FLUID)) != 0) return 2;
            if ((nib & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                any_solid = 1;
            } else if ((nib & (int32_t)GL_VOXEL_NON_EMPTY_COL) != 0) {
                return 2;
            }
        }
    }
    return any_solid ? 1 : 0;
}

static int32_t gl_sparse_astar_find_step_y(
    const GlSparseVoxelGrid* grid,
    const int32_t world_min_y,
    const int32_t world_max_y,
    const int32_t cx, const int32_t cy, const int32_t cz,
    const int32_t nx, const int32_t nz,
    const int32_t w_blocks, const int32_t h_blocks,
    const int32_t max_fall,
    int32_t* out_ny
) {
    const int32_t body_same = gl_sparse_astar_body_clear(grid, world_min_y, world_max_y, nx, cy, nz, w_blocks, h_blocks);
    if (body_same >= 2) {
        return body_same;
    }
    if (body_same == 0) {
        const int32_t fl = gl_sparse_astar_floor_state(grid, world_min_y, world_max_y, nx, cy, nz, w_blocks);
        if (fl >= 2) {
            return fl;
        }
        if (fl == 1) {
            *out_ny = cy;
            return 1;
        }
        for (int32_t drop = 1; drop <= max_fall; drop++) {
            const int32_t ty = cy - drop;
            const int32_t b_drop = gl_sparse_astar_body_clear(grid, world_min_y, world_max_y, nx, ty, nz, w_blocks, h_blocks);
            if (b_drop >= 2) {
                return b_drop;
            }
            if (b_drop == 1) {
                return 0;
            }
            const int32_t f_drop = gl_sparse_astar_floor_state(grid, world_min_y, world_max_y, nx, ty, nz, w_blocks);
            if (f_drop >= 2) {
                return f_drop;
            }
            if (f_drop == 1) {
                *out_ny = ty;
                return 1;
            }
        }
        return 0;
    }

    const int32_t head_up = gl_sparse_astar_body_clear(grid, world_min_y, world_max_y, cx, cy + 1, cz, w_blocks, h_blocks);
    if (head_up >= 2) {
        return head_up;
    }
    if (head_up == 1) {
        return 0;
    }
    const int32_t body_up = gl_sparse_astar_body_clear(grid, world_min_y, world_max_y, nx, cy + 1, nz, w_blocks, h_blocks);
    if (body_up >= 2) {
        return body_up;
    }
    if (body_up == 0) {
        const int32_t fl_up = gl_sparse_astar_floor_state(grid, world_min_y, world_max_y, nx, cy + 1, nz, w_blocks);
        if (fl_up >= 2) {
            return fl_up;
        }
        if (fl_up == 1) {
            *out_ny = cy + 1;
            return 1;
        }
    }
    return 0;
}

static int32_t gl_sparse_voxel_astar_single(
    const GlSparseVoxelGrid* grid,
    const int32_t world_min_y,
    const int32_t world_max_y,
    const GlSparsePathReq48* req,
    int32_t* out_xyz,
    const int32_t max_out_nodes,
    int32_t* out_len
) {
    *out_len = 0;
    if (req->max_nodes <= 0 || max_out_nodes <= 0 || req->mob_width <= 0.0f || req->mob_height <= 0.0f) {
        return GL_ASTAR_FALLBACK_SPECIAL;
    }
    const int32_t start_x = req->start_x;
    const int32_t start_y = req->start_y;
    const int32_t start_z = req->start_z;
    const int32_t goal_x = req->goal_x;
    const int32_t goal_y = req->goal_y;
    const int32_t goal_z = req->goal_z;
    if (start_y < world_min_y || start_y >= world_max_y || goal_y < world_min_y || goal_y >= world_max_y) {
        return GL_ASTAR_FALLBACK_BOUNDS;
    }

    const int32_t w_blocks = (int32_t)floorf(req->mob_width) + 1;
    const int32_t h_blocks = (int32_t)floorf(req->mob_height) + 1;
    const int32_t clamped_fall = req->max_fall < 0 ? 0 : (req->max_fall > 16 ? 16 : req->max_fall);
    const int32_t node_budget = req->max_nodes > GL_ASTAR_ARENA_NODES ? GL_ASTAR_ARENA_NODES : req->max_nodes;
    const int32_t eff_reach = req->reach_dist < 0 ? 0 : req->reach_dist;

    const int32_t start_body = gl_sparse_astar_body_clear(grid, world_min_y, world_max_y, start_x, start_y, start_z, w_blocks, h_blocks);
    if (start_body == 2 || start_body == 1) return GL_ASTAR_FALLBACK_SPECIAL;
    if (start_body == 3) return GL_ASTAR_FALLBACK_BOUNDS;
    const int32_t start_fl = gl_sparse_astar_floor_state(grid, world_min_y, world_max_y, start_x, start_y, start_z, w_blocks);
    if (start_fl == 2) return GL_ASTAR_FALLBACK_SPECIAL;
    if (start_fl == 3) return GL_ASTAR_FALLBACK_BOUNDS;

    g_astar_gen++;
    if (g_astar_gen == 0u) {
        memset(g_astar_hash, 0, sizeof(g_astar_hash));
        g_astar_gen = 1u;
    }
    const uint32_t gen = g_astar_gen;

    int32_t node_count = 0;
    int32_t heap_size = 0;
    const int32_t start_id = gl_astar_get_or_create_node(start_x, start_y, start_z, &node_count, gen);
    if (start_id < 0) {
        return GL_ASTAR_FALLBACK_BOUNDS;
    }
    g_astar_nodes[start_id].g = 0.0f;
    g_astar_nodes[start_id].f = gl_astar_heuristic(start_x, start_y, start_z, goal_x, goal_y, goal_z);
    g_astar_heap[heap_size] = start_id;
    g_astar_nodes[start_id].heap_idx = heap_size;
    gl_astar_heap_up(heap_size++);

    static const int32_t k_card_dx[4] = { 0, -1, 1, 0 };
    static const int32_t k_card_dz[4] = { 1, 0, 0, -1 };
    static const int32_t k_diag_dx[4] = { -1, 1, -1, 1 };
    static const int32_t k_diag_dz[4] = { 1, 1, -1, -1 };
    static const int32_t k_diag_c1[4] = { 0, 0, 3, 3 };
    static const int32_t k_diag_c2[4] = { 1, 2, 1, 2 };

    int32_t reached_id = -1;
    int32_t expanded = 0;

    while (heap_size > 0 && expanded < node_budget) {
        const int32_t cur_id = g_astar_heap[0];
        heap_size--;
        if (heap_size > 0) {
            g_astar_heap[0] = g_astar_heap[heap_size];
            g_astar_nodes[g_astar_heap[0]].heap_idx = 0;
            gl_astar_heap_down(0, heap_size);
        }
        GlAStarNode* cur = &g_astar_nodes[cur_id];
        cur->heap_idx = -1;
        cur->closed = 1u;
        expanded++;

        const int32_t manhattan =
            (cur->x > goal_x ? cur->x - goal_x : goal_x - cur->x) +
            (cur->y > goal_y ? cur->y - goal_y : goal_y - cur->y) +
            (cur->z > goal_z ? cur->z - goal_z : goal_z - cur->z);
        if (manhattan <= eff_reach) {
            reached_id = cur_id;
            break;
        }

        const int32_t cx = cur->x;
        const int32_t cy = cur->y;
        const int32_t cz = cur->z;
        const float cur_g = cur->g;

        int32_t card_ok[4] = { 0, 0, 0, 0 };
        int32_t card_ny[4] = { cy, cy, cy, cy };

        for (int32_t d = 0; d < 4; d++) {
            const int32_t nx = cx + k_card_dx[d];
            const int32_t nz = cz + k_card_dz[d];
            int32_t ny = cy;
            const int32_t st = gl_sparse_astar_find_step_y(grid, world_min_y, world_max_y, cx, cy, cz, nx, nz, w_blocks, h_blocks, clamped_fall, &ny);
            if (st == 2) return GL_ASTAR_FALLBACK_SPECIAL;
            if (st == 3) return GL_ASTAR_FALLBACK_BOUNDS;
            if (st == 1) {
                card_ok[d] = 1;
                card_ny[d] = ny;
                const int32_t nid = gl_astar_get_or_create_node(nx, ny, nz, &node_count, gen);
                if (nid >= 0 && !g_astar_nodes[nid].closed) {
                    const float dy = (float)(ny - cy);
                    const float step_cost = dy == 0.0f ? 1.0f : sqrtf(1.0f + dy * dy);
                    const float ng = cur_g + step_cost;
                    GlAStarNode* nb = &g_astar_nodes[nid];
                    if (ng < nb->g) {
                        nb->parent = cur_id;
                        nb->g = ng;
                        nb->f = ng + gl_astar_heuristic(nx, ny, nz, goal_x, goal_y, goal_z);
                        if (nb->heap_idx >= 0) {
                            gl_astar_heap_up(nb->heap_idx);
                        } else {
                            g_astar_heap[heap_size] = nid;
                            nb->heap_idx = heap_size;
                            gl_astar_heap_up(heap_size++);
                        }
                    }
                }
            }
        }

        for (int32_t d = 0; d < 4; d++) {
            const int32_t c1 = k_diag_c1[d];
            const int32_t c2 = k_diag_c2[d];
            if (!card_ok[c1] || !card_ok[c2] || card_ny[c1] > cy || card_ny[c2] > cy) {
                continue;
            }
            const int32_t nx = cx + k_diag_dx[d];
            const int32_t nz = cz + k_diag_dz[d];
            int32_t ny = cy;
            const int32_t st = gl_sparse_astar_find_step_y(grid, world_min_y, world_max_y, cx, cy, cz, nx, nz, w_blocks, h_blocks, clamped_fall, &ny);
            if (st == 2) return GL_ASTAR_FALLBACK_SPECIAL;
            if (st == 3) return GL_ASTAR_FALLBACK_BOUNDS;
            if (st == 1 && ny <= cy) {
                const int32_t nid = gl_astar_get_or_create_node(nx, ny, nz, &node_count, gen);
                if (nid >= 0 && !g_astar_nodes[nid].closed) {
                    const float dy = (float)(ny - cy);
                    const float step_cost = sqrtf(2.0f + dy * dy);
                    const float ng = cur_g + step_cost;
                    GlAStarNode* nb = &g_astar_nodes[nid];
                    if (ng < nb->g) {
                        nb->parent = cur_id;
                        nb->g = ng;
                        nb->f = ng + gl_astar_heuristic(nx, ny, nz, goal_x, goal_y, goal_z);
                        if (nb->heap_idx >= 0) {
                            gl_astar_heap_up(nb->heap_idx);
                        } else {
                            g_astar_heap[heap_size] = nid;
                            nb->heap_idx = heap_size;
                            gl_astar_heap_up(heap_size++);
                        }
                    }
                }
            }
        }
    }

    return gl_astar_reconstruct_path(reached_id, out_xyz, max_out_nodes, out_len);
}

GL_EXPORT int32_t gl_sparse_voxel_astar_walk_range(
    const GlSparseVoxelGrid* sparse_grid,
    const int32_t world_min_y,
    const int32_t world_max_y,
    const GlSparsePathReq48* reqs,
    GlSparsePathRes8* results,
    int32_t* out_xyz_pool,
    const int32_t stride_nodes,
    const int32_t start_idx,
    const int32_t end_idx
) {
    if (sparse_grid == NULL || reqs == NULL || results == NULL || out_xyz_pool == NULL) {
        return GL_ERR_NULL;
    }
    if (stride_nodes <= 0 || start_idx < 0 || end_idx < start_idx || world_max_y <= world_min_y) {
        return GL_ERR_INVALID_ARG;
    }
    for (int32_t i = start_idx; i < end_idx; i++) {
        const int32_t cap = reqs[i].max_out_nodes < stride_nodes ? reqs[i].max_out_nodes : stride_nodes;
        int32_t* slot_xyz = out_xyz_pool + ((size_t)i * (size_t)stride_nodes * 3u);
        int32_t len = 0;
        const int32_t st = gl_sparse_voxel_astar_single(
            sparse_grid, world_min_y, world_max_y, &reqs[i], slot_xyz, cap, &len
        );
        results[i].status = st;
        results[i].path_len = len;
    }
    return GL_OK;
}

static inline void gl_update_axis_clamp(
    int* hit_flag,
    int32_t* clamp_val,
    const int32_t coord,
    const float vel
) {
    if (!*hit_flag || (vel > 0.0f && coord < *clamp_val) || (vel < 0.0f && coord > *clamp_val)) {
        *hit_flag = 1;
        *clamp_val = coord;
    }
}

static inline uint32_t gl_xorshift32(uint32_t* state) {
    uint32_t x = *state;
    if (x == 0u) {
        x = 0x9E3779B9u;
    }
    x ^= x << 13u;
    x ^= x >> 17u;
    x ^= x << 5u;
    *state = x;
    return x;
}

static inline int32_t gl_voxel_is_complex_or_hazard(const int32_t vf) {
    if (vf < 0) {
        return 1;
    }
    if ((vf & (int32_t)(GL_VOXEL_FLUID | GL_VOXEL_HAZARD_SPECIAL)) != 0) {
        return 1;
    }
    if ((vf & (int32_t)GL_VOXEL_NON_EMPTY_COL) != 0 && (vf & (int32_t)GL_VOXEL_SOLID_FULL) == 0) {
        return 1;
    }
    return 0;
}

/* Returns 1 if LOS is clear or uncertain (unmapped -> fail-safe defer), 0 if blocked by a full solid voxel. */
static int32_t gl_mob_has_clear_los(
    const GlSparseVoxelGrid* grid,
    const int32_t world_min_y,
    const int32_t world_max_y,
    const double x0, const double y0, const double z0,
    const double x1, const double y1, const double z1
) {
    const double dx = x1 - x0;
    const double dy = y1 - y0;
    const double dz = z1 - z0;
    const double dist = sqrt(dx * dx + dy * dy + dz * dz);
    if (dist < 0.25) {
        return 1;
    }
    int32_t steps = (int32_t)ceil(dist * 2.0);
    if (steps > 128) {
        steps = 128;
    }
    const double inv = 1.0 / (double)steps;
    const double sx = dx * inv;
    const double sy = dy * inv;
    const double sz = dz * inv;
    int32_t prev_bx = gl_floor_i32_f64(x0);
    int32_t prev_by = gl_floor_i32_f64(y0);
    int32_t prev_bz = gl_floor_i32_f64(z0);
    for (int32_t s = 1; s < steps; s++) {
        const double px = x0 + sx * (double)s;
        const double py = y0 + sy * (double)s;
        const double pz = z0 + sz * (double)s;
        const int32_t bx = gl_floor_i32_f64(px);
        const int32_t by = gl_floor_i32_f64(py);
        const int32_t bz = gl_floor_i32_f64(pz);
        if (bx == prev_bx && by == prev_by && bz == prev_bz) {
            continue;
        }
        prev_bx = bx;
        prev_by = by;
        prev_bz = bz;
        if (by < world_min_y || by >= world_max_y) {
            return 1;
        }
        const int32_t vf = gl_sparse_sample_voxel_flags(grid, bx, by, bz);
        if (vf < 0) {
            return 1; /* unmapped -> fail-safe defer to serial LOS */
        }
        if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
            return 0; /* solid full block occludes line of sight */
        }
    }
    return 1;
}

GL_EXPORT int32_t gl_parallel_mob_step_range(
    const GlParallelMobIn96* in_mobs,
    GlParallelMobOut80* out_mobs,
    const int32_t start_idx,
    const int32_t end_idx,
    const GlParallelPlayer32* players,
    const int32_t n_players,
    const GlSparseVoxelGrid* sparse_grid,
    const int32_t world_min_y,
    const int32_t world_max_y,
    const int32_t daytime_sun_flag
) {
    if (in_mobs == NULL || out_mobs == NULL || sparse_grid == NULL
        || start_idx < 0 || end_idx < start_idx || world_max_y <= world_min_y) {
        return GL_ERR_INVALID_ARG;
    }

    for (int32_t i = start_idx; i < end_idx; i++) {
        const GlParallelMobIn96 m = in_mobs[i];
        GlParallelMobOut80 out;
        out.out_x = m.x;
        out.out_y = m.y;
        out.out_z = m.z;
        out.out_vx = m.vx;
        out.out_vy = m.vy;
        out.out_vz = m.vz;
        out.out_y_rot = m.y_rot;
        out.out_x_rot = m.x_rot;
        out.out_goal_x = m.goal_x;
        out.out_goal_y = m.goal_y;
        out.out_goal_z = m.goal_z;
        out.out_wander_cooldown = m.wander_cooldown;
        out.out_target_player_idx = -1;
        out.out_status_flags = 0u;
        out.out_rng_seed = m.rng_seed;
        out.reserved = 0ULL;

        const uint32_t flags = m.flags;
        /* Step 1: Sun-sensitive undead during daytime defer to vanilla shade/helmet/ignite logic */
        if ((flags & GL_MOB_FLAG_SUN_SENSITIVE) != 0u && daytime_sun_flag != 0) {
            out.out_status_flags = GL_MOB_OUT_DEFER_TO_SERIAL;
            out_mobs[i] = out;
            continue;
        }

        const double hw = (double)m.width * 0.5;
        const double mh = (double)m.height;
        if (hw <= 0.0 || mh <= 0.0 || !isfinite(m.x) || !isfinite(m.y) || !isfinite(m.z)) {
            out.out_status_flags = GL_MOB_OUT_DEFER_TO_SERIAL;
            out_mobs[i] = out;
            continue;
        }

        /* Step 2: Check current AABB + support voxel band for fluid, hazard, non-full-cube, or unmapped section */
        const int32_t bx0 = gl_floor_i32_f64(m.x - hw);
        const int32_t bx1 = gl_floor_i32_f64(m.x + hw);
        const int32_t by0 = gl_floor_i32_f64(m.y - 0.05);
        const int32_t by1 = gl_floor_i32_f64(m.y + mh);
        const int32_t bz0 = gl_floor_i32_f64(m.z - hw);
        const int32_t bz1 = gl_floor_i32_f64(m.z + hw);
        int32_t defer = 0;
        if (by0 < world_min_y || by1 >= world_max_y) {
            defer = 1;
        } else {
            for (int32_t by = by0; by <= by1 && !defer; by++) {
                for (int32_t bz = bz0; bz <= bz1 && !defer; bz++) {
                    for (int32_t bx = bx0; bx <= bx1; bx++) {
                        const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
                        if (gl_voxel_is_complex_or_hazard(vf)) {
                            defer = 1;
                            break;
                        }
                    }
                }
            }
        }
        if (defer) {
            out.out_status_flags = GL_MOB_OUT_DEFER_TO_SERIAL;
            out_mobs[i] = out;
            continue;
        }

        /* Step 3: Hostile player target scan with DDA voxel LOS raymarch */
        if ((flags & GL_MOB_FLAG_HOSTILE) != 0u && players != NULL && n_players > 0 && m.follow_range > 0.0f) {
            const double fr2 = (double)m.follow_range * (double)m.follow_range;
            const double eye_y = m.y + mh * 0.85;
            int32_t best_player = -1;
            double best_d2 = fr2 + 1.0;
            for (int32_t p = 0; p < n_players; p++) {
                if ((players[p].flags & GL_PLAYER_FLAG_TARGETABLE) == 0u) {
                    continue;
                }
                const double pdx = players[p].x - m.x;
                const double pdy = players[p].y - m.y;
                const double pdz = players[p].z - m.z;
                const double d2 = pdx * pdx + pdy * pdy + pdz * pdz;
                if (d2 <= fr2 && d2 < best_d2) {
                    if (gl_mob_has_clear_los(
                            sparse_grid, world_min_y, world_max_y,
                            m.x, eye_y, m.z,
                            players[p].x, players[p].y + 1.62, players[p].z)) {
                        best_d2 = d2;
                        best_player = p;
                    }
                }
            }
            if (best_player >= 0) {
                out.out_target_player_idx = best_player;
                out.out_status_flags = GL_MOB_OUT_ACQUIRED_TARGET | GL_MOB_OUT_DEFER_TO_SERIAL;
                out_mobs[i] = out;
                continue;
            }
        }

        /* Step 4: Deterministic xorshift32 wander/idle steering */
        uint32_t rng = m.rng_seed != 0u ? m.rng_seed : ((uint32_t)m.entity_id ^ 0x9E3779B9u);
        int32_t has_goal = (flags & GL_MOB_FLAG_HAS_GOAL_POS) != 0u ? 1 : 0;
        int32_t cooldown = m.wander_cooldown;
        float gx = m.goal_x;
        float gy = m.goal_y;
        float gz = m.goal_z;
        float vx = m.vx;
        float vy = m.vy;
        float vz = m.vz;
        float y_rot = m.y_rot;
        int32_t goal_updated = 0;
        const int32_t was_on_ground = (flags & GL_MOB_FLAG_ON_GROUND) != 0u ? 1 : 0;

        if (has_goal) {
            const double gdx = (double)gx - m.x;
            const double gdz = (double)gz - m.z;
            const double gd2 = gdx * gdx + gdz * gdz;
            if (gd2 < 0.75 || cooldown <= 0) {
                has_goal = 0;
                cooldown = 40 + (int32_t)(gl_xorshift32(&rng) % 80u);
                goal_updated = 1;
            } else {
                cooldown--;
                if (was_on_ground) {
                    const double inv_d = 1.0 / sqrt(gd2);
                    const float spd = m.move_speed > 0.0f ? (m.move_speed * 0.45f) : 0.1f;
                    vx = (float)(gdx * inv_d) * spd;
                    vz = (float)(gdz * inv_d) * spd;
                    y_rot = (float)(atan2(-gdx, gdz) * (180.0 / 3.14159265358979323846));
                }
            }
        } else {
            if (cooldown > 0) {
                cooldown--;
            } else if (m.no_action_time < 100 && (gl_xorshift32(&rng) % 120u) == 0u) {
                const int32_t rx = (int32_t)(gl_xorshift32(&rng) % 15u) - 7;
                const int32_t rz = (int32_t)(gl_xorshift32(&rng) % 15u) - 7;
                const int32_t tx = gl_floor_i32_f64(m.x) + rx;
                const int32_t ty = gl_floor_i32_f64(m.y);
                const int32_t tz = gl_floor_i32_f64(m.z) + rz;
                if (ty > world_min_y && ty < world_max_y) {
                    const int32_t vf_here = gl_sparse_sample_voxel_flags(sparse_grid, tx, ty, tz);
                    const int32_t vf_below = gl_sparse_sample_voxel_flags(sparse_grid, tx, ty - 1, tz);
                    if (vf_here == 0 && (vf_below & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                        gx = (float)tx + 0.5f;
                        gy = (float)ty;
                        gz = (float)tz + 0.5f;
                        has_goal = 1;
                        cooldown = 80 + (int32_t)(gl_xorshift32(&rng) % 80u);
                        goal_updated = 1;
                    }
                }
            }
        }

        /* Step 5: Vanilla gravity & full-cube Y-then-X-then-Z AABB sweep */
        if (!was_on_ground) {
            vy = (vy - 0.08f) * 0.98f;
        } else if (vy >= 0.0f) {
            vy = -0.08f;
        }

        double nx = m.x;
        double ny = m.y + (double)vy;
        double nz = m.z;
        int32_t new_on_ground = 0;

        /* Y sweep */
        {
            const double min_y = (ny < m.y ? ny : m.y);
            const double max_y = (ny > m.y ? ny : m.y) + mh;
            const int32_t y0 = gl_floor_i32_f64(min_y);
            const int32_t y1 = gl_floor_i32_f64(max_y - 1e-5);
            if (y0 < world_min_y || y1 >= world_max_y) {
                defer = 1;
            } else {
                const int32_t x0 = gl_floor_i32_f64(m.x - hw + 1e-5);
                const int32_t x1 = gl_floor_i32_f64(m.x + hw - 1e-5);
                const int32_t z0 = gl_floor_i32_f64(m.z - hw + 1e-5);
                const int32_t z1 = gl_floor_i32_f64(m.z + hw - 1e-5);
                int32_t hit_solid_y = 0;
                int32_t clamp_by = 0;
                for (int32_t by = y0; by <= y1 && !defer; by++) {
                    for (int32_t bz = z0; bz <= z1 && !defer; bz++) {
                        for (int32_t bx = x0; bx <= x1; bx++) {
                            const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
                            if (gl_voxel_is_complex_or_hazard(vf)) {
                                defer = 1;
                                break;
                            }
                            if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                                gl_update_axis_clamp(&hit_solid_y, &clamp_by, by, vy);
                            }
                        }
                    }
                }
                if (!defer && hit_solid_y) {
                    if (vy < 0.0f) {
                        ny = (double)(clamp_by + 1);
                        vy = 0.0f;
                        new_on_ground = 1;
                    } else if (vy > 0.0f) {
                        ny = (double)clamp_by - mh - 1e-4;
                        vy = 0.0f;
                    }
                }
            }
        }
        if (defer) {
            out.out_status_flags = GL_MOB_OUT_DEFER_TO_SERIAL;
            out_mobs[i] = out;
            continue;
        }

        /* X sweep */
        if (vx != 0.0f) {
            const double target_x = nx + (double)vx;
            const double min_x = (target_x < nx ? target_x : nx) - hw + 1e-5;
            const double max_x = (target_x > nx ? target_x : nx) + hw - 1e-5;
            const int32_t x0 = gl_floor_i32_f64(min_x);
            const int32_t x1 = gl_floor_i32_f64(max_x);
            const int32_t y0 = gl_floor_i32_f64(ny + 1e-4);
            const int32_t y1 = gl_floor_i32_f64(ny + mh - 1e-4);
            const int32_t z0 = gl_floor_i32_f64(nz - hw + 1e-5);
            const int32_t z1 = gl_floor_i32_f64(nz + hw - 1e-5);
            int32_t hit_x = 0;
            int32_t clamp_bx = 0;
            int32_t step_up_candidate = 0;
            const int32_t feet_y = gl_floor_i32_f64(ny);
            if (y0 < world_min_y || y1 >= world_max_y) {
                defer = 1;
            } else {
                for (int32_t by = y0; by <= y1 && !defer; by++) {
                    for (int32_t bz = z0; bz <= z1 && !defer; bz++) {
                        for (int32_t bx = x0; bx <= x1; bx++) {
                            const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
                            if (gl_voxel_is_complex_or_hazard(vf)) {
                                defer = 1;
                                break;
                            }
                            if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                                gl_update_axis_clamp(&hit_x, &clamp_bx, bx, vx);
                                if (new_on_ground && by == feet_y && by + 2 < world_max_y) {
                                    const int32_t vf1 = gl_sparse_sample_voxel_flags(sparse_grid, bx, by + 1, bz);
                                    const int32_t vf2 = gl_sparse_sample_voxel_flags(sparse_grid, bx, by + 2, bz);
                                    if (vf1 == 0 && vf2 == 0) {
                                        step_up_candidate = 1;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (defer || step_up_candidate) {
                out.out_status_flags = GL_MOB_OUT_DEFER_TO_SERIAL;
                out_mobs[i] = out;
                continue;
            }
            if (hit_x) {
                if (vx > 0.0f) {
                    const double clamped = (double)clamp_bx - hw - 1e-5;
                    if (clamped > nx) nx = clamped;
                } else {
                    const double clamped = (double)(clamp_bx + 1) + hw + 1e-5;
                    if (clamped < nx) nx = clamped;
                }
                vx = 0.0f;
                if (has_goal) {
                    has_goal = 0;
                    cooldown = 30;
                    goal_updated = 1;
                }
            } else {
                nx = target_x;
            }
        }

        /* Z sweep */
        if (vz != 0.0f) {
            const double target_z = nz + (double)vz;
            const double min_z = (target_z < nz ? target_z : nz) - hw + 1e-5;
            const double max_z = (target_z > nz ? target_z : nz) + hw - 1e-5;
            const int32_t x0 = gl_floor_i32_f64(nx - hw + 1e-5);
            const int32_t x1 = gl_floor_i32_f64(nx + hw - 1e-5);
            const int32_t y0 = gl_floor_i32_f64(ny + 1e-4);
            const int32_t y1 = gl_floor_i32_f64(ny + mh - 1e-4);
            const int32_t z0 = gl_floor_i32_f64(min_z);
            const int32_t z1 = gl_floor_i32_f64(max_z);
            int32_t hit_z = 0;
            int32_t clamp_bz = 0;
            int32_t step_up_candidate = 0;
            const int32_t feet_y = gl_floor_i32_f64(ny);
            if (y0 < world_min_y || y1 >= world_max_y) {
                defer = 1;
            } else {
                for (int32_t by = y0; by <= y1 && !defer; by++) {
                    for (int32_t bz = z0; bz <= z1 && !defer; bz++) {
                        for (int32_t bx = x0; bx <= x1; bx++) {
                            const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
                            if (gl_voxel_is_complex_or_hazard(vf)) {
                                defer = 1;
                                break;
                            }
                            if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                                gl_update_axis_clamp(&hit_z, &clamp_bz, bz, vz);
                                if (new_on_ground && by == feet_y && by + 2 < world_max_y) {
                                    const int32_t vf1 = gl_sparse_sample_voxel_flags(sparse_grid, bx, by + 1, bz);
                                    const int32_t vf2 = gl_sparse_sample_voxel_flags(sparse_grid, bx, by + 2, bz);
                                    if (vf1 == 0 && vf2 == 0) {
                                        step_up_candidate = 1;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (defer || step_up_candidate) {
                out.out_status_flags = GL_MOB_OUT_DEFER_TO_SERIAL;
                out_mobs[i] = out;
                continue;
            }
            if (hit_z) {
                if (vz > 0.0f) {
                    const double clamped = (double)clamp_bz - hw - 1e-5;
                    if (clamped > nz) nz = clamped;
                } else {
                    const double clamped = (double)(clamp_bz + 1) + hw + 1e-5;
                    if (clamped < nz) nz = clamped;
                }
                vz = 0.0f;
                if (has_goal) {
                    has_goal = 0;
                    cooldown = 30;
                    goal_updated = 1;
                }
            } else {
                nz = target_z;
            }
        }

        /* Vanilla horizontal drag */
        const float drag = new_on_ground ? (0.91f * 0.6f) : 0.91f;
        vx *= drag;
        vz *= drag;
        if (fabsf(vx) < 0.003f) vx = 0.0f;
        if (fabsf(vz) < 0.003f) vz = 0.0f;

        uint32_t status = GL_MOB_OUT_COMMIT_OK;
        if (new_on_ground) {
            status |= GL_MOB_OUT_ON_GROUND;
        }
        if (goal_updated) {
            status |= GL_MOB_OUT_GOAL_UPDATED;
        }
        if (((gl_floor_i32_f64(nx) >> 4) != (gl_floor_i32_f64(m.x) >> 4))
            || ((gl_floor_i32_f64(nz) >> 4) != (gl_floor_i32_f64(m.z) >> 4))) {
            status |= GL_MOB_OUT_CROSSED_CHUNK;
        }

        out.out_x = nx;
        out.out_y = ny;
        out.out_z = nz;
        out.out_vx = vx;
        out.out_vy = vy;
        out.out_vz = vz;
        out.out_y_rot = y_rot;
        out.out_x_rot = m.x_rot;
        out.out_goal_x = gx;
        out.out_goal_y = gy;
        out.out_goal_z = gz;
        out.out_wander_cooldown = has_goal ? cooldown : -cooldown;
        out.out_target_player_idx = -1;
        out.out_status_flags = status;
        out.out_rng_seed = rng;
        out_mobs[i] = out;
    }

    return GL_OK;
}

GL_EXPORT int32_t gl_parallel_kinematic_step_range(
    const GlParallelKinematicIn64* in_entities,
    GlParallelKinematicOut48* out_entities,
    const int32_t start_idx,
    const int32_t end_idx,
    const GlParallelPlayer32* players,
    const int32_t n_players,
    const GlSparseVoxelGrid* sparse_grid,
    const int32_t world_min_y,
    const int32_t world_max_y
) {
    if (in_entities == NULL || out_entities == NULL || sparse_grid == NULL
        || start_idx < 0 || end_idx < start_idx || world_max_y <= world_min_y) {
        return GL_ERR_INVALID_ARG;
    }

    for (int32_t i = start_idx; i < end_idx; i++) {
        const GlParallelKinematicIn64 e = in_entities[i];
        GlParallelKinematicOut48 out;
        out.out_x = e.x;
        out.out_y = e.y;
        out.out_z = e.z;
        out.out_vx = e.vx;
        out.out_vy = e.vy;
        out.out_vz = e.vz;
        out.out_status_flags = 0u;
        out.reserved0 = 0u;
        out.reserved1 = 0u;

        if (!isfinite(e.x) || !isfinite(e.y) || !isfinite(e.z)
            || !isfinite(e.vx) || !isfinite(e.vy) || !isfinite(e.vz)) {
            out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
            out_entities[i] = out;
            continue;
        }

        if (e.kind == GL_KIN_KIND_ARROW_IN_GROUND) {
            const int32_t bx = gl_floor_i32_f64(e.x);
            const int32_t by = gl_floor_i32_f64(e.y);
            const int32_t bz = gl_floor_i32_f64(e.z);
            if (by < world_min_y || by >= world_max_y) {
                out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
                out_entities[i] = out;
                continue;
            }
            const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
            if (gl_voxel_is_complex_or_hazard(vf) || (vf & (int32_t)GL_VOXEL_SOLID_FULL) == 0) {
                out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
                out_entities[i] = out;
                continue;
            }
            out.out_status_flags = GL_KIN_OUT_COMMIT_OK | GL_KIN_OUT_ON_GROUND;
            out_entities[i] = out;
            continue;
        }

        if (e.kind != GL_KIN_KIND_ITEM && e.kind != GL_KIN_KIND_XP_ORB) {
            out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
            out_entities[i] = out;
            continue;
        }

        const double hw = (double)e.width * 0.5;
        const double eh = (double)e.height;
        if (hw <= 0.0 || eh <= 0.0) {
            out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
            out_entities[i] = out;
            continue;
        }

        /* Defer immediately if any non-spectator player is within pickup / XP-follow radius */
        if (players != NULL && n_players > 0) {
            const double prox_sq = (e.kind == GL_KIN_KIND_XP_ORB) ? 72.25 : 7.5625;
            int32_t near_player = 0;
            for (int32_t p = 0; p < n_players; p++) {
                if ((players[p].flags & GL_PLAYER_FLAG_TARGETABLE) == 0u) {
                    continue;
                }
                const double pdx = players[p].x - e.x;
                const double pdy = players[p].y - e.y;
                const double pdz = players[p].z - e.z;
                if (pdx * pdx + pdy * pdy + pdz * pdz <= prox_sq) {
                    near_player = 1;
                    break;
                }
            }
            if (near_player) {
                out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
                out_entities[i] = out;
                continue;
            }
        }

        /* Verify current AABB + support band has zero fluids, hazards, special blocks (ice/slime/hopper),
         * unmapped sections, or embedded solid-block penetration (noPhysics / unstuckIfPossible). */
        const int32_t bx0 = gl_floor_i32_f64(e.x - hw);
        const int32_t bx1 = gl_floor_i32_f64(e.x + hw);
        const int32_t by0 = gl_floor_i32_f64(e.y - 0.05);
        const int32_t by1 = gl_floor_i32_f64(e.y + eh);
        const int32_t bz0 = gl_floor_i32_f64(e.z - hw);
        const int32_t bz1 = gl_floor_i32_f64(e.z + hw);
        int32_t defer = 0;
        if (by0 < world_min_y || by1 >= world_max_y) {
            defer = 1;
        } else {
            const int32_t ix0 = gl_floor_i32_f64(e.x - hw + 1e-5);
            const int32_t ix1 = gl_floor_i32_f64(e.x + hw - 1e-5);
            const int32_t iy0 = gl_floor_i32_f64(e.y + 1e-5);
            const int32_t iy1 = gl_floor_i32_f64(e.y + eh - 1e-5);
            const int32_t iz0 = gl_floor_i32_f64(e.z - hw + 1e-5);
            const int32_t iz1 = gl_floor_i32_f64(e.z + hw - 1e-5);
            for (int32_t by = by0; by <= by1 && !defer; by++) {
                for (int32_t bz = bz0; bz <= bz1 && !defer; bz++) {
                    for (int32_t bx = bx0; bx <= bx1; bx++) {
                        const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
                        if (gl_voxel_is_complex_or_hazard(vf)) {
                            defer = 1;
                            break;
                        }
                        if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0
                            && bx >= ix0 && bx <= ix1 && by >= iy0 && by <= iy1 && bz >= iz0 && bz <= iz1) {
                            defer = 1;
                            break;
                        }
                    }
                }
            }
        }
        if (defer) {
            out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
            out_entities[i] = out;
            continue;
        }

        /* Resting ItemEntity fast-path: (tickCount + id) % 4 != 0 on clean solid full floor */
        if (e.kind == GL_KIN_KIND_ITEM && (e.flags & GL_KIN_FLAG_STATIONARY_ITEM) != 0u) {
            const int32_t sup_y = gl_floor_i32_f64(e.y - 0.05);
            const int32_t sx0 = gl_floor_i32_f64(e.x - hw + 1e-5);
            const int32_t sx1 = gl_floor_i32_f64(e.x + hw - 1e-5);
            const int32_t sz0 = gl_floor_i32_f64(e.z - hw + 1e-5);
            const int32_t sz1 = gl_floor_i32_f64(e.z + hw - 1e-5);
            int32_t supported = 0;
            for (int32_t bz = sz0; bz <= sz1 && !supported; bz++) {
                for (int32_t bx = sx0; bx <= sx1; bx++) {
                    const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, sup_y, bz);
                    if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                        supported = 1;
                        break;
                    }
                }
            }
            if (!supported) {
                out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
                out_entities[i] = out;
                continue;
            }
            out.out_vy = e.vy - e.gravity;
            out.out_status_flags = GL_KIN_OUT_COMMIT_OK | GL_KIN_OUT_ON_GROUND;
            out_entities[i] = out;
            continue;
        }

        /* Moving / falling ItemEntity or ExperienceOrb: exact vanilla gravity + Y/X/Z full-cube sweep */
        float vx = e.vx;
        float vy = e.vy - e.gravity;
        float vz = e.vz;
        const float fall_speed = vy;

        double nx = e.x;
        double ny = e.y + (double)vy;
        double nz = e.z;
        int32_t new_on_ground = 0;
        int32_t vert_below = 0;

        /* Y sweep */
        {
            const double min_y = (ny < e.y ? ny : e.y);
            const double max_y = (ny > e.y ? ny : e.y) + eh;
            const int32_t y0 = gl_floor_i32_f64(min_y);
            const int32_t y1 = gl_floor_i32_f64(max_y - 1e-5);
            if (y0 < world_min_y || y1 >= world_max_y) {
                defer = 1;
            } else {
                const int32_t x0 = gl_floor_i32_f64(e.x - hw + 1e-5);
                const int32_t x1 = gl_floor_i32_f64(e.x + hw - 1e-5);
                const int32_t z0 = gl_floor_i32_f64(e.z - hw + 1e-5);
                const int32_t z1 = gl_floor_i32_f64(e.z + hw - 1e-5);
                int32_t hit_y = 0;
                int32_t clamp_by = 0;
                for (int32_t by = y0; by <= y1 && !defer; by++) {
                    for (int32_t bz = z0; bz <= z1 && !defer; bz++) {
                        for (int32_t bx = x0; bx <= x1; bx++) {
                            const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
                            if (gl_voxel_is_complex_or_hazard(vf)) {
                                defer = 1;
                                break;
                            }
                            if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                                gl_update_axis_clamp(&hit_y, &clamp_by, by, vy);
                            }
                        }
                    }
                }
                if (!defer && hit_y) {
                    if (vy < 0.0f) {
                        ny = (double)(clamp_by + 1);
                        vy = 0.0f;
                        new_on_ground = 1;
                        vert_below = 1;
                    } else if (vy > 0.0f) {
                        ny = (double)clamp_by - eh - 1e-5;
                        vy = 0.0f;
                    }
                }
            }
        }
        if (defer) {
            out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
            out_entities[i] = out;
            continue;
        }

        /* X sweep */
        if (vx != 0.0f) {
            const double target_x = nx + (double)vx;
            const double min_x = (target_x < nx ? target_x : nx) - hw + 1e-5;
            const double max_x = (target_x > nx ? target_x : nx) + hw - 1e-5;
            const int32_t x0 = gl_floor_i32_f64(min_x);
            const int32_t x1 = gl_floor_i32_f64(max_x);
            const int32_t y0 = gl_floor_i32_f64(ny + 1e-5);
            const int32_t y1 = gl_floor_i32_f64(ny + eh - 1e-5);
            const int32_t z0 = gl_floor_i32_f64(nz - hw + 1e-5);
            const int32_t z1 = gl_floor_i32_f64(nz + hw - 1e-5);
            int32_t hit_x = 0;
            int32_t clamp_bx = 0;
            if (y0 < world_min_y || y1 >= world_max_y) {
                defer = 1;
            } else {
                for (int32_t by = y0; by <= y1 && !defer; by++) {
                    for (int32_t bz = z0; bz <= z1 && !defer; bz++) {
                        for (int32_t bx = x0; bx <= x1; bx++) {
                            const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
                            if (gl_voxel_is_complex_or_hazard(vf)) {
                                defer = 1;
                                break;
                            }
                            if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                                gl_update_axis_clamp(&hit_x, &clamp_bx, bx, vx);
                            }
                        }
                    }
                }
            }
            if (defer) {
                out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
                out_entities[i] = out;
                continue;
            }
            if (hit_x) {
                if (vx > 0.0f) {
                    const double clamped = (double)clamp_bx - hw - 1e-5;
                    if (clamped > nx) nx = clamped;
                } else {
                    const double clamped = (double)(clamp_bx + 1) + hw + 1e-5;
                    if (clamped < nx) nx = clamped;
                }
                vx = 0.0f;
            } else {
                nx = target_x;
            }
        }

        /* Z sweep */
        if (vz != 0.0f) {
            const double target_z = nz + (double)vz;
            const double min_z = (target_z < nz ? target_z : nz) - hw + 1e-5;
            const double max_z = (target_z > nz ? target_z : nz) + hw - 1e-5;
            const int32_t x0 = gl_floor_i32_f64(nx - hw + 1e-5);
            const int32_t x1 = gl_floor_i32_f64(nx + hw - 1e-5);
            const int32_t y0 = gl_floor_i32_f64(ny + 1e-5);
            const int32_t y1 = gl_floor_i32_f64(ny + eh - 1e-5);
            const int32_t z0 = gl_floor_i32_f64(min_z);
            const int32_t z1 = gl_floor_i32_f64(max_z);
            int32_t hit_z = 0;
            int32_t clamp_bz = 0;
            if (y0 < world_min_y || y1 >= world_max_y) {
                defer = 1;
            } else {
                for (int32_t by = y0; by <= y1 && !defer; by++) {
                    for (int32_t bz = z0; bz <= z1 && !defer; bz++) {
                        for (int32_t bx = x0; bx <= x1; bx++) {
                            const int32_t vf = gl_sparse_sample_voxel_flags(sparse_grid, bx, by, bz);
                            if (gl_voxel_is_complex_or_hazard(vf)) {
                                defer = 1;
                                break;
                            }
                            if ((vf & (int32_t)GL_VOXEL_SOLID_FULL) != 0) {
                                gl_update_axis_clamp(&hit_z, &clamp_bz, bz, vz);
                            }
                        }
                    }
                }
            }
            if (defer) {
                out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
                out_entities[i] = out;
                continue;
            }
            if (hit_z) {
                if (vz > 0.0f) {
                    const double clamped = (double)clamp_bz - hw - 1e-5;
                    if (clamped > nz) nz = clamped;
                } else {
                    const double clamped = (double)(clamp_bz + 1) + hw + 1e-5;
                    if (clamped < nz) nz = clamped;
                }
                vz = 0.0f;
            } else {
                nz = target_z;
            }
        }

        /* Verify destination support block below is not ice/slime/hazard/unmapped before committing */
        if (new_on_ground) {
            const int32_t sup_y = gl_floor_i32_f64(ny - 0.500001);
            if (sup_y < world_min_y || sup_y >= world_max_y) {
                out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
                out_entities[i] = out;
                continue;
            }
            const int32_t vf_sup = gl_sparse_sample_voxel_flags(
                sparse_grid, gl_floor_i32_f64(nx), sup_y, gl_floor_i32_f64(nz));
            if (gl_voxel_is_complex_or_hazard(vf_sup)) {
                out.out_status_flags = GL_KIN_OUT_DEFER_TO_SERIAL;
                out_entities[i] = out;
                continue;
            }
        }

        /* Vanilla drag & ground bounce */
        if (e.kind == GL_KIN_KIND_ITEM) {
            const float ground_friction = new_on_ground ? (e.air_drag * 0.6f) : e.air_drag;
            vx *= ground_friction;
            vy *= e.air_drag;
            vz *= ground_friction;
            if (new_on_ground && vy < 0.0f) {
                vy *= -0.5f;
            }
        } else {
            const float friction = new_on_ground ? (e.air_drag * 0.6f) : e.air_drag;
            vx *= friction;
            vy *= friction;
            vz *= friction;
            if (vert_below && fall_speed < -e.gravity) {
                vy = -fall_speed * 0.4f;
            }
        }

        uint32_t status = GL_KIN_OUT_COMMIT_OK;
        if (new_on_ground) {
            status |= GL_KIN_OUT_ON_GROUND;
        }
        if (vert_below) {
            status |= GL_KIN_OUT_VERTICAL_BELOW;
        }
        if (((gl_floor_i32_f64(nx) >> 4) != (gl_floor_i32_f64(e.x) >> 4))
            || ((gl_floor_i32_f64(nz) >> 4) != (gl_floor_i32_f64(e.z) >> 4))) {
            status |= GL_KIN_OUT_CROSSED_CHUNK;
        }

        out.out_x = nx;
        out.out_y = ny;
        out.out_z = nz;
        out.out_vx = vx;
        out.out_vy = vy;
        out.out_vz = vz;
        out.out_status_flags = status;
        out_entities[i] = out;
    }

    return GL_OK;
}

/* =========================================================================
 * Runtime-loaded libdeflate zlib acceleration (goldleaf-ADR-031, S-002, S-004)
 * ========================================================================= */

typedef struct libdeflate_compressor GlLibdeflateCompressor;
typedef struct libdeflate_decompressor GlLibdeflateDecompressor;

typedef GlLibdeflateCompressor* (*gl_ld_alloc_comp_fn)(int);
typedef void (*gl_ld_free_comp_fn)(GlLibdeflateCompressor*);
typedef size_t (*gl_ld_zlib_comp_fn)(GlLibdeflateCompressor*, const void*, size_t, void*, size_t);
typedef size_t (*gl_ld_zlib_bound_fn)(GlLibdeflateCompressor*, size_t);
typedef GlLibdeflateDecompressor* (*gl_ld_alloc_decomp_fn)(void);
typedef void (*gl_ld_free_decomp_fn)(GlLibdeflateDecompressor*);
typedef int (*gl_ld_zlib_decomp_fn)(GlLibdeflateDecompressor*, const void*, size_t, void*, size_t, size_t*);

typedef struct {
    int32_t available;
    gl_ld_alloc_comp_fn alloc_comp;
    gl_ld_free_comp_fn free_comp;
    gl_ld_zlib_comp_fn zlib_comp;
    gl_ld_zlib_bound_fn zlib_bound;
    gl_ld_alloc_decomp_fn alloc_decomp;
    gl_ld_free_decomp_fn free_decomp;
    gl_ld_zlib_decomp_fn zlib_decomp;
} GlDeflateApi;

static GlDeflateApi g_deflate_api;

#if defined(_WIN32)
static INIT_ONCE g_deflate_init_once = INIT_ONCE_STATIC_INIT;

static BOOL CALLBACK gl_deflate_init_win(PINIT_ONCE once, PVOID param, PVOID* ctx) {
    (void)once; (void)param; (void)ctx;
    memset(&g_deflate_api, 0, sizeof(g_deflate_api));
    HMODULE mod = LoadLibraryA("libdeflate.dll");
    if (mod == NULL) {
        mod = LoadLibraryA("deflate.dll");
    }
    if (mod == NULL) {
        return TRUE;
    }
    FARPROC p_ac = GetProcAddress(mod, "libdeflate_alloc_compressor");
    FARPROC p_fc = GetProcAddress(mod, "libdeflate_free_compressor");
    FARPROC p_zc = GetProcAddress(mod, "libdeflate_zlib_compress");
    FARPROC p_zb = GetProcAddress(mod, "libdeflate_zlib_compress_bound");
    FARPROC p_ad = GetProcAddress(mod, "libdeflate_alloc_decompressor");
    FARPROC p_fd = GetProcAddress(mod, "libdeflate_free_decompressor");
    FARPROC p_zd = GetProcAddress(mod, "libdeflate_zlib_decompress");
    if (!p_ac || !p_fc || !p_zc || !p_zb || !p_ad || !p_fd || !p_zd) {
        FreeLibrary(mod);
        return TRUE;
    }
    memcpy(&g_deflate_api.alloc_comp, &p_ac, sizeof(p_ac));
    memcpy(&g_deflate_api.free_comp, &p_fc, sizeof(p_fc));
    memcpy(&g_deflate_api.zlib_comp, &p_zc, sizeof(p_zc));
    memcpy(&g_deflate_api.zlib_bound, &p_zb, sizeof(p_zb));
    memcpy(&g_deflate_api.alloc_decomp, &p_ad, sizeof(p_ad));
    memcpy(&g_deflate_api.free_decomp, &p_fd, sizeof(p_fd));
    memcpy(&g_deflate_api.zlib_decomp, &p_zd, sizeof(p_zd));
    g_deflate_api.available = 1;
    return TRUE;
}

static inline void gl_deflate_ensure_init(void) {
    InitOnceExecuteOnce(&g_deflate_init_once, gl_deflate_init_win, NULL, NULL);
}

static GlLibdeflateCompressor* gl_deflate_acquire_comp(int32_t level, int* must_free) {
    *must_free = 1;
    return g_deflate_api.alloc_comp((int)level);
}

static void gl_deflate_release_comp(GlLibdeflateCompressor* comp, int must_free) {
    if (must_free && comp != NULL) {
        g_deflate_api.free_comp(comp);
    }
}

static GlLibdeflateDecompressor* gl_deflate_acquire_decomp(int* must_free) {
    *must_free = 1;
    return g_deflate_api.alloc_decomp();
}

static void gl_deflate_release_decomp(GlLibdeflateDecompressor* decomp, int must_free) {
    if (must_free && decomp != NULL) {
        g_deflate_api.free_decomp(decomp);
    }
}
#else
typedef struct GlDeflateTlsNode {
    GlLibdeflateCompressor* comp;
    int32_t comp_level;
    GlLibdeflateDecompressor* decomp;
    struct GlDeflateTlsNode* prev;
    struct GlDeflateTlsNode* next;
} GlDeflateTlsNode;

static _Atomic int32_t g_deflate_init_once = 0;
static pthread_key_t g_deflate_tls_key;
static int g_deflate_tls_ready = 0;
static pthread_mutex_t g_deflate_list_mu = PTHREAD_MUTEX_INITIALIZER;
static GlDeflateTlsNode* g_deflate_list_head = NULL;

static void gl_deflate_free_node_unlocked(GlDeflateTlsNode* node) {
    if (node == NULL) {
        return;
    }
    if (node->comp != NULL && g_deflate_api.free_comp != NULL) {
        g_deflate_api.free_comp(node->comp);
        node->comp = NULL;
    }
    if (node->decomp != NULL && g_deflate_api.free_decomp != NULL) {
        g_deflate_api.free_decomp(node->decomp);
        node->decomp = NULL;
    }
    free(node);
}

static void gl_deflate_tls_destructor(void* ptr) {
    GlDeflateTlsNode* node = (GlDeflateTlsNode*)ptr;
    if (node == NULL) {
        return;
    }
    pthread_mutex_lock(&g_deflate_list_mu);
    if (node->prev != NULL) {
        node->prev->next = node->next;
    } else if (g_deflate_list_head == node) {
        g_deflate_list_head = node->next;
    }
    if (node->next != NULL) {
        node->next->prev = node->prev;
    }
    node->prev = NULL;
    node->next = NULL;
    pthread_mutex_unlock(&g_deflate_list_mu);
    gl_deflate_free_node_unlocked(node);
}

#if defined(__GNUC__) || defined(__clang__)
__attribute__((destructor))
#endif
static void gl_deflate_process_cleanup(void) {
    if (!g_deflate_tls_ready) {
        return;
    }
    pthread_mutex_lock(&g_deflate_list_mu);
    GlDeflateTlsNode* cur = g_deflate_list_head;
    g_deflate_list_head = NULL;
    while (cur != NULL) {
        GlDeflateTlsNode* next = cur->next;
        cur->prev = NULL;
        cur->next = NULL;
        gl_deflate_free_node_unlocked(cur);
        cur = next;
    }
    pthread_mutex_unlock(&g_deflate_list_mu);
    pthread_key_delete(g_deflate_tls_key);
    g_deflate_tls_ready = 0;
}

static void gl_deflate_init_posix(void) {
    memset(&g_deflate_api, 0, sizeof(g_deflate_api));
    static const char* const kCandidates[] = {
        "libdeflate.so.0",
        "libdeflate.so",
        "libdeflate.0.dylib",
        "libdeflate.dylib"
    };
    void* handle = NULL;
    for (size_t i = 0; i < sizeof(kCandidates) / sizeof(kCandidates[0]); i++) {
        handle = dlopen(kCandidates[i], RTLD_LAZY | RTLD_LOCAL);
        if (handle != NULL) {
            break;
        }
    }
    if (handle == NULL) {
        return;
    }
    void* p_ac = dlsym(handle, "libdeflate_alloc_compressor");
    void* p_fc = dlsym(handle, "libdeflate_free_compressor");
    void* p_zc = dlsym(handle, "libdeflate_zlib_compress");
    void* p_zb = dlsym(handle, "libdeflate_zlib_compress_bound");
    void* p_ad = dlsym(handle, "libdeflate_alloc_decompressor");
    void* p_fd = dlsym(handle, "libdeflate_free_decompressor");
    void* p_zd = dlsym(handle, "libdeflate_zlib_decompress");
    if (!p_ac || !p_fc || !p_zc || !p_zb || !p_ad || !p_fd || !p_zd) {
        dlclose(handle);
        return;
    }
    memcpy(&g_deflate_api.alloc_comp, &p_ac, sizeof(p_ac));
    memcpy(&g_deflate_api.free_comp, &p_fc, sizeof(p_fc));
    memcpy(&g_deflate_api.zlib_comp, &p_zc, sizeof(p_zc));
    memcpy(&g_deflate_api.zlib_bound, &p_zb, sizeof(p_zb));
    memcpy(&g_deflate_api.alloc_decomp, &p_ad, sizeof(p_ad));
    memcpy(&g_deflate_api.free_decomp, &p_fd, sizeof(p_fd));
    memcpy(&g_deflate_api.zlib_decomp, &p_zd, sizeof(p_zd));
    if (pthread_key_create(&g_deflate_tls_key, gl_deflate_tls_destructor) == 0) {
        g_deflate_tls_ready = 1;
    }
    g_deflate_api.available = 1;
}

static inline void gl_deflate_ensure_init(void) {
    gl_native_call_once(&g_deflate_init_once, gl_deflate_init_posix);
}

static GlDeflateTlsNode* gl_deflate_get_or_create_tls(void) {
    if (!g_deflate_tls_ready) {
        return NULL;
    }
    GlDeflateTlsNode* node = (GlDeflateTlsNode*)pthread_getspecific(g_deflate_tls_key);
    if (node != NULL) {
        return node;
    }
    node = (GlDeflateTlsNode*)calloc(1u, sizeof(GlDeflateTlsNode));
    if (node == NULL) {
        return NULL;
    }
    node->comp_level = -1;
    if (pthread_setspecific(g_deflate_tls_key, node) != 0) {
        free(node);
        return NULL;
    }
    pthread_mutex_lock(&g_deflate_list_mu);
    node->next = g_deflate_list_head;
    if (g_deflate_list_head != NULL) {
        g_deflate_list_head->prev = node;
    }
    g_deflate_list_head = node;
    pthread_mutex_unlock(&g_deflate_list_mu);
    return node;
}

static GlLibdeflateCompressor* gl_deflate_acquire_comp(int32_t level, int* must_free) {
    GlDeflateTlsNode* node = gl_deflate_get_or_create_tls();
    if (node != NULL) {
        if (node->comp == NULL || node->comp_level != level) {
            if (node->comp != NULL) {
                g_deflate_api.free_comp(node->comp);
                node->comp = NULL;
                node->comp_level = -1;
            }
            node->comp = g_deflate_api.alloc_comp((int)level);
            if (node->comp != NULL) {
                node->comp_level = level;
            }
        }
        *must_free = 0;
        return node->comp;
    }
    *must_free = 1;
    return g_deflate_api.alloc_comp((int)level);
}

static void gl_deflate_release_comp(GlLibdeflateCompressor* comp, int must_free) {
    if (must_free && comp != NULL) {
        g_deflate_api.free_comp(comp);
    }
}

static GlLibdeflateDecompressor* gl_deflate_acquire_decomp(int* must_free) {
    GlDeflateTlsNode* node = gl_deflate_get_or_create_tls();
    if (node != NULL) {
        if (node->decomp == NULL) {
            node->decomp = g_deflate_api.alloc_decomp();
        }
        *must_free = 0;
        return node->decomp;
    }
    *must_free = 1;
    return g_deflate_api.alloc_decomp();
}

static void gl_deflate_release_decomp(GlLibdeflateDecompressor* decomp, int must_free) {
    if (must_free && decomp != NULL) {
        g_deflate_api.free_decomp(decomp);
    }
}
#endif

GL_EXPORT int32_t gl_deflate_available(void) {
    gl_deflate_ensure_init();
    return g_deflate_api.available;
}

GL_EXPORT uint32_t gl_deflate_compress_bound(uint32_t src_len, int32_t level) {
    gl_deflate_ensure_init();
    if (level < 0 || level > 12) {
        return 0u;
    }
    if (g_deflate_api.available) {
        const size_t bound = g_deflate_api.zlib_bound(NULL, (size_t)src_len);
        if (bound > 0u && bound <= (size_t)UINT32_MAX) {
            return (uint32_t)bound;
        }
    }
    /* Conservative RFC 1950 zlib worst-case upper bound when libdeflate is absent. */
    const uint64_t blocks = ((uint64_t)src_len / 65535ULL) + 1ULL;
    const uint64_t conservative = (uint64_t)src_len + (blocks * 5ULL) + 18ULL;
    return conservative > (uint64_t)UINT32_MAX ? UINT32_MAX : (uint32_t)conservative;
}

GL_EXPORT int32_t gl_deflate_compress(
    const uint8_t* src,
    uint32_t src_len,
    uint8_t* dst,
    uint32_t dst_cap,
    int32_t level,
    uint32_t* out_len
) {
    if (dst == NULL || out_len == NULL || (src_len > 0u && src == NULL)) {
        return GL_ERR_NULL;
    }
    *out_len = 0u;
    if (level < 0 || level > 12) {
        return GL_ERR_INVALID_ARG;
    }
    if (dst_cap == 0u) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    gl_deflate_ensure_init();
    if (!g_deflate_api.available) {
        return GL_ERR_UNAVAILABLE;
    }
    int must_free = 0;
    GlLibdeflateCompressor* comp = gl_deflate_acquire_comp(level, &must_free);
    if (comp == NULL) {
        return GL_ERR_UNAVAILABLE;
    }
    static const uint8_t kEmpty = 0u;
    const void* in_ptr = (src_len == 0u) ? (const void*)&kEmpty : (const void*)src;
    const size_t written = g_deflate_api.zlib_comp(comp, in_ptr, (size_t)src_len, dst, (size_t)dst_cap);
    gl_deflate_release_comp(comp, must_free);
    if (written == 0u) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    if (written > (size_t)dst_cap || written > (size_t)UINT32_MAX) {
        return GL_ERR_BOUNDS;
    }
    *out_len = (uint32_t)written;
    return GL_OK;
}

GL_EXPORT int32_t gl_deflate_decompress(
    const uint8_t* src,
    uint32_t src_len,
    uint8_t* dst,
    uint32_t dst_cap,
    uint32_t* out_len
) {
    if (src == NULL || out_len == NULL || (dst_cap > 0u && dst == NULL)) {
        return GL_ERR_NULL;
    }
    *out_len = 0u;
    if (src_len == 0u) {
        return GL_ERR_CORRUPT;
    }
    gl_deflate_ensure_init();
    if (!g_deflate_api.available) {
        return GL_ERR_UNAVAILABLE;
    }
    int must_free = 0;
    GlLibdeflateDecompressor* decomp = gl_deflate_acquire_decomp(&must_free);
    if (decomp == NULL) {
        return GL_ERR_UNAVAILABLE;
    }
    static uint8_t kEmptyDst = 0u;
    void* out_ptr = (dst_cap == 0u) ? (void*)&kEmptyDst : (void*)dst;
    size_t actual_out = 0u;
    const int rc = g_deflate_api.zlib_decomp(decomp, src, (size_t)src_len, out_ptr, (size_t)dst_cap, &actual_out);
    gl_deflate_release_decomp(decomp, must_free);
    if (rc == 0) {
        if (actual_out > (size_t)dst_cap || actual_out > (size_t)UINT32_MAX) {
            return GL_ERR_BOUNDS;
        }
        *out_len = (uint32_t)actual_out;
        return GL_OK;
    }
    if (rc == 3) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    return GL_ERR_CORRUPT;
}

static uint32_t gl_probe_npu_caps_once_impl(void) {
    uint32_t caps = 0u;
#if defined(__APPLE__) && defined(__aarch64__)
    caps |= GL_INT8_CAP_COREML;
#elif defined(__linux__)
    /* Non-blocking runtime probe of optional NPU runtimes (S-002: immediately dlclose; S-004: fail-open). */
    void* xrt = dlopen("libxrt_coreutil.so.2", RTLD_LAZY | RTLD_LOCAL);
    if (xrt == NULL) {
        xrt = dlopen("libxrt_coreutil.so", RTLD_LAZY | RTLD_LOCAL);
    }
    if (xrt != NULL) {
        caps |= GL_INT8_CAP_XDNA_XRT;
        dlclose(xrt);
    }
    void* intel_npu = dlopen("libze_intel_vpu.so.1", RTLD_LAZY | RTLD_LOCAL);
    if (intel_npu == NULL) {
        intel_npu = dlopen("libze_intel_vpu.so", RTLD_LAZY | RTLD_LOCAL);
    }
    if (intel_npu != NULL) {
        caps |= GL_INT8_CAP_INTEL_NPU;
        dlclose(intel_npu);
    }
#elif defined(_WIN32)
    HMODULE xrt = LoadLibraryA("xrt_coreutil.dll");
    if (xrt != NULL) {
        caps |= GL_INT8_CAP_XDNA_XRT;
        FreeLibrary(xrt);
    }
    HMODULE intel_npu = LoadLibraryA("ze_intel_vpu.dll");
    if (intel_npu != NULL) {
        caps |= GL_INT8_CAP_INTEL_NPU;
        FreeLibrary(intel_npu);
    }
#endif
    return caps;
}

#if defined(_WIN32)
static INIT_ONCE g_npu_probe_once = INIT_ONCE_STATIC_INIT;
static volatile LONG g_npu_caps = 0;
static BOOL CALLBACK gl_npu_probe_win(PINIT_ONCE once, PVOID param, PVOID* ctx) {
    (void)once; (void)param; (void)ctx;
    InterlockedExchange(&g_npu_caps, (LONG)gl_probe_npu_caps_once_impl());
    return TRUE;
}
static uint32_t gl_get_npu_caps_cached(void) {
    InitOnceExecuteOnce(&g_npu_probe_once, gl_npu_probe_win, NULL, NULL);
    return (uint32_t)InterlockedCompareExchange(&g_npu_caps, 0, 0);
}
#else
static pthread_once_t g_npu_probe_once = PTHREAD_ONCE_INIT;
static uint32_t g_npu_caps = 0u;
static void gl_npu_probe_posix(void) {
    g_npu_caps = gl_probe_npu_caps_once_impl();
}
static uint32_t gl_get_npu_caps_cached(void) {
    pthread_once(&g_npu_probe_once, gl_npu_probe_posix);
    return g_npu_caps;
}
#endif

GL_EXPORT uint32_t gl_int8_accel_probe(void) {
    uint32_t caps = GL_INT8_CAP_SCALAR | gl_get_npu_caps_cached();
    const int32_t isa = gl_get_active_isa();
#if defined(__x86_64__) || defined(_M_X64)
    if (isa >= GL_ISA_AVX2) {
        caps |= GL_INT8_CAP_AVX2;
    }
    if (isa >= GL_ISA_AVX512) {
        caps |= GL_INT8_CAP_AVX512;
    }
    if (isa >= GL_ISA_AVX512_VNNI) {
        caps |= GL_INT8_CAP_AVX512_VNNI;
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (isa >= GL_ISA_NEON) {
        caps |= GL_INT8_CAP_NEON;
    }
    if (isa >= GL_ISA_NEON_DOTPROD) {
        caps |= GL_INT8_CAP_NEON_SDOT;
    }
#else
    (void)isa;
#endif
    return caps;
}

/* =========================================================================
 * Single-pass direct off-heap MC 26.3 wire encoder (goldleaf-ADR-045 ZCR-05)
 * ========================================================================= */

static int32_t g_wire_curve_to_yzx[4][GOLDLEAF_SECTION_VOXELS];
static uint8_t g_wire_yzx_to_octant6[GOLDLEAF_SECTION_VOXELS];

static void gl_wire_init_curves_impl(void) {
    for (int32_t yzx = 0; yzx < GOLDLEAF_SECTION_VOXELS; yzx++) {
        const int32_t x = yzx & 15;
        const int32_t z = (yzx >> 4) & 15;
        const int32_t y = (yzx >> 8) & 15;
        const int32_t octant6 = ((y >> 2) << 4) | gl_xy_to_hilbert2d_4(x >> 2, z >> 2);
        g_wire_yzx_to_octant6[yzx] = (uint8_t)octant6;

        /* Curve 0: YZX */
        g_wire_curve_to_yzx[0][yzx] = yzx;
        /* Curve 1: H3 */
        const int32_t h3 = (octant6 << 6) | ((y & 3) << 4) | gl_xy_to_hilbert2d_4(x & 3, z & 3);
        g_wire_curve_to_yzx[1][h3] = yzx;
        /* Curve 2: Y_H2 */
        const int32_t yh2 = (y << 8) | gl_xy_to_hilbert2d_16(x, z);
        g_wire_curve_to_yzx[2][yh2] = yzx;
        /* Curve 3: XZY */
        const int32_t xzy = (x << 8) | (z << 4) | y;
        g_wire_curve_to_yzx[3][xzy] = yzx;
    }
}

#if defined(_WIN32)
static INIT_ONCE g_wire_curves_once = INIT_ONCE_STATIC_INIT;
static BOOL CALLBACK gl_wire_curves_win(PINIT_ONCE once, PVOID param, PVOID* ctx) {
    (void)once; (void)param; (void)ctx;
    gl_wire_init_curves_impl();
    return TRUE;
}
static inline void gl_wire_ensure_curves(void) {
    InitOnceExecuteOnce(&g_wire_curves_once, gl_wire_curves_win, NULL, NULL);
}
#else
static pthread_once_t g_wire_curves_once = PTHREAD_ONCE_INIT;
static inline void gl_wire_ensure_curves(void) {
    pthread_once(&g_wire_curves_once, gl_wire_init_curves_impl);
}
#endif

static inline void gl_wire_acquire_fence(void) {
#if defined(_WIN32)
#if defined(_MSC_VER)
    _ReadBarrier();
#else
    __atomic_thread_fence(__ATOMIC_ACQUIRE);
#endif
#else
    atomic_thread_fence(memory_order_acquire);
#endif
}

static inline uint64_t gl_wire_bswap64(uint64_t x) {
#if defined(_MSC_VER)
    return _byteswap_uint64(x);
#elif defined(__GNUC__) || defined(__clang__)
    return __builtin_bswap64(x);
#else
    return ((x & 0x00000000000000FFULL) << 56u)
         | ((x & 0x000000000000FF00ULL) << 40u)
         | ((x & 0x0000000000FF0000ULL) << 24u)
         | ((x & 0x00000000FF000000ULL) << 8u)
         | ((x & 0x000000FF00000000ULL) >> 8u)
         | ((x & 0x0000FF0000000000ULL) >> 24u)
         | ((x & 0x00FF000000000000ULL) >> 40u)
         | ((x & 0xFF00000000000000ULL) >> 56u);
#endif
}

static inline void gl_wire_write_u64_be(uint8_t* dst, uint64_t v) {
    const uint64_t be = gl_wire_bswap64(v);
    memcpy(dst, &be, sizeof(uint64_t));
}

static inline int32_t gl_wire_write_varint(uint8_t* out, uint32_t cap, uint32_t* io_pos, int32_t val) {
    uint32_t u = (uint32_t)val;
    uint32_t p = *io_pos;
    while ((u & ~0x7Fu) != 0u) {
        if (p >= cap) {
            return GL_ERR_OUTPUT_TOO_SMALL;
        }
        out[p++] = (uint8_t)((u & 0x7Fu) | 0x80u);
        u >>= 7u;
    }
    if (p >= cap) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    out[p++] = (uint8_t)u;
    *io_pos = p;
    return GL_OK;
}

static inline int32_t gl_wire_ceil_log2_indirect(int32_t pal_len) {
    int32_t bits = 4;
    int32_t cap = 16;
    while (cap < pal_len && bits < 8) {
        cap <<= 1;
        bits++;
    }
    return bits;
}

static void gl_wire_bswap_clamp_flat4_scalar(const uint8_t* src2048, uint8_t* dst2048, int32_t pal_len) {
    if (pal_len >= 16) {
        for (int32_t i = 0; i < 2048; i += 8) {
            uint64_t w;
            memcpy(&w, src2048 + i, sizeof(uint64_t));
            gl_wire_write_u64_be(dst2048 + i, w);
        }
        return;
    }
    for (int32_t i = 0; i < 2048; i += 8) {
        uint8_t tmp[8];
        for (int32_t k = 0; k < 8; k++) {
            const uint8_t b = src2048[i + k];
            const uint8_t lo = (uint8_t)(b & 0x0Fu);
            const uint8_t hi = (uint8_t)(b >> 4u);
            tmp[7 - k] = (uint8_t)((lo < (uint8_t)pal_len ? lo : 0u)
                | ((hi < (uint8_t)pal_len ? hi : 0u) << 4u));
        }
        memcpy(dst2048 + i, tmp, 8u);
    }
}

static void gl_wire_bswap_clamp_flat8_scalar(const uint8_t* src4096, uint8_t* dst4096, int32_t pal_len) {
    if (pal_len >= 256) {
        for (int32_t i = 0; i < 4096; i += 8) {
            uint64_t w;
            memcpy(&w, src4096 + i, sizeof(uint64_t));
            gl_wire_write_u64_be(dst4096 + i, w);
        }
        return;
    }
    for (int32_t i = 0; i < 4096; i += 8) {
        uint8_t tmp[8];
        for (int32_t k = 0; k < 8; k++) {
            const uint8_t b = src4096[i + k];
            tmp[7 - k] = (b < (uint8_t)pal_len) ? b : 0u;
        }
        memcpy(dst4096 + i, tmp, 8u);
    }
}

static void gl_wire_spread_flat1to4_scalar(const uint8_t* src512, uint8_t* dst2048) {
    static const uint8_t kLut[4] = { 0x00u, 0x01u, 0x10u, 0x11u };
    for (int32_t i = 0; i < 512; i += 2) {
        const uint8_t b0 = src512[i];
        const uint8_t b1 = src512[i + 1];
        uint8_t* o = dst2048 + (i << 2);
        o[7] = kLut[b0 & 3u];
        o[6] = kLut[(b0 >> 2u) & 3u];
        o[5] = kLut[(b0 >> 4u) & 3u];
        o[4] = kLut[(b0 >> 6u) & 3u];
        o[3] = kLut[b1 & 3u];
        o[2] = kLut[(b1 >> 2u) & 3u];
        o[1] = kLut[(b1 >> 4u) & 3u];
        o[0] = kLut[(b1 >> 6u) & 3u];
    }
}

static void gl_wire_spread_flat2to4_scalar(const uint8_t* src1024, uint8_t* dst2048, int32_t pal_len) {
    uint8_t lut[16];
    for (int32_t k = 0; k < 16; k++) {
        const int32_t v0 = k & 3;
        const int32_t v1 = (k >> 2) & 3;
        lut[k] = (uint8_t)((v0 < pal_len ? v0 : 0) | ((v1 < pal_len ? v1 : 0) << 4));
    }
    for (int32_t i = 0; i < 1024; i += 4) {
        const uint8_t b0 = src1024[i];
        const uint8_t b1 = src1024[i + 1];
        const uint8_t b2 = src1024[i + 2];
        const uint8_t b3 = src1024[i + 3];
        uint8_t* o = dst2048 + (i << 1);
        o[7] = lut[b0 & 15u];
        o[6] = lut[b0 >> 4u];
        o[5] = lut[b1 & 15u];
        o[4] = lut[b1 >> 4u];
        o[3] = lut[b2 & 15u];
        o[2] = lut[b2 >> 4u];
        o[1] = lut[b3 & 15u];
        o[0] = lut[b3 >> 4u];
    }
}

static inline int32_t gl_wire_halo_face_bit(const uint64_t* halo24, int32_t face, int32_t bit_idx) {
    const uint64_t word = halo24[(size_t)(face * 4) + (size_t)(bit_idx >> 6)];
    return ((word >> (uint32_t)(bit_idx & 63)) & 1ULL) != 0ULL ? 1 : 0;
}

static int32_t gl_wire_antixray_with_halo192(
    const int32_t* src_ids,
    int32_t* dst_ids,
    uint8_t antixray_mode,
    uint64_t octree_mask64,
    const uint8_t* hidden_ore_mask,
    int32_t hidden_mask_len,
    const uint8_t* opaque_mask,
    int32_t opaque_mask_len,
    const int32_t* repl_ids,
    int32_t repl_len,
    const uint64_t* halo24
) {
    if (opaque_mask == NULL || repl_ids == NULL || halo24 == NULL) {
        return GL_ERR_NULL;
    }
    if (opaque_mask_len <= 0 || repl_len <= 0) {
        return GL_ERR_INVALID_ARG;
    }
    if (antixray_mode == GL_WIRE_AX_MODE1 && (hidden_ore_mask == NULL || hidden_mask_len <= 0)) {
        return GL_ERR_INVALID_ARG;
    }

    memcpy(dst_ids, src_ids, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
    if (octree_mask64 == 0ULL) {
        return GL_OK;
    }

    /* Precompute 16x16 opaque bitplane once in L1. */
    uint16_t opq[16][16];
    for (int32_t y = 0; y < 16; y++) {
        for (int32_t z = 0; z < 16; z++) {
            uint16_t row_bits = 0u;
            const int32_t base = (y << 8) | (z << 4);
            for (int32_t x = 0; x < 16; x++) {
                const int32_t id = src_ids[base | x];
                if ((uint32_t)id < (uint32_t)opaque_mask_len && opaque_mask[id] != 0u) {
                    row_bits |= (uint16_t)(1u << (uint32_t)x);
                }
            }
            opq[y][z] = row_bits;
        }
    }

    const int32_t repl0 = repl_ids[0];
    int32_t repl_cursor = 0;

    for (int32_t y = 0; y < 16; y++) {
        const uint32_t oct_y = (uint32_t)((y >> 2) << 4);
        for (int32_t z = 0; z < 16; z++) {
            const uint32_t oct_yz = oct_y | (uint32_t)((z >> 2) << 2);
            const uint32_t row_oct = (uint32_t)((octree_mask64 >> oct_yz) & 0xFu);
            if (row_oct == 0u) {
                continue;
            }
            const int32_t row_base = (y << 8) | (z << 4);
            const uint16_t r_cur = opq[y][z];
            const uint16_t r_ym = (y > 0) ? opq[y - 1][z] : 0u;
            const uint16_t r_yp = (y < 15) ? opq[y + 1][z] : 0u;
            const uint16_t r_zm = (z > 0) ? opq[y][z - 1] : 0u;
            const uint16_t r_zp = (z < 15) ? opq[y][z + 1] : 0u;

            for (int32_t x = 0; x < 16; x++) {
                if (((row_oct >> (uint32_t)(x >> 2)) & 1u) == 0u) {
                    continue;
                }
                const int32_t idx = row_base | x;
                const int32_t id = src_ids[idx];
                if (antixray_mode == GL_WIRE_AX_MODE1) {
                    if ((uint32_t)id >= (uint32_t)hidden_mask_len || hidden_ore_mask[id] == 0u) {
                        continue;
                    }
                } else {
                    if ((r_cur & (uint16_t)(1u << (uint32_t)x)) == 0u) {
                        continue;
                    }
                }

                const int32_t n_xm = (x > 0) ? (((r_cur >> (uint32_t)(x - 1)) & 1u) != 0u) : gl_wire_halo_face_bit(halo24, 0, (y << 4) | z);
                if (!n_xm) continue;
                const int32_t n_xp = (x < 15) ? (((r_cur >> (uint32_t)(x + 1)) & 1u) != 0u) : gl_wire_halo_face_bit(halo24, 1, (y << 4) | z);
                if (!n_xp) continue;
                const int32_t n_ym = (y > 0) ? (((r_ym >> (uint32_t)x) & 1u) != 0u) : gl_wire_halo_face_bit(halo24, 2, (z << 4) | x);
                if (!n_ym) continue;
                const int32_t n_yp = (y < 15) ? (((r_yp >> (uint32_t)x) & 1u) != 0u) : gl_wire_halo_face_bit(halo24, 3, (z << 4) | x);
                if (!n_yp) continue;
                const int32_t n_zm = (z > 0) ? (((r_zm >> (uint32_t)x) & 1u) != 0u) : gl_wire_halo_face_bit(halo24, 4, (y << 4) | x);
                if (!n_zm) continue;
                const int32_t n_zp = (z < 15) ? (((r_zp >> (uint32_t)x) & 1u) != 0u) : gl_wire_halo_face_bit(halo24, 5, (y << 4) | x);
                if (!n_zp) continue;

                if (antixray_mode == GL_WIRE_AX_MODE1) {
                    dst_ids[idx] = repl0;
                } else {
                    dst_ids[idx] = repl_ids[repl_cursor];
                    repl_cursor++;
                    if (repl_cursor >= repl_len) {
                        repl_cursor = 0;
                    }
                }
            }
        }
    }
    return GL_OK;
}

static int32_t gl_wire_pack_ints_be(
    const int32_t* values4096,
    int32_t bits,
    uint8_t* out,
    uint32_t cap,
    uint32_t* io_pos
) {
    if (bits < 1 || bits > 32) {
        return GL_ERR_INVALID_ARG;
    }
    const int32_t entries_per_long = 64 / bits;
    const int32_t num_longs = (GOLDLEAF_SECTION_VOXELS + entries_per_long - 1) / entries_per_long;
    const uint32_t needed = (uint32_t)num_longs * 8u;
    if (*io_pos > cap || needed > cap - *io_pos) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    const uint64_t val_mask = (bits >= 32) ? 0xFFFFFFFFULL : ((1ULL << (uint32_t)bits) - 1ULL);
    uint8_t* dst = out + *io_pos;
    int32_t idx = 0;
    for (int32_t w = 0; w < num_longs; w++) {
        uint64_t word = 0ULL;
        uint32_t shift = 0u;
        for (int32_t e = 0; e < entries_per_long && idx < GOLDLEAF_SECTION_VOXELS; e++, idx++) {
            word |= (((uint64_t)(uint32_t)values4096[idx]) & val_mask) << shift;
            shift += (uint32_t)bits;
        }
        gl_wire_write_u64_be(dst + ((size_t)w << 3u), word);
    }
    *io_pos += needed;
    return GL_OK;
}

static int32_t gl_wire_emit_deduped_runtime_ids(
    const int32_t* runtime_ids4096,
    uint32_t global_bits,
    uint8_t* out,
    uint32_t cap,
    uint32_t* io_pos
) {
    /* Open-addressed 512-slot stack table for O(1) first-appearance distinct palette deduplication. */
    int32_t hash_key[512];
    int16_t hash_ord[512];
    int32_t distinct_ids[256];
    int32_t ordinals[GOLDLEAF_SECTION_VOXELS];
    memset(hash_ord, 0xFF, sizeof(hash_ord));

    int32_t distinct_len = 0;
    int32_t overflow = 0;
    int32_t last_id = runtime_ids4096[0] ^ 1;
    int32_t last_ord = 0;

    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        const int32_t id = runtime_ids4096[i];
        if (id == last_id) {
            ordinals[i] = last_ord;
            continue;
        }
        uint32_t slot = (((uint32_t)id) * 0x9E3779B9u) >> 23u;
        int32_t found = -1;
        for (int32_t p = 0; p < 512; p++) {
            const int16_t ord = hash_ord[slot];
            if (ord < 0) {
                break;
            }
            if (hash_key[slot] == id) {
                found = (int32_t)ord;
                break;
            }
            slot = (slot + 1u) & 511u;
        }
        if (found < 0) {
            if (distinct_len >= 256) {
                overflow = 1;
                break;
            }
            found = distinct_len++;
            distinct_ids[found] = id;
            hash_key[slot] = id;
            hash_ord[slot] = (int16_t)found;
        }
        last_id = id;
        last_ord = found;
        ordinals[i] = found;
    }

    if (!overflow) {
        if (distinct_len == 1) {
            if (*io_pos >= cap) {
                return GL_ERR_OUTPUT_TOO_SMALL;
            }
            out[(*io_pos)++] = 0u;
            return gl_wire_write_varint(out, cap, io_pos, distinct_ids[0]);
        }
        const int32_t bits = gl_wire_ceil_log2_indirect(distinct_len);
        if (*io_pos >= cap) {
            return GL_ERR_OUTPUT_TOO_SMALL;
        }
        out[(*io_pos)++] = (uint8_t)bits;
        int32_t rc = gl_wire_write_varint(out, cap, io_pos, distinct_len);
        if (rc != GL_OK) return rc;
        for (int32_t k = 0; k < distinct_len; k++) {
            rc = gl_wire_write_varint(out, cap, io_pos, distinct_ids[k]);
            if (rc != GL_OK) return rc;
        }
        return gl_wire_pack_ints_be(ordinals, bits, out, cap, io_pos);
    }

    /* GlobalPalette overflow (> 256 distinct states in section). */
    if (global_bits < 1u || global_bits > 32u) {
        return GL_ERR_INVALID_ARG;
    }
    if (*io_pos >= cap) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    out[(*io_pos)++] = (uint8_t)global_bits;
    return gl_wire_pack_ints_be(runtime_ids4096, (int32_t)global_bits, out, cap, io_pos);
}

static int32_t gl_wire_encode_one_section(
    const GlWireSectionDesc* d,
    uint8_t* out,
    uint32_t cap,
    uint32_t* io_pos,
    int32_t active_isa
) {
    if (d->biome_len > 0u && d->biome_bytes_ptr == NULL) {
        return GL_ERR_NULL;
    }
    if (*io_pos > cap || 4u > cap - *io_pos) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }
    out[(*io_pos)++] = (uint8_t)(d->non_empty_count >> 8u);
    out[(*io_pos)++] = (uint8_t)(d->non_empty_count & 0xFFu);
    out[(*io_pos)++] = (uint8_t)(d->fluid_count >> 8u);
    out[(*io_pos)++] = (uint8_t)(d->fluid_count & 0xFFu);

    const int32_t has_dirty = (d->dirty_entries != NULL && d->dirty_slot_cap > 0u) ? 1 : 0;
    const uint8_t ax_mode = d->antixray_mode;
    if (ax_mode > GL_WIRE_AX_MODE2) {
        return GL_ERR_INVALID_ARG;
    }

    /* Fast Path 1: UNIFORM or clean single-entry section (SingleValuePalette, bits = 0). */
    if (!has_dirty && ax_mode == GL_WIRE_AX_NONE) {
        if (d->mode == GL_WIRE_SEC_UNIFORM) {
            if (*io_pos >= cap) return GL_ERR_OUTPUT_TOO_SMALL;
            out[(*io_pos)++] = 0u;
            const int32_t rc = gl_wire_write_varint(out, cap, io_pos, d->uniform_state_id);
            if (rc != GL_OK) return rc;
            goto append_biomes;
        }
        if (d->pal_len == 1u && d->mode != GL_WIRE_SEC_HOT_LONGS) {
            if (d->palette_ids == NULL) return GL_ERR_NULL;
            if (*io_pos >= cap) return GL_ERR_OUTPUT_TOO_SMALL;
            out[(*io_pos)++] = 0u;
            const int32_t rc = gl_wire_write_varint(out, cap, io_pos, d->palette_ids[0]);
            if (rc != GL_OK) return rc;
            goto append_biomes;
        }
    }

    /* Fast Path 2: Clean HOT_LONGS pass-through (exact PalettedContainer#write byte parity). */
    if (d->mode == GL_WIRE_SEC_HOT_LONGS && !has_dirty && ax_mode == GL_WIRE_AX_NONE) {
        const int32_t bits = (int32_t)d->bits_or_curve;
        if (bits < 1 || bits > 32) return GL_ERR_INVALID_ARG;
        if (d->payload_ptr == NULL) return GL_ERR_NULL;
        const int32_t entries_per_long = 64 / bits;
        const int32_t num_longs = (GOLDLEAF_SECTION_VOXELS + entries_per_long - 1) / entries_per_long;
        const uint32_t data_bytes = (uint32_t)num_longs * 8u;
        if (d->payload_len < data_bytes) return GL_ERR_BOUNDS;
        if (*io_pos >= cap) return GL_ERR_OUTPUT_TOO_SMALL;
        out[(*io_pos)++] = (uint8_t)bits;
        if (d->pal_len > 0u) {
            if (d->palette_ids == NULL || d->pal_len > 256u) return GL_ERR_INVALID_ARG;
            int32_t rc = gl_wire_write_varint(out, cap, io_pos, (int32_t)d->pal_len);
            if (rc != GL_OK) return rc;
            for (uint16_t k = 0u; k < d->pal_len; k++) {
                rc = gl_wire_write_varint(out, cap, io_pos, d->palette_ids[k]);
                if (rc != GL_OK) return rc;
            }
        }
        if (*io_pos > cap || data_bytes > cap - *io_pos) return GL_ERR_OUTPUT_TOO_SMALL;
        uint8_t* dst = out + *io_pos;
        for (int32_t w = 0; w < num_longs; w++) {
            uint64_t lw;
            memcpy(&lw, d->payload_ptr + ((size_t)w << 3u), sizeof(uint64_t));
            gl_wire_write_u64_be(dst + ((size_t)w << 3u), lw);
        }
        *io_pos += data_bytes;
        goto append_biomes;
    }

    /* Fast Path 3: Clean non-Anti-Xray FLAT_BITPACK zero-unpack SIMD paths (1, 2, 4, 8 bit). */
    if (d->mode == GL_WIRE_SEC_FLAT_BITPACK && !has_dirty && ax_mode == GL_WIRE_AX_NONE) {
        const int32_t fb = (int32_t)d->bits_or_curve;
        const int32_t pal_len = (int32_t)d->pal_len;
        if (fb < 1 || fb > 12 || pal_len < 2) return GL_ERR_INVALID_ARG;
        if (d->payload_ptr == NULL || d->palette_ids == NULL) return GL_ERR_NULL;
        const uint32_t req_bytes = (uint32_t)((GOLDLEAF_SECTION_VOXELS * fb + 7) >> 3);
        if (d->payload_len < req_bytes) return GL_ERR_BOUNDS;

        if ((fb == 4 && pal_len <= 16)
            || (fb == 8 && pal_len >= 129 && pal_len <= 256)
            || (fb == 1 && pal_len == 2)
            || (fb == 2 && pal_len <= 4)) {
            const int32_t wire_bits = (fb == 8) ? 8 : 4;
            const uint32_t wire_bytes = (fb == 8) ? 4096u : 2048u;
            if (*io_pos >= cap) return GL_ERR_OUTPUT_TOO_SMALL;
            out[(*io_pos)++] = (uint8_t)wire_bits;
            int32_t rc = gl_wire_write_varint(out, cap, io_pos, pal_len);
            if (rc != GL_OK) return rc;
            for (int32_t k = 0; k < pal_len; k++) {
                rc = gl_wire_write_varint(out, cap, io_pos, d->palette_ids[k]);
                if (rc != GL_OK) return rc;
            }
            if (*io_pos > cap || wire_bytes > cap - *io_pos) return GL_ERR_OUTPUT_TOO_SMALL;
            uint8_t* dst = out + *io_pos;
            if (fb == 4) {
#if defined(__x86_64__) || defined(_M_X64)
                if (active_isa >= GL_ISA_AVX512) {
                    gl_wire_bswap_clamp_flat4_avx512(d->payload_ptr, dst, pal_len);
                } else if (active_isa >= GL_ISA_AVX2) {
                    gl_wire_bswap_clamp_flat4_avx2(d->payload_ptr, dst, pal_len);
                } else {
                    gl_wire_bswap_clamp_flat4_scalar(d->payload_ptr, dst, pal_len);
                }
#elif defined(__aarch64__) || defined(_M_ARM64)
                if (active_isa >= GL_ISA_NEON) {
                    gl_wire_bswap_clamp_flat4_neon(d->payload_ptr, dst, pal_len);
                } else {
                    gl_wire_bswap_clamp_flat4_scalar(d->payload_ptr, dst, pal_len);
                }
#else
                (void)active_isa;
                gl_wire_bswap_clamp_flat4_scalar(d->payload_ptr, dst, pal_len);
#endif
            } else if (fb == 8) {
#if defined(__x86_64__) || defined(_M_X64)
                if (active_isa >= GL_ISA_AVX512) {
                    gl_wire_bswap_clamp_flat8_avx512(d->payload_ptr, dst, pal_len);
                } else if (active_isa >= GL_ISA_AVX2) {
                    gl_wire_bswap_clamp_flat8_avx2(d->payload_ptr, dst, pal_len);
                } else {
                    gl_wire_bswap_clamp_flat8_scalar(d->payload_ptr, dst, pal_len);
                }
#elif defined(__aarch64__) || defined(_M_ARM64)
                if (active_isa >= GL_ISA_NEON) {
                    gl_wire_bswap_clamp_flat8_neon(d->payload_ptr, dst, pal_len);
                } else {
                    gl_wire_bswap_clamp_flat8_scalar(d->payload_ptr, dst, pal_len);
                }
#else
                gl_wire_bswap_clamp_flat8_scalar(d->payload_ptr, dst, pal_len);
#endif
            } else if (fb == 1) {
#if defined(__x86_64__) || defined(_M_X64)
                if (active_isa >= GL_ISA_AVX512) {
                    gl_wire_spread_flat1to4_avx512(d->payload_ptr, dst);
                } else if (active_isa >= GL_ISA_AVX2) {
                    gl_wire_spread_flat1to4_avx2(d->payload_ptr, dst);
                } else {
                    gl_wire_spread_flat1to4_scalar(d->payload_ptr, dst);
                }
#elif defined(__aarch64__) || defined(_M_ARM64)
                if (active_isa >= GL_ISA_NEON) {
                    gl_wire_spread_flat1to4_neon(d->payload_ptr, dst);
                } else {
                    gl_wire_spread_flat1to4_scalar(d->payload_ptr, dst);
                }
#else
                gl_wire_spread_flat1to4_scalar(d->payload_ptr, dst);
#endif
            } else { /* fb == 2 */
#if defined(__x86_64__) || defined(_M_X64)
                if (active_isa >= GL_ISA_AVX512) {
                    gl_wire_spread_flat2to4_avx512(d->payload_ptr, dst, pal_len);
                } else if (active_isa >= GL_ISA_AVX2) {
                    gl_wire_spread_flat2to4_avx2(d->payload_ptr, dst, pal_len);
                } else {
                    gl_wire_spread_flat2to4_scalar(d->payload_ptr, dst, pal_len);
                }
#elif defined(__aarch64__) || defined(_M_ARM64)
                if (active_isa >= GL_ISA_NEON) {
                    gl_wire_spread_flat2to4_neon(d->payload_ptr, dst, pal_len);
                } else {
                    gl_wire_spread_flat2to4_scalar(d->payload_ptr, dst, pal_len);
                }
#else
                gl_wire_spread_flat2to4_scalar(d->payload_ptr, dst, pal_len);
#endif
            }
            *io_pos += wire_bytes;
            goto append_biomes;
        }
    }

    /* General L1-scratch path: DELTA_ROARING, non-fast FLAT_BITPACK, dirty, or Anti-Xray Mode 1/2. */
    {
        int32_t scratch_ids[GOLDLEAF_SECTION_VOXELS];
        int32_t scratch_ax[GOLDLEAF_SECTION_VOXELS];
        int32_t unpacked_as_ordinals = 0;

        if (d->mode == GL_WIRE_SEC_UNIFORM) {
            for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
                scratch_ids[i] = d->uniform_state_id;
            }
        } else if (d->mode == GL_WIRE_SEC_FLAT_BITPACK) {
            if (d->payload_ptr == NULL || d->palette_ids == NULL) return GL_ERR_NULL;
            const int32_t fb = (int32_t)d->bits_or_curve;
            const int32_t pal_len = (int32_t)d->pal_len;
            if (fb < 1 || fb > 12 || pal_len < 1) return GL_ERR_INVALID_ARG;
            const int32_t rc = gl_lca_unpack_flat_ordinals(
                d->payload_ptr, (int32_t)d->payload_len, fb, pal_len, scratch_ids, GOLDLEAF_SECTION_VOXELS
            );
            if (rc != GL_OK) return rc;
            unpacked_as_ordinals = 1;
        } else if (d->mode == GL_WIRE_SEC_DELTA_ROARING) {
            if (d->payload_ptr == NULL || d->palette_ids == NULL) return GL_ERR_NULL;
            const int32_t curve_id = (int32_t)d->bits_or_curve;
            const int32_t pal_len = (int32_t)d->pal_len;
            if (curve_id < 0 || curve_id > 3 || pal_len < 1) return GL_ERR_INVALID_ARG;
            if (pal_len > 1 && d->dr_aux_ptr == NULL) return GL_ERR_NULL;
            const int32_t rc = gl_lca_unpack_delta_roaring(
                d->payload_ptr,
                (int32_t)d->payload_len,
                (const int16_t*)d->dr_aux_ptr,
                pal_len - 1,
                curve_id,
                d->octree_mask64,
                g_wire_curve_to_yzx[curve_id],
                GOLDLEAF_SECTION_VOXELS,
                scratch_ids,
                GOLDLEAF_SECTION_VOXELS
            );
            if (rc != GL_OK) return rc;
            unpacked_as_ordinals = 1;
        } else if (d->mode == GL_WIRE_SEC_HOT_LONGS) {
            const int32_t bits = (int32_t)d->bits_or_curve;
            if (bits < 1 || bits > 32) return GL_ERR_INVALID_ARG;
            if (d->payload_ptr == NULL) return GL_ERR_NULL;
            if (d->pal_len > 0u && d->palette_ids == NULL) return GL_ERR_NULL;
            const int32_t entries_per_long = 64 / bits;
            const int32_t num_longs = (GOLDLEAF_SECTION_VOXELS + entries_per_long - 1) / entries_per_long;
            if (d->payload_len < (uint32_t)num_longs * 8u) return GL_ERR_BOUNDS;
            const uint64_t mask = (bits >= 32) ? 0xFFFFFFFFULL : ((1ULL << (uint32_t)bits) - 1ULL);
            const int32_t pal_len = (int32_t)d->pal_len;
            int32_t idx = 0;
            for (int32_t w = 0; w < num_longs; w++) {
                uint64_t lw;
                memcpy(&lw, d->payload_ptr + ((size_t)w << 3u), sizeof(uint64_t));
                for (int32_t e = 0; e < entries_per_long && idx < GOLDLEAF_SECTION_VOXELS; e++, idx++) {
                    const uint32_t raw_v = (uint32_t)(lw & mask);
                    lw >>= (uint32_t)bits;
                    if (pal_len > 0) {
                        scratch_ids[idx] = d->palette_ids[raw_v < (uint32_t)pal_len ? raw_v : 0u];
                    } else {
                        scratch_ids[idx] = (int32_t)raw_v;
                    }
                }
            }
            if (idx < GOLDLEAF_SECTION_VOXELS) {
                memset(scratch_ids + idx, 0, (size_t)(GOLDLEAF_SECTION_VOXELS - idx) * sizeof(int32_t));
            }
        } else {
            return GL_ERR_INVALID_ARG;
        }

        /* Clean indirect ordinals fast emit (no dedup needed, exact vanilla palette order). */
        if (unpacked_as_ordinals && !has_dirty && ax_mode == GL_WIRE_AX_NONE && d->pal_len <= 256u) {
            const int32_t pal_len = (int32_t)d->pal_len;
            const int32_t bits = gl_wire_ceil_log2_indirect(pal_len);
            if (*io_pos >= cap) return GL_ERR_OUTPUT_TOO_SMALL;
            out[(*io_pos)++] = (uint8_t)bits;
            int32_t rc = gl_wire_write_varint(out, cap, io_pos, pal_len);
            if (rc != GL_OK) return rc;
            for (int32_t k = 0; k < pal_len; k++) {
                rc = gl_wire_write_varint(out, cap, io_pos, d->palette_ids[k]);
                if (rc != GL_OK) return rc;
            }
            rc = gl_wire_pack_ints_be(scratch_ids, bits, out, cap, io_pos);
            if (rc != GL_OK) return rc;
            goto append_biomes;
        }

        if (unpacked_as_ordinals) {
            const int32_t pal_len = (int32_t)d->pal_len;
            const int32_t* pal = d->palette_ids;
            for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
                const int32_t ord = scratch_ids[i];
                scratch_ids[i] = pal[(uint32_t)ord < (uint32_t)pal_len ? ord : 0];
            }
            /* Clean > 256 palette without dirty/AX goes straight to GlobalPalette. */
            if (!has_dirty && ax_mode == GL_WIRE_AX_NONE) {
                if (d->global_bits < 1u || d->global_bits > 32u) return GL_ERR_INVALID_ARG;
                if (*io_pos >= cap) return GL_ERR_OUTPUT_TOO_SMALL;
                out[(*io_pos)++] = (uint8_t)d->global_bits;
                const int32_t rc = gl_wire_pack_ints_be(scratch_ids, (int32_t)d->global_bits, out, cap, io_pos);
                if (rc != GL_OK) return rc;
                goto append_biomes;
            }
        }

        /* Overlay 8-byte pooled OffHeapDirtyOverlay entries with acquire loads (ZCR-03). */
        uint64_t dirty_octree = 0ULL;
        if (has_dirty) {
            const uint32_t dcap = d->dirty_slot_cap;
            if (d->dirty_is_linear != 0u) {
                if (dcap > 8u) return GL_ERR_INVALID_ARG;
            } else {
                if ((dcap & (dcap - 1u)) != 0u || dcap > 4096u) return GL_ERR_INVALID_ARG;
            }
            for (uint32_t i = 0u; i < dcap; i++) {
                const uint64_t entry = gl_load_u64_acquire(&d->dirty_entries[i]);
                const int32_t pos12 = (int32_t)(entry >> GL_DIRTY64_POS_SHIFT) - 1;
                if ((uint32_t)pos12 < (uint32_t)GOLDLEAF_SECTION_VOXELS) {
                    scratch_ids[pos12] = (int32_t)(entry & GL_DIRTY64_STATE_MASK);
                    dirty_octree |= 1ULL << (uint32_t)g_wire_yzx_to_octant6[pos12];
                }
            }
        }

        const int32_t* final_ids = scratch_ids;
        if (ax_mode != GL_WIRE_AX_NONE) {
            uint64_t eff_octree = d->octree_mask64 | dirty_octree;
            if ((d->mode == GL_WIRE_SEC_UNIFORM || d->mode == GL_WIRE_SEC_HOT_LONGS) && d->octree_mask64 == 0ULL) {
                eff_octree = ~0ULL;
            }
            int32_t ax_rc;
            if ((d->ax_flags & GL_WIRE_AX_FLAG_USE_BORDER_HALO_192) != 0u && d->ax_border_halo_ptr != NULL) {
                ax_rc = gl_wire_antixray_with_halo192(
                    scratch_ids,
                    scratch_ax,
                    ax_mode,
                    eff_octree,
                    d->ax_hidden_ore_mask,
                    d->ax_hidden_mask_len,
                    d->ax_opaque_mask,
                    d->ax_opaque_mask_len,
                    d->ax_repl_ids,
                    d->ax_repl_len,
                    d->ax_border_halo_ptr
                );
            } else {
                const int32_t assume_bnd = (d->ax_flags & GL_WIRE_AX_FLAG_ASSUME_BOUNDARY_OPAQUE) != 0u ? 1 : 0;
                int32_t stats3[3] = { 0, 0, 0 };
                if (ax_mode == GL_WIRE_AX_MODE1) {
                    if (d->ax_repl_ids == NULL || d->ax_repl_len <= 0) return GL_ERR_INVALID_ARG;
                    ax_rc = gl_antixray_obfuscate_mode1(
                        scratch_ids, scratch_ax, GOLDLEAF_SECTION_VOXELS, eff_octree,
                        d->ax_hidden_ore_mask, d->ax_hidden_mask_len,
                        d->ax_opaque_mask, d->ax_opaque_mask_len,
                        d->ax_repl_ids[0], assume_bnd, stats3
                    );
                } else {
                    ax_rc = gl_antixray_obfuscate_mode2(
                        scratch_ids, scratch_ax, GOLDLEAF_SECTION_VOXELS, eff_octree,
                        d->ax_opaque_mask, d->ax_opaque_mask_len,
                        d->ax_repl_ids, d->ax_repl_len, assume_bnd, stats3
                    );
                }
            }
            if (ax_rc != GL_OK) return ax_rc;
            final_ids = scratch_ax;
        }

        const int32_t rc = gl_wire_emit_deduped_runtime_ids(final_ids, d->global_bits, out, cap, io_pos);
        if (rc != GL_OK) return rc;
    }

append_biomes:
    if (d->biome_len > 0u) {
        if (*io_pos > cap || (uint32_t)d->biome_len > cap - *io_pos) {
            return GL_ERR_OUTPUT_TOO_SMALL;
        }
        memcpy(out + *io_pos, d->biome_bytes_ptr, (size_t)d->biome_len);
        *io_pos += (uint32_t)d->biome_len;
    }
    return GL_OK;
}

GL_EXPORT int32_t gl_lca_encode_chunk_sections_direct(
    const GlWireSectionDesc* sections,
    int32_t                  section_count,
    uint8_t*                 out_buf,
    uint32_t                 out_cap,
    uint32_t*                out_written
) {
    if (out_written == NULL) {
        return GL_ERR_NULL;
    }
    *out_written = 0u;
    if (section_count == 0) {
        return GL_OK;
    }
    if (section_count < 0 || section_count > 128) {
        return GL_ERR_INVALID_ARG;
    }
    if (sections == NULL || (out_cap > 0u && out_buf == NULL)) {
        return GL_ERR_NULL;
    }
    gl_wire_ensure_curves();
    gl_wire_acquire_fence();
    const int32_t active_isa = gl_get_active_isa();
    uint32_t pos = 0u;
    for (int32_t s = 0; s < section_count; s++) {
        const int32_t rc = gl_wire_encode_one_section(&sections[s], out_buf, out_cap, &pos, active_isa);
        if (rc != GL_OK) {
            return rc;
        }
    }
    *out_written = pos;
    return GL_OK;
}
