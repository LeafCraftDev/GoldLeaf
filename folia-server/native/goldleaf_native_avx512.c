/*
 * Isolated x86_64 AVX-512F/BW/DQ/VL/CD (+ runtime-gated VNNI / VPOPCNTDQ / VBMI2)
 * translation unit for libgoldleaf_native (goldleaf-ADR-028, goldleaf-ADR-029).
 *
 * Compiled strictly with -mavx512f -mavx512bw -mavx512dq -mavx512vl -mavx512cd -mbmi2 -mfma
 * (NO global -mavx512vnni/-mavx512vpopcntdq/-mavx512vbmi2 so Skylake-Server/Cascade Lake
 * never execute VNNI/VPOPCNTDQ/VBMI2 instructions) and invoked ONLY after explicit
 * CPUID + XGETBV(0) (XCR0 & 0xE6 == 0xE6) verification in goldleaf_native_core.c.
 */

#include "goldleaf_native.h"

#if defined(__x86_64__) || defined(_M_X64)

#include <immintrin.h>
#include <limits.h>
#include <stddef.h>
#include <string.h>

static inline uint32_t gl_mask_bits16_avx512(
    const int32_t* row16,
    const uint8_t* mask,
    int32_t mask_len
) {
    if (mask_len <= 0) {
        return 0u;
    }
    const __m512i v_zero = _mm512_setzero_si512();
    const __m512i v_ff = _mm512_set1_epi32(0xFF);
    const int32_t safe_lim = mask_len > 3 ? (mask_len - 3) : 0;
    const __m512i v = _mm512_loadu_si512((const void*)row16);
    const __mmask16 nonneg = _mm512_cmpge_epi32_mask(v, v_zero);
    const __mmask16 in_safe = nonneg & _mm512_cmplt_epi32_mask(v, _mm512_set1_epi32(safe_lim));

    uint32_t bits = 0u;
    if (in_safe != 0u) {
        /* 32-bit gather at scale 1 reads mask[id..id+3], safe for id < mask_len - 3. */
        const __m512i g = _mm512_mask_i32gather_epi32(v_zero, in_safe, v, (const int*)mask, 1);
        bits = (uint32_t)_mm512_cmpneq_epi32_mask(_mm512_and_si512(g, v_ff), v_zero);
    }

    const __mmask16 in_tail = (nonneg & _mm512_cmplt_epi32_mask(v, _mm512_set1_epi32(mask_len))) & (uint16_t)(~in_safe);
    uint32_t tail = (uint32_t)in_tail;
    while (tail != 0u) {
        const int32_t lane = gl_ctz32(tail);
        tail &= tail - 1u;
        if (mask[row16[lane]] != 0u) {
            bits |= 1u << (uint32_t)lane;
        }
    }
    return bits;
}

static inline uint16_t gl_is_opaque_neighbor_avx512(
    const int32_t* src,
    int32_t idx,
    const uint8_t* opaque_mask,
    int32_t opaque_mask_len
) {
    const int32_t id = src[idx];
    return ((uint32_t)id < (uint32_t)opaque_mask_len && opaque_mask[id] != 0u) ? 1u : 0u;
}

int32_t gl_antixray_octree_mask64_avx512(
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

    const __m512i v_air = _mm512_set1_epi32(air_id);
    uint64_t mask = 0ULL;

    for (int32_t y = 0; y < 16; y++) {
        const int32_t y_base = y << 8;
        const uint32_t oct_y_shift = (uint32_t)((y >> 2) << 4);
        for (int32_t z = 0; z < 16; z++) {
            const int32_t* row = block_ids + (y_base | (z << 4));
            const uint32_t neq = (uint32_t)_mm512_cmpneq_epi32_mask(
                _mm512_loadu_si512((const void*)row), v_air
            );
            if (neq != 0u) {
                const uint32_t base_bit = oct_y_shift | (uint32_t)((z >> 2) << 2);
                if (neq & 0x000Fu) mask |= 1ULL << (base_bit | 0u);
                if (neq & 0x00F0u) mask |= 1ULL << (base_bit | 1u);
                if (neq & 0x0F00u) mask |= 1ULL << (base_bit | 2u);
                if (neq & 0xF000u) mask |= 1ULL << (base_bit | 3u);
            }
        }
    }

    *out_mask = mask;
    return GL_OK;
}

int32_t gl_antixray_obfuscate_mode1_avx512(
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

    const int32_t sub_cubes_evaluated = gl_popcount64(octree_mask64);
    const int32_t sub_cubes_skipped = 64 - sub_cubes_evaluated;
    if (octree_mask64 == 0ULL || hidden_ore_mask_len == 0) {
        if (src_ids != dst_ids) {
            memcpy(dst_ids, src_ids, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
        }
        out_stats3[0] = sub_cubes_evaluated;
        out_stats3[1] = sub_cubes_skipped;
        out_stats3[2] = 0;
        return GL_OK;
    }

    const int need_copy = (src_ids != dst_ids);
    int32_t replaced = 0;

    for (int32_t y = 0; y < 16; y++) {
        const int32_t y_base = y << 8;
        const uint32_t oct_y_shift = (uint32_t)((y >> 2) << 4);
        const uint16_t y_slice_mask = (uint16_t)((octree_mask64 >> oct_y_shift) & 0xFFFFULL);
        if (y_slice_mask == 0u) {
            if (need_copy) {
                memcpy(dst_ids + y_base, src_ids + y_base, 256u * sizeof(int32_t));
            }
            continue;
        }
        const int y_lo = (y == 0);
        const int y_hi = (y == 15);
        for (int32_t z = 0; z < 16; z++) {
            const int32_t row_base = y_base | (z << 4);
            const int32_t* src_row = src_ids + row_base;
            int32_t* dst_row = dst_ids + row_base;
            if (need_copy) {
                _mm512_storeu_si512((void*)dst_row, _mm512_loadu_si512((const void*)src_row));
            }
            const uint32_t z_nibble = (uint32_t)((y_slice_mask >> (uint32_t)((z >> 2) << 2)) & 0xFu);
            if (z_nibble == 0u) {
                continue;
            }
            uint32_t ore_bits = gl_mask_bits16_avx512(src_row, hidden_ore_mask, hidden_ore_mask_len);
            if (z_nibble != 0xFu) {
                uint32_t allow = 0u;
                if (z_nibble & 1u) allow |= 0x000Fu;
                if (z_nibble & 2u) allow |= 0x00F0u;
                if (z_nibble & 4u) allow |= 0x0F00u;
                if (z_nibble & 8u) allow |= 0xF000u;
                ore_bits &= allow;
            }
            if (ore_bits == 0u) {
                continue;
            }
            const int z_lo = (z == 0);
            const int z_hi = (z == 15);
            while (ore_bits != 0u) {
                const int32_t x = gl_ctz32(ore_bits);
                ore_bits &= (ore_bits - 1u);
                const int32_t idx = row_base | x;
                if (!assume_boundary_opaque && (x == 0 || x == 15 || z_lo || z_hi || y_lo || y_hi)) {
                    continue;
                }
                if ((x > 0 && !gl_is_opaque_neighbor_avx512(src_ids, idx - 1, opaque_mask, opaque_mask_len))
                    || (x < 15 && !gl_is_opaque_neighbor_avx512(src_ids, idx + 1, opaque_mask, opaque_mask_len))
                    || (!z_lo && !gl_is_opaque_neighbor_avx512(src_ids, idx - 16, opaque_mask, opaque_mask_len))
                    || (!z_hi && !gl_is_opaque_neighbor_avx512(src_ids, idx + 16, opaque_mask, opaque_mask_len))
                    || (!y_lo && !gl_is_opaque_neighbor_avx512(src_ids, idx - 256, opaque_mask, opaque_mask_len))
                    || (!y_hi && !gl_is_opaque_neighbor_avx512(src_ids, idx + 256, opaque_mask, opaque_mask_len))) {
                    continue;
                }
                dst_row[x] = replacement_id;
                replaced++;
            }
        }
    }

    out_stats3[0] = sub_cubes_evaluated;
    out_stats3[1] = sub_cubes_skipped;
    out_stats3[2] = replaced;
    return GL_OK;
}

int32_t gl_antixray_obfuscate_mode2_avx512(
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

    const int32_t sub_cubes_evaluated = gl_popcount64(octree_mask64);
    const int32_t sub_cubes_skipped = 64 - sub_cubes_evaluated;
    if (octree_mask64 == 0ULL || opaque_mask_len == 0) {
        if (src_ids != dst_ids) {
            memcpy(dst_ids, src_ids, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
        }
        out_stats3[0] = sub_cubes_evaluated;
        out_stats3[1] = sub_cubes_skipped;
        out_stats3[2] = 0;
        return GL_OK;
    }

    uint16_t opaque_plane[16][16];
    for (int32_t y = 0; y < 16; y++) {
        const int32_t y_base = y << 8;
        for (int32_t z = 0; z < 16; z++) {
            opaque_plane[y][z] = (uint16_t)gl_mask_bits16_avx512(
                src_ids + (y_base | (z << 4)), opaque_mask, opaque_mask_len
            );
        }
    }

    int32_t replaced = 0;

    const int is_pow2 = (replacement_len & (replacement_len - 1)) == 0;
    const __m512i v_golden = _mm512_set1_epi32((int32_t)0x9E3779B9u);
    const __m512i v_rep_mask = _mm512_set1_epi32(replacement_len - 1);
    const __m512i v_x16 = _mm512_setr_epi32(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15);
    const __m512i v_x31 = _mm512_setr_epi32(0, 31, 62, 93, 124, 155, 186, 217, 248, 279, 310, 341, 372, 403, 434, 465);
    const uint16_t b_row = assume_boundary_opaque ? 0xFFFFu : 0x0000u;
    const uint16_t b_lo = assume_boundary_opaque ? 0x0001u : 0x0000u;
    const uint16_t b_hi = assume_boundary_opaque ? 0x8000u : 0x0000u;

    for (int32_t y = 0; y < 16; y++) {
        const uint32_t oct_y_shift = (uint32_t)((y >> 2) << 4);
        const uint16_t y_slice_mask = (uint16_t)((octree_mask64 >> oct_y_shift) & 0xFFFFULL);
        const int32_t y_base = y << 8;
        const int32_t y17 = y * 17;
        if (y_slice_mask == 0u) {
            if (src_ids != dst_ids) {
                memcpy(dst_ids + y_base, src_ids + y_base, 256u * sizeof(int32_t));
            }
            continue;
        }

        for (int32_t z = 0; z < 16; z++) {
            const int32_t row_base = y_base | (z << 4);
            const int32_t* src_row = src_ids + row_base;
            int32_t* dst_row = dst_ids + row_base;
            const uint32_t z_nibble = (uint32_t)((y_slice_mask >> (uint32_t)((z >> 2) << 2)) & 0xFu);
            if (z_nibble == 0u) {
                if (src_row != dst_row) {
                    _mm512_storeu_si512((void*)dst_row, _mm512_loadu_si512((const void*)src_row));
                }
                continue;
            }

            const uint16_t cur = opaque_plane[y][z];
            const uint16_t xm = (uint16_t)((cur << 1u) | b_lo);
            const uint16_t xp = (uint16_t)((cur >> 1u) | b_hi);
            const uint16_t zm = (z > 0) ? opaque_plane[y][z - 1] : b_row;
            const uint16_t zp = (z < 15) ? opaque_plane[y][z + 1] : b_row;
            const uint16_t ym = (y > 0) ? opaque_plane[y - 1][z] : b_row;
            const uint16_t yp = (y < 15) ? opaque_plane[y + 1][z] : b_row;

            uint16_t obf = (uint16_t)(cur & xm & xp & zm & zp & ym & yp);
            if (z_nibble != 0xFu) {
                uint16_t allow = 0u;
                if (z_nibble & 1u) allow |= 0x000Fu;
                if (z_nibble & 2u) allow |= 0x00F0u;
                if (z_nibble & 4u) allow |= 0x0F00u;
                if (z_nibble & 8u) allow |= 0xF000u;
                obf &= allow;
            }

            if (obf == 0u) {
                if (src_row != dst_row) {
                    _mm512_storeu_si512((void*)dst_row, _mm512_loadu_si512((const void*)src_row));
                }
                continue;
            }

            replaced += gl_popcount32((uint32_t)obf);
            const int32_t yz_term = y17 + z * 13;
            if (is_pow2) {
                const __m512i v_src = _mm512_loadu_si512((const void*)src_row);
                const __m512i v_idx = _mm512_add_epi32(_mm512_set1_epi32(row_base), v_x16);
                const __m512i v_hash = _mm512_xor_si512(
                    _mm512_mullo_epi32(v_idx, v_golden),
                    _mm512_add_epi32(_mm512_set1_epi32(yz_term), v_x31)
                );
                const __m512i v_rem = _mm512_and_si512(v_hash, v_rep_mask);
                const __m512i v_out = _mm512_mask_i32gather_epi32(v_src, (__mmask16)obf, v_rem, replacement_ids, 4);
                _mm512_storeu_si512((void*)dst_row, v_out);
            } else {
                if (src_row != dst_row) {
                    _mm512_storeu_si512((void*)dst_row, _mm512_loadu_si512((const void*)src_row));
                }
                uint32_t m = (uint32_t)obf;
                while (m != 0u) {
                    const int32_t x = gl_ctz32(m);
                    m &= (m - 1u);
                    const int32_t idx = row_base | x;
                    const uint32_t hash_u = ((uint32_t)idx * 0x9E3779B9u) ^ (uint32_t)(x * 31 + yz_term);
                    int32_t rem = (int32_t)hash_u % replacement_len;
                    if (rem < 0) {
                        rem += replacement_len;
                    }
                    dst_row[x] = replacement_ids[rem];
                }
            }
        }
    }

    out_stats3[0] = sub_cubes_evaluated;
    out_stats3[1] = sub_cubes_skipped;
    out_stats3[2] = replaced;
    return GL_OK;
}

int32_t gl_lca_encode_flat_bitpack_avx512(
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
        const int check_bounds = pal_len < 16;
        const __m512i v_nib = _mm512_set1_epi8(0x0F);
        const __m512i v_pal = _mm512_set1_epi8((char)pal_len);
        /* 256 words = 32 ZMM vectors (8 uint64 words = 128 voxels = 32 4-voxel octant groups each). */
        for (int32_t w = 0; w < 256; w += 8) {
            const __m512i v = _mm512_loadu_si512((const void*)(storage_raw + w));
            if (check_bounds) {
                const __m512i lo = _mm512_and_si512(v, v_nib);
                const __m512i hi = _mm512_and_si512(_mm512_srli_epi16(v, 4), v_nib);
                if ((_mm512_cmpge_epu8_mask(lo, v_pal) | _mm512_cmpge_epu8_mask(hi, v_pal)) != 0ULL) {
                    return GL_ERR_BOUNDS;
                }
            }
            _mm512_storeu_si512((void*)(dst_base + (w << 3)), v);
            uint32_t nz_groups = (uint32_t)_mm512_test_epi16_mask(v, v);
            const int32_t vox_base = w << 4;
            while (nz_groups != 0u) {
                const int32_t g = gl_ctz32(nz_groups);
                nz_groups &= nz_groups - 1u;
                octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[vox_base | (g << 2)] & 63);
            }
        }
        *out_octree_mask64 = octree_mask64;
        return GL_OK;
    }

    if (storage_bits == 8 && flat_bits == 8) {
        const int check_bounds = pal_len < 256;
        const __m512i v_pal = _mm512_set1_epi8((char)(pal_len < 256 ? pal_len : 255));
        /* 512 words = 64 ZMM vectors (8 uint64 words = 64 voxels = 16 4-voxel octant groups each). */
        for (int32_t w = 0; w < 512; w += 8) {
            const __m512i v = _mm512_loadu_si512((const void*)(storage_raw + w));
            if (check_bounds && _mm512_cmpge_epu8_mask(v, v_pal) != 0ULL) {
                return GL_ERR_BOUNDS;
            }
            _mm512_storeu_si512((void*)(dst_base + (w << 3)), v);
            uint32_t nz_groups = (uint32_t)_mm512_test_epi32_mask(v, v);
            const int32_t vox_base = w << 3;
            while (nz_groups != 0u) {
                const int32_t g = gl_ctz32(nz_groups);
                nz_groups &= nz_groups - 1u;
                octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[vox_base | (g << 2)] & 63);
            }
        }
        *out_octree_mask64 = octree_mask64;
        return GL_OK;
    }

    return gl_lca_encode_flat_bitpack_avx2(
        storage_raw, storage_raw_len, storage_bits, flat_bits, pal_len,
        yzx_to_octant6, yzx_lut_len, out_buf, out_offset, out_buf_len, out_octree_mask64
    );
}

#if defined(__GNUC__) || defined(__clang__)
__attribute__((target("avx512f,avx512bw,avx512dq,avx512vl,avx512vbmi2")))
static int32_t gl_lca_unpack_flat_vbmi2(
    const uint8_t* flat_payload,
    int32_t payload_len,
    int32_t flat_bits,
    int32_t pal_len,
    int32_t* out_yzx
) {
    const __m512i v_mask = _mm512_set1_epi32((1 << flat_bits) - 1);
    const __m512i v_pal = _mm512_set1_epi32(pal_len);

    if (flat_bits >= 1 && flat_bits <= 7) {
        /*
         * 16-wide AVX-512 VBMI2 funnel-shift unpack (VPSHRDV):
         * 16 voxels span 2 * flat_bits bytes (<= 14 bytes). Load 16 bytes, broadcast into
         * all 4 128-bit lanes, place byte[lo_b] in bits 24..31 of lo_w and byte[lo_b+1]
         * in bits 0..7 of hi_w, then _mm512_shrdv_epi32(lo_w, hi_w, 24 + sh) extracts
         * ((byte[lo_b] >> sh) | (byte[lo_b+1] << (8 - sh))) across 16 voxels in 1 insn.
         */
        int8_t shuf_lo[64];
        int8_t shuf_hi[64];
        int32_t shift_arr[16];
        for (int32_t k = 0; k < 16; k++) {
            const int32_t bit = k * flat_bits;
            const int32_t lo_b = bit >> 3;
            const int32_t sh = bit & 7;
            shift_arr[k] = 24 + sh;
            shuf_lo[k * 4 + 0] = (int8_t)0x80;
            shuf_lo[k * 4 + 1] = (int8_t)0x80;
            shuf_lo[k * 4 + 2] = (int8_t)0x80;
            shuf_lo[k * 4 + 3] = (int8_t)lo_b;
            shuf_hi[k * 4 + 0] = (int8_t)((sh + flat_bits > 8) ? (lo_b + 1) : 0x80);
            shuf_hi[k * 4 + 1] = (int8_t)0x80;
            shuf_hi[k * 4 + 2] = (int8_t)0x80;
            shuf_hi[k * 4 + 3] = (int8_t)0x80;
        }
        const __m512i v_shuf_lo = _mm512_loadu_si512((const void*)shuf_lo);
        const __m512i v_shuf_hi = _mm512_loadu_si512((const void*)shuf_hi);
        const __m512i v_shifts = _mm512_loadu_si512((const void*)shift_arr);

        const int32_t simd_limit = GOLDLEAF_SECTION_VOXELS - 128; /* byte_pos + 16 <= required_bytes even for 1-bit */
        int32_t byte_pos = 0;
        const int32_t step_bytes = flat_bits << 1;
        for (int32_t i = 0; i <= simd_limit; i += 16) {
            const __m128i raw16 = _mm_loadu_si128((const __m128i*)(flat_payload + byte_pos));
            const __m512i bcast = _mm512_broadcast_i32x4(raw16);
            const __m512i lo_w = _mm512_shuffle_epi8(bcast, v_shuf_lo);
            const __m512i hi_w = _mm512_shuffle_epi8(bcast, v_shuf_hi);
            const __m512i shifted = _mm512_and_si512(_mm512_shrdv_epi32(lo_w, hi_w, v_shifts), v_mask);
            const __m512i clamped = _mm512_maskz_mov_epi32(_mm512_cmplt_epi32_mask(shifted, v_pal), shifted);
            _mm512_storeu_si512((void*)(out_yzx + i), clamped);
            byte_pos += step_bytes;
        }

        const uint32_t mask = (1u << (uint32_t)flat_bits) - 1u;
        for (int32_t i = simd_limit + 16; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t bit_pos = i * flat_bits;
            const int32_t byte_idx = bit_pos >> 3;
            const uint32_t bit_off = (uint32_t)(bit_pos & 7);
            uint32_t word = (uint32_t)flat_payload[byte_idx];
            if (byte_idx + 1 < payload_len) {
                word |= ((uint32_t)flat_payload[byte_idx + 1]) << 8;
            }
            const int32_t ord = (int32_t)((word >> bit_off) & mask);
            out_yzx[i] = ord < pal_len ? ord : 0;
        }
        return GL_OK;
    }

    if (flat_bits >= 9 && flat_bits <= 12) {
        /*
         * 8-wide AVX-512VL+VBMI2 funnel-shift unpack for 9..12 bits (up to 3 covering bytes):
         * 8 voxels span exactly flat_bits bytes (9..12 <= 16 bytes). Place [byte[lo_b], byte[lo_b+1]]
         * in bits 16..31 of lo_w and byte[lo_b+2] in bits 0..7 of hi_w; VPSHRDV by (16 + sh)
         * yields (byte[lo_b] >> sh) | (byte[lo_b+1] << (8 - sh)) | (byte[lo_b+2] << (16 - sh)).
         */
        int8_t shuf_lo[32];
        int8_t shuf_hi[32];
        int32_t shift_arr[8];
        for (int32_t k = 0; k < 8; k++) {
            const int32_t bit = k * flat_bits;
            const int32_t lo_b = bit >> 3;
            const int32_t sh = bit & 7;
            shift_arr[k] = 16 + sh;
            shuf_lo[k * 4 + 0] = (int8_t)0x80;
            shuf_lo[k * 4 + 1] = (int8_t)0x80;
            shuf_lo[k * 4 + 2] = (int8_t)lo_b;
            shuf_lo[k * 4 + 3] = (int8_t)(lo_b + 1);
            shuf_hi[k * 4 + 0] = (int8_t)((sh + flat_bits > 16) ? (lo_b + 2) : 0x80);
            shuf_hi[k * 4 + 1] = (int8_t)0x80;
            shuf_hi[k * 4 + 2] = (int8_t)0x80;
            shuf_hi[k * 4 + 3] = (int8_t)0x80;
        }
        const __m256i v_shuf_lo = _mm256_loadu_si256((const __m256i*)shuf_lo);
        const __m256i v_shuf_hi = _mm256_loadu_si256((const __m256i*)shuf_hi);
        const __m256i v_shifts = _mm256_loadu_si256((const __m256i*)shift_arr);
        const __m256i v_mask256 = _mm256_set1_epi32((1 << flat_bits) - 1);
        const __m256i v_pal256 = _mm256_set1_epi32(pal_len);

        const int32_t simd_limit = GOLDLEAF_SECTION_VOXELS - 32; /* byte_pos + 16 <= required_bytes */
        int32_t byte_pos = 0;
        for (int32_t i = 0; i <= simd_limit; i += 8) {
            const __m128i raw16 = _mm_loadu_si128((const __m128i*)(flat_payload + byte_pos));
            const __m256i bcast = _mm256_broadcastsi128_si256(raw16);
            const __m256i lo_w = _mm256_shuffle_epi8(bcast, v_shuf_lo);
            const __m256i hi_w = _mm256_shuffle_epi8(bcast, v_shuf_hi);
            const __m256i shifted = _mm256_and_si256(_mm256_shrdv_epi32(lo_w, hi_w, v_shifts), v_mask256);
            const __m256i clamped = _mm256_maskz_mov_epi32(_mm256_cmplt_epi32_mask(shifted, v_pal256), shifted);
            _mm256_storeu_si256((__m256i*)(out_yzx + i), clamped);
            byte_pos += flat_bits;
        }

        const uint32_t mask = (1u << (uint32_t)flat_bits) - 1u;
        for (int32_t i = simd_limit + 8; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t bit_pos = i * flat_bits;
            const int32_t byte_idx = bit_pos >> 3;
            const uint32_t bit_off = (uint32_t)(bit_pos & 7);
            uint32_t word = (uint32_t)flat_payload[byte_idx];
            if (byte_idx + 1 < payload_len) word |= ((uint32_t)flat_payload[byte_idx + 1]) << 8;
            if (byte_idx + 2 < payload_len) word |= ((uint32_t)flat_payload[byte_idx + 2]) << 16;
            const int32_t ord = (int32_t)((word >> bit_off) & mask);
            out_yzx[i] = ord < pal_len ? ord : 0;
        }
        return GL_OK;
    }

    return GL_ERR_INVALID_ARG;
}
#endif

int32_t gl_lca_unpack_flat_ordinals_avx512(
    const uint8_t* flat_payload,
    int32_t payload_len,
    int32_t flat_bits,
    int32_t pal_len,
    int32_t* out_yzx,
    int32_t out_len,
    int32_t use_vbmi2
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

    const __m512i v_pal = _mm512_set1_epi32(pal_len);

    if (flat_bits == 8) {
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i += 16) {
            const __m128i raw16 = _mm_loadu_si128((const __m128i*)(flat_payload + i));
            const __m512i v = _mm512_cvtepu8_epi32(raw16);
            const __m512i clamped = _mm512_maskz_mov_epi32(_mm512_cmplt_epi32_mask(v, v_pal), v);
            _mm512_storeu_si512((void*)(out_yzx + i), clamped);
        }
        return GL_OK;
    }

    if (flat_bits == 4) {
        const __m128i v_nib = _mm_set1_epi8(0x0F);
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i += 32) {
            /* 16 bytes = 32 nibbles -> interleave lo/hi into two 16-byte vectors -> 32 int32s. */
            const __m128i raw16 = _mm_loadu_si128((const __m128i*)(flat_payload + (i >> 1)));
            const __m128i lo = _mm_and_si128(raw16, v_nib);
            const __m128i hi = _mm_and_si128(_mm_srli_epi16(raw16, 4), v_nib);
            const __m128i p0 = _mm_unpacklo_epi8(lo, hi);
            const __m128i p1 = _mm_unpackhi_epi8(lo, hi);
            const __m512i v0 = _mm512_cvtepu8_epi32(p0);
            const __m512i v1 = _mm512_cvtepu8_epi32(p1);
            _mm512_storeu_si512((void*)(out_yzx + i), _mm512_maskz_mov_epi32(_mm512_cmplt_epi32_mask(v0, v_pal), v0));
            _mm512_storeu_si512((void*)(out_yzx + i + 16), _mm512_maskz_mov_epi32(_mm512_cmplt_epi32_mask(v1, v_pal), v1));
        }
        return GL_OK;
    }

#if defined(__GNUC__) || defined(__clang__)
    if (use_vbmi2 != 0 && ((flat_bits >= 1 && flat_bits <= 7) || (flat_bits >= 9 && flat_bits <= 12))) {
        return gl_lca_unpack_flat_vbmi2(flat_payload, payload_len, flat_bits, pal_len, out_yzx);
    }
#else
    (void)use_vbmi2;
#endif

    if (flat_bits >= 1 && flat_bits <= 7) {
        /* Baseline AVX-512BW 16-wide bit-unpack for flat_bits in {1, 2, 3, 5, 6, 7}. */
        int8_t shuf_bytes[64];
        int32_t shift_arr[16];
        for (int32_t k = 0; k < 16; k++) {
            const int32_t bit = k * flat_bits;
            const int32_t lo_b = bit >> 3;
            const int32_t sh = bit & 7;
            shift_arr[k] = sh;
            shuf_bytes[k * 4 + 0] = (int8_t)lo_b;
            shuf_bytes[k * 4 + 1] = (int8_t)((sh + flat_bits > 8) ? (lo_b + 1) : 0x80);
            shuf_bytes[k * 4 + 2] = (int8_t)0x80;
            shuf_bytes[k * 4 + 3] = (int8_t)0x80;
        }
        const __m512i v_shuf = _mm512_loadu_si512((const void*)shuf_bytes);
        const __m512i v_shifts = _mm512_loadu_si512((const void*)shift_arr);
        const __m512i v_mask = _mm512_set1_epi32((1 << flat_bits) - 1);

        const int32_t simd_limit = GOLDLEAF_SECTION_VOXELS - 128;
        int32_t byte_pos = 0;
        const int32_t step_bytes = flat_bits << 1;
        for (int32_t i = 0; i <= simd_limit; i += 16) {
            const __m128i raw16 = _mm_loadu_si128((const __m128i*)(flat_payload + byte_pos));
            const __m512i bcast = _mm512_broadcast_i32x4(raw16);
            const __m512i lanes = _mm512_shuffle_epi8(bcast, v_shuf);
            const __m512i shifted = _mm512_and_si512(_mm512_srlv_epi32(lanes, v_shifts), v_mask);
            const __m512i clamped = _mm512_maskz_mov_epi32(_mm512_cmplt_epi32_mask(shifted, v_pal), shifted);
            _mm512_storeu_si512((void*)(out_yzx + i), clamped);
            byte_pos += step_bytes;
        }

        const uint32_t mask = (1u << (uint32_t)flat_bits) - 1u;
        for (int32_t i = simd_limit + 16; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t bit_pos = i * flat_bits;
            const int32_t byte_idx = bit_pos >> 3;
            const uint32_t bit_off = (uint32_t)(bit_pos & 7);
            uint32_t word = (uint32_t)flat_payload[byte_idx];
            if (byte_idx + 1 < payload_len) {
                word |= ((uint32_t)flat_payload[byte_idx + 1]) << 8;
            }
            const int32_t ord = (int32_t)((word >> bit_off) & mask);
            out_yzx[i] = ord < pal_len ? ord : 0;
        }
        return GL_OK;
    }

    return gl_lca_unpack_flat_ordinals_scalar(flat_payload, payload_len, flat_bits, pal_len, out_yzx, out_len);
}

static inline uint64_t gl_avx512_read_u64_be(const uint8_t* p) {
    return ((uint64_t)p[0] << 56u)
        | ((uint64_t)p[1] << 48u)
        | ((uint64_t)p[2] << 40u)
        | ((uint64_t)p[3] << 32u)
        | ((uint64_t)p[4] << 24u)
        | ((uint64_t)p[5] << 16u)
        | ((uint64_t)p[6] << 8u)
        | (uint64_t)p[7];
}

static inline int32_t gl_lca_emit_run_avx512(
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
    const __m512i v_ord = _mm512_set1_epi32(ord);
    const __m512i v_lim = _mm512_set1_epi32(GOLDLEAF_SECTION_VOXELS);

    if (chunk_base_len == 0) {
        int32_t c = start;
        for (; c + 16 <= end; c += 16) {
            const __m512i v_yzx = _mm512_loadu_si512((const void*)(curve_to_yzx + c));
            if (_mm512_cmpge_epu32_mask(v_yzx, v_lim) != 0u) {
                return GL_ERR_BOUNDS;
            }
            _mm512_i32scatter_epi32(out_yzx, v_yzx, v_ord, 4);
        }
        for (; c < end; c++) {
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
        const int32_t h_start = base | (c & chunk_mask);
        const int32_t seg_len = seg_end - c;
        if (h_start < 0 || h_start + seg_len > GOLDLEAF_SECTION_VOXELS) {
            return GL_ERR_BOUNDS;
        }
        int32_t off = 0;
        for (; off + 16 <= seg_len; off += 16) {
            const __m512i v_yzx = _mm512_loadu_si512((const void*)(curve_to_yzx + h_start + off));
            if (_mm512_cmpge_epu32_mask(v_yzx, v_lim) != 0u) {
                return GL_ERR_BOUNDS;
            }
            _mm512_i32scatter_epi32(out_yzx, v_yzx, v_ord, 4);
        }
        for (; off < seg_len; off++) {
            const int32_t yzx = curve_to_yzx[h_start + off];
            if (yzx < 0 || yzx >= GOLDLEAF_SECTION_VOXELS) {
                return GL_ERR_BOUNDS;
            }
            out_yzx[yzx] = ord;
        }
        c = seg_end;
    }
    return GL_OK;
}

static inline int32_t gl_lca_scatter_bitmap64_avx512(
    uint64_t bits64,
    int32_t base_h,
    int32_t ord,
    const int32_t* curve_to_yzx,
    int32_t* out_yzx
) {
    if (base_h >= 0 && base_h + 64 <= GOLDLEAF_SECTION_VOXELS) {
        const __m512i v_ord = _mm512_set1_epi32(ord);
        const __m512i v_lim = _mm512_set1_epi32(GOLDLEAF_SECTION_VOXELS);
        for (int32_t q = 0; q < 4; q++) {
            const __mmask16 m16 = (__mmask16)((bits64 >> (uint32_t)(q << 4)) & 0xFFFFULL);
            if (m16 == 0u) {
                continue;
            }
            const __m512i v_yzx = _mm512_loadu_si512((const void*)(curve_to_yzx + base_h + (q << 4)));
            if (_mm512_mask_cmpge_epu32_mask(m16, v_yzx, v_lim) != 0u) {
                return GL_ERR_BOUNDS;
            }
            _mm512_mask_i32scatter_epi32(out_yzx, m16, v_yzx, v_ord, 4);
        }
        return GL_OK;
    }
    while (bits64 != 0ULL) {
        const int32_t bit = gl_ctz64(bits64);
        bits64 &= (bits64 - 1ULL);
        const int32_t h = base_h + bit;
        if (h < 0 || h >= GOLDLEAF_SECTION_VOXELS) {
            return GL_ERR_BOUNDS;
        }
        const int32_t yzx = curve_to_yzx[h];
        if (yzx < 0 || yzx >= GOLDLEAF_SECTION_VOXELS) {
            return GL_ERR_BOUNDS;
        }
        out_yzx[yzx] = ord;
    }
    return GL_OK;
}

#if defined(__GNUC__) || defined(__clang__)
__attribute__((target("avx512f,avx512bw,avx512dq,avx512vl,avx512vpopcntdq")))
static uint64_t gl_avx512_vpopcntq_sum8(const uint64_t words8[8]) {
    const __m512i v = _mm512_loadu_si512((const void*)words8);
    const __m512i pop = _mm512_popcnt_epi64(v);
    return (uint64_t)_mm512_reduce_add_epi64(pop);
}
#endif

int32_t gl_lca_unpack_delta_roaring_avx512(
    const uint8_t* payload,
    int32_t payload_len,
    const int16_t* container_offsets,
    int32_t container_count,
    int32_t curve_id,
    uint64_t octree_mask64,
    const int32_t* curve_to_yzx,
    int32_t curve_lut_len,
    int32_t* out_yzx,
    int32_t out_len,
    int32_t use_vpopcntdq
) {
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
#if !defined(__GNUC__) && !defined(__clang__)
    (void)use_vpopcntdq;
#endif

    memset(out_yzx, 0, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));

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
        } else if (curve_id == 0 || curve_id == 2) {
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
                const int32_t rc = gl_lca_emit_run_avx512(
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
                int32_t rc = gl_lca_emit_run_avx512(
                    idx12, end0, ord, curve_to_yzx,
                    chunk_base, chunk_base_len, chunk_shift, chunk_mask, out_yzx);
                if (rc != GL_OK) return rc;
                const int32_t start1 = end0 + 1 + adj_gap;
                rc = gl_lca_emit_run_avx512(
                    start1, start1 + run_len1, ord, curve_to_yzx,
                    chunk_base, chunk_base_len, chunk_shift, chunk_mask, out_yzx);
                if (rc != GL_OK) return rc;
            }
        } else if (tag == 3) { /* TAG_BITMAP */
            if (count_or_idx == 512 || (count_or_idx & 0x1000) != 0) {
                const int32_t byte_len = (count_or_idx == 512) ? 512 : (count_or_idx & 0x0FFF);
                const int32_t word_count = byte_len >> 3;
                if (pos + word_count * 8 > payload_len) return GL_ERR_BOUNDS;
                int32_t w = 0;
#if defined(__GNUC__) || defined(__clang__)
                if (use_vpopcntdq != 0) {
                    for (; w + 8 <= word_count; w += 8) {
                        uint64_t words8[8];
                        for (int32_t k = 0; k < 8; k++) {
                            words8[k] = gl_avx512_read_u64_be(payload + pos + (ptrdiff_t)k * 8);
                        }
                        pos += 64;
                        if (gl_avx512_vpopcntq_sum8(words8) == 0ULL) {
                            continue;
                        }
                        for (int32_t k = 0; k < 8; k++) {
                            const uint64_t bits64 = words8[k];
                            if (bits64 == 0ULL) continue;
                            const int32_t base_c = (w + k) << 6;
                            int32_t base_h = base_c;
                            if (chunk_base_len > 0) {
                                const int32_t ci = base_c >> chunk_shift;
                                if (ci < 0 || ci >= chunk_base_len) return GL_ERR_BOUNDS;
                                base_h = chunk_base[ci] | (base_c & chunk_mask);
                            }
                            const int32_t rc = gl_lca_scatter_bitmap64_avx512(bits64, base_h, ord, curve_to_yzx, out_yzx);
                            if (rc != GL_OK) return rc;
                        }
                    }
                }
#endif
                for (; w < word_count; w++) {
                    const uint64_t bits64 = gl_avx512_read_u64_be(payload + pos);
                    pos += 8;
                    if (bits64 == 0ULL) continue;
                    const int32_t base_c = w << 6;
                    int32_t base_h = base_c;
                    if (chunk_base_len > 0) {
                        const int32_t ci = base_c >> chunk_shift;
                        if (ci < 0 || ci >= chunk_base_len) return GL_ERR_BOUNDS;
                        base_h = chunk_base[ci] | (base_c & chunk_mask);
                    }
                    const int32_t rc = gl_lca_scatter_bitmap64_avx512(bits64, base_h, ord, curve_to_yzx, out_yzx);
                    if (rc != GL_OK) return rc;
                }
            } else {
                if (pos + 8 > payload_len) return GL_ERR_BOUNDS;
                uint64_t word_mask64 = gl_avx512_read_u64_be(payload + pos);
                pos += 8;
                while (word_mask64 != 0ULL) {
                    const int32_t w = gl_ctz64(word_mask64);
                    word_mask64 &= (word_mask64 - 1ULL);
                    if (pos + 8 > payload_len) return GL_ERR_BOUNDS;
                    const uint64_t bits64 = gl_avx512_read_u64_be(payload + pos);
                    pos += 8;
                    if (bits64 == 0ULL) continue;
                    const int32_t base_c = w << 6;
                    int32_t base_h = base_c;
                    if (chunk_base_len > 0) {
                        const int32_t ci = base_c >> chunk_shift;
                        if (ci < 0 || ci >= chunk_base_len) return GL_ERR_BOUNDS;
                        base_h = chunk_base[ci] | (base_c & chunk_mask);
                    }
                    const int32_t rc = gl_lca_scatter_bitmap64_avx512(bits64, base_h, ord, curve_to_yzx, out_yzx);
                    if (rc != GL_OK) return rc;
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
                const int32_t rc = gl_lca_emit_run_avx512(
                    cursor, run_end, ord, curve_to_yzx,
                    chunk_base, chunk_base_len, chunk_shift, chunk_mask, out_yzx);
                if (rc != GL_OK) return rc;
                cursor = run_end;
            }
        }
    }

    return GL_OK;
}

/*
 * 64-voxel (4 consecutive Z-rows = 4 x 16-byte 128-bit lanes) AVX-512BW Starlight
 * propagation + nibble packing. Lane-local _mm512_bslli_epi128 / _mm512_bsrli_epi128
 * shift all 4 16-voxel X-rows simultaneously with zero cross-row bleed.
 */
int32_t gl_light_compute_chunk_avx512(
    const uint8_t* voxel_info,
    int32_t active_secs,
    int32_t has_blk,
    uint8_t* scratch_light_grid,
    int32_t scratch_len,
    uint8_t* out_sky_nibbles,
    uint8_t* out_blk_nibbles,
    uint8_t* out_sec_flags
) {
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
    const __m512i v_zero = _mm512_setzero_si512();
    const __m512i v_one = _mm512_set1_epi8(1);
    const __m512i v_15 = _mm512_set1_epi8(15);
    const __m512i v_f0 = _mm512_set1_epi8((char)0xF0);

    /* Pass 1: 64-column-wide AVX-512BW vertical sky-column drop + block emission seeding. */
    for (int32_t lz_blk = 0; lz_blk < 16; lz_blk += 4) {
        __mmask64 sky_open = ~0ULL;
        for (int32_t y = H - 1; y >= 0; y--) {
            const int32_t row_idx = (y << 8) | (lz_blk << 4);
            const __m512i info = _mm512_loadu_si512((const void*)(voxel_info + row_idx));
            const __m512i op = _mm512_and_si512(info, v_15);
            sky_open &= _mm512_cmpeq_epi8_mask(op, v_zero);
            const __m512i sky = _mm512_maskz_mov_epi8(sky_open, v_15);
            const __m512i blk = has_blk ? _mm512_and_si512(info, v_f0) : v_zero;
            _mm512_storeu_si512((void*)(scratch_light_grid + row_idx), _mm512_or_si512(blk, sky));
        }
    }

    /* Pass 2: Exact 3D monotone fixed-point propagation via 64-voxel AVX-512BW stencil. */
    for (int32_t iter = 0; iter < 16; iter++) {
        uint64_t any_changed = 0ULL;

        /* Top-down + forward-Z + intra-4-row X/Z relaxation sweep. */
        for (int32_t y = H - 1; y >= 0; y--) {
            const int32_t row_base = y << 8;
            for (int32_t lz_blk = 0; lz_blk < 16; lz_blk += 4) {
                const int32_t z_base = row_base | (lz_blk << 4);
                const __m512i op = _mm512_and_si512(_mm512_loadu_si512((const void*)(voxel_info + z_base)), v_15);
                const __mmask64 passable = _mm512_cmplt_epu8_mask(op, v_15);
                if (passable == 0ULL) {
                    continue;
                }
                const __m512i atten = _mm512_max_epu8(op, v_one);
                const __m512i cur_packed = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base));
                __m512i cur_sky = _mm512_and_si512(cur_packed, v_15);
                __m512i cur_blk = _mm512_and_si512(_mm512_srli_epi16(cur_packed, 4), v_15);

                __m512i max_sky;
                __m512i max_blk;
                if (y == H - 1) {
                    max_sky = v_15;
                    max_blk = v_zero;
                } else {
                    const __m512i up = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base + 256));
                    max_sky = _mm512_and_si512(up, v_15);
                    max_blk = _mm512_and_si512(_mm512_srli_epi16(up, 4), v_15);
                }
                if (y > 0) {
                    const __m512i dn = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base - 256));
                    max_sky = _mm512_max_epu8(max_sky, _mm512_and_si512(dn, v_15));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_and_si512(_mm512_srli_epi16(dn, 4), v_15));
                }
                if (lz_blk > 0) {
                    const __m512i zm = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base - 16));
                    max_sky = _mm512_max_epu8(max_sky, _mm512_and_si512(zm, v_15));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_and_si512(_mm512_srli_epi16(zm, 4), v_15));
                } else {
                    max_sky = _mm512_max_epu8(max_sky, _mm512_alignr_epi32(cur_sky, v_zero, 12));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_alignr_epi32(cur_blk, v_zero, 12));
                }
                if (lz_blk < 12) {
                    const __m512i zp = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base + 16));
                    max_sky = _mm512_max_epu8(max_sky, _mm512_and_si512(zp, v_15));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_and_si512(_mm512_srli_epi16(zp, 4), v_15));
                } else {
                    max_sky = _mm512_max_epu8(max_sky, _mm512_alignr_epi32(v_zero, cur_sky, 4));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_alignr_epi32(v_zero, cur_blk, 4));
                }

                cur_sky = _mm512_mask_max_epu8(cur_sky, passable, cur_sky, _mm512_subs_epu8(max_sky, atten));
                if (has_blk) {
                    cur_blk = _mm512_mask_max_epu8(cur_blk, passable, cur_blk, _mm512_subs_epu8(max_blk, atten));
                }

                /* Converge intra-block +/-X and intra-4-row +/-Z in registers (<= 15 hops). */
                for (int32_t hop = 0; hop < 15; hop++) {
                    const __m512i sx = _mm512_max_epu8(_mm512_bslli_epi128(cur_sky, 1), _mm512_bsrli_epi128(cur_sky, 1));
                    const __m512i sz = _mm512_max_epu8(_mm512_alignr_epi32(cur_sky, v_zero, 12), _mm512_alignr_epi32(v_zero, cur_sky, 4));
                    const __m512i next_sky = _mm512_mask_max_epu8(
                        cur_sky, passable, cur_sky, _mm512_subs_epu8(_mm512_max_epu8(sx, sz), atten)
                    );
                    __mmask64 diff = _mm512_cmpneq_epi8_mask(next_sky, cur_sky);
                    cur_sky = next_sky;
                    if (has_blk) {
                        const __m512i bx = _mm512_max_epu8(_mm512_bslli_epi128(cur_blk, 1), _mm512_bsrli_epi128(cur_blk, 1));
                        const __m512i bz = _mm512_max_epu8(_mm512_alignr_epi32(cur_blk, v_zero, 12), _mm512_alignr_epi32(v_zero, cur_blk, 4));
                        const __m512i next_blk = _mm512_mask_max_epu8(
                            cur_blk, passable, cur_blk, _mm512_subs_epu8(_mm512_max_epu8(bx, bz), atten)
                        );
                        diff |= _mm512_cmpneq_epi8_mask(next_blk, cur_blk);
                        cur_blk = next_blk;
                    }
                    if (diff == 0ULL) {
                        break;
                    }
                }

                const __m512i new_packed = _mm512_or_si512(_mm512_and_si512(_mm512_slli_epi16(cur_blk, 4), v_f0), cur_sky);
                const __mmask64 row_diff = _mm512_cmpneq_epi8_mask(new_packed, cur_packed);
                if (row_diff != 0ULL) {
                    _mm512_storeu_si512((void*)(scratch_light_grid + z_base), new_packed);
                    any_changed |= (uint64_t)row_diff;
                }
            }
        }

        /* Bottom-up + reverse-Z sweep. */
        for (int32_t y = 0; y < H; y++) {
            const int32_t row_base = y << 8;
            for (int32_t lz_blk = 12; lz_blk >= 0; lz_blk -= 4) {
                const int32_t z_base = row_base | (lz_blk << 4);
                const __m512i op = _mm512_and_si512(_mm512_loadu_si512((const void*)(voxel_info + z_base)), v_15);
                const __mmask64 passable = _mm512_cmplt_epu8_mask(op, v_15);
                if (passable == 0ULL) {
                    continue;
                }
                const __m512i atten = _mm512_max_epu8(op, v_one);
                const __m512i cur_packed = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base));
                __m512i cur_sky = _mm512_and_si512(cur_packed, v_15);
                __m512i cur_blk = _mm512_and_si512(_mm512_srli_epi16(cur_packed, 4), v_15);

                __m512i max_sky = v_zero;
                __m512i max_blk = v_zero;
                if (y > 0) {
                    const __m512i dn = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base - 256));
                    max_sky = _mm512_and_si512(dn, v_15);
                    if (has_blk) max_blk = _mm512_and_si512(_mm512_srli_epi16(dn, 4), v_15);
                }
                if (lz_blk < 12) {
                    const __m512i zp = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base + 16));
                    max_sky = _mm512_max_epu8(max_sky, _mm512_and_si512(zp, v_15));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_and_si512(_mm512_srli_epi16(zp, 4), v_15));
                } else {
                    max_sky = _mm512_max_epu8(max_sky, _mm512_alignr_epi32(v_zero, cur_sky, 4));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_alignr_epi32(v_zero, cur_blk, 4));
                }
                if (lz_blk > 0) {
                    const __m512i zm = _mm512_loadu_si512((const void*)(scratch_light_grid + z_base - 16));
                    max_sky = _mm512_max_epu8(max_sky, _mm512_and_si512(zm, v_15));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_and_si512(_mm512_srli_epi16(zm, 4), v_15));
                } else {
                    max_sky = _mm512_max_epu8(max_sky, _mm512_alignr_epi32(cur_sky, v_zero, 12));
                    if (has_blk) max_blk = _mm512_max_epu8(max_blk, _mm512_alignr_epi32(cur_blk, v_zero, 12));
                }

                cur_sky = _mm512_mask_max_epu8(cur_sky, passable, cur_sky, _mm512_subs_epu8(max_sky, atten));
                if (has_blk) {
                    cur_blk = _mm512_mask_max_epu8(cur_blk, passable, cur_blk, _mm512_subs_epu8(max_blk, atten));
                }

                for (int32_t hop = 0; hop < 15; hop++) {
                    const __m512i sx = _mm512_max_epu8(_mm512_bslli_epi128(cur_sky, 1), _mm512_bsrli_epi128(cur_sky, 1));
                    const __m512i sz = _mm512_max_epu8(_mm512_alignr_epi32(cur_sky, v_zero, 12), _mm512_alignr_epi32(v_zero, cur_sky, 4));
                    const __m512i next_sky = _mm512_mask_max_epu8(
                        cur_sky, passable, cur_sky, _mm512_subs_epu8(_mm512_max_epu8(sx, sz), atten)
                    );
                    __mmask64 diff = _mm512_cmpneq_epi8_mask(next_sky, cur_sky);
                    cur_sky = next_sky;
                    if (has_blk) {
                        const __m512i bx = _mm512_max_epu8(_mm512_bslli_epi128(cur_blk, 1), _mm512_bsrli_epi128(cur_blk, 1));
                        const __m512i bz = _mm512_max_epu8(_mm512_alignr_epi32(cur_blk, v_zero, 12), _mm512_alignr_epi32(v_zero, cur_blk, 4));
                        const __m512i next_blk = _mm512_mask_max_epu8(
                            cur_blk, passable, cur_blk, _mm512_subs_epu8(_mm512_max_epu8(bx, bz), atten)
                        );
                        diff |= _mm512_cmpneq_epi8_mask(next_blk, cur_blk);
                        cur_blk = next_blk;
                    }
                    if (diff == 0ULL) {
                        break;
                    }
                }

                const __m512i new_packed = _mm512_or_si512(_mm512_and_si512(_mm512_slli_epi16(cur_blk, 4), v_f0), cur_sky);
                const __mmask64 row_diff = _mm512_cmpneq_epi8_mask(new_packed, cur_packed);
                if (row_diff != 0ULL) {
                    _mm512_storeu_si512((void*)(scratch_light_grid + z_base), new_packed);
                    any_changed |= (uint64_t)row_diff;
                }
            }
        }

        if (any_changed == 0ULL) {
            break;
        }
    }

    /* Pass 3: Pack Starlight byte[2048] nibbles + per-section summary flags (64 voxels -> 32 bytes/iter). */
    const __m512i v_even_mask = _mm512_set1_epi16(0x00FF);
    const __m512i v_0f16 = _mm512_set1_epi16(0x000F);
    for (int32_t s = 0; s < active_secs; s++) {
        const int32_t y_base = s << 4;
        const int32_t out_sec_off = s * 2048;
        uint64_t sky_any_nz = 0ULL;
        uint64_t sky_any_lt15 = 0ULL;
        uint64_t blk_any_nz = 0ULL;
        uint64_t leak_any = 0ULL;

        for (int32_t ly = 0; ly < 16; ly++) {
            const uint8_t* row = scratch_light_grid + ((y_base + ly) << 8);
            uint8_t* sky_out = out_sky_nibbles + out_sec_off + (ly << 7);
            uint8_t* blk_out = has_blk ? (out_blk_nibbles + out_sec_off + (ly << 7)) : NULL;

            for (int32_t off = 0; off < 256; off += 64) {
                const __m512i v = _mm512_loadu_si512((const void*)(row + off));
                const __m512i sky = _mm512_and_si512(v, v_15);
                const __m512i blk = _mm512_and_si512(_mm512_srli_epi16(v, 4), v_15);

                sky_any_nz |= (uint64_t)_mm512_cmpneq_epi8_mask(sky, v_zero);
                sky_any_lt15 |= (uint64_t)_mm512_cmpneq_epi8_mask(sky, v_15);
                blk_any_nz |= (uint64_t)_mm512_cmpneq_epi8_mask(blk, v_zero);
                if (s == 0 && ly == 0) {
                    leak_any |= (uint64_t)_mm512_cmpneq_epi8_mask(v, v_zero);
                }

                /* Combine adjacent (even, odd) bytes into 32 16-bit packed nibbles, then narrow 16->8. */
                const __m512i s_lo = _mm512_and_si512(sky, v_0f16);
                const __m512i s_hi = _mm512_and_si512(_mm512_srli_epi16(sky, 4), _mm512_set1_epi16(0x00F0));
                const __m256i s_pack = _mm512_cvtepi16_epi8(_mm512_and_si512(_mm512_or_si512(s_lo, s_hi), v_even_mask));
                _mm256_storeu_si256((__m256i*)(sky_out + (off >> 1)), s_pack);

                if (blk_out != NULL) {
                    const __m512i b_lo = _mm512_and_si512(blk, v_0f16);
                    const __m512i b_hi = _mm512_and_si512(_mm512_srli_epi16(blk, 4), _mm512_set1_epi16(0x00F0));
                    const __m256i b_pack = _mm512_cvtepi16_epi8(_mm512_and_si512(_mm512_or_si512(b_lo, b_hi), v_even_mask));
                    _mm256_storeu_si256((__m256i*)(blk_out + (off >> 1)), b_pack);
                }
            }
        }

        uint8_t f = 0u;
        if (sky_any_nz == 0ULL) f |= 1u;
        if (sky_any_lt15 == 0ULL) f |= 2u;
        if (blk_any_nz == 0ULL) f |= 4u;
        if (leak_any != 0ULL) f |= 8u;
        out_sec_flags[s] = f;
    }

    return GL_OK;
}

static inline int32_t gl_dot_i8_avx512_baseline(
    const int8_t* a,
    const int8_t* b,
    int32_t len,
    int32_t bias
) {
    __m512i acc = _mm512_setzero_si512();
    int32_t k = 0;
    while (k < len) {
        const int32_t rem = len - k;
        const __mmask64 km = (rem >= 64) ? ~0ULL : ((1ULL << (uint32_t)rem) - 1ULL);
        const __m512i va = _mm512_maskz_loadu_epi8(km, a + k);
        const __m512i vb = _mm512_maskz_loadu_epi8(km, b + k);
        const __m256i a_lo = _mm512_castsi512_si256(va);
        const __m256i b_lo = _mm512_castsi512_si256(vb);
        const __m256i a_hi = _mm512_extracti64x4_epi64(va, 1);
        const __m256i b_hi = _mm512_extracti64x4_epi64(vb, 1);
        const __m512i p_lo = _mm512_madd_epi16(_mm512_cvtepi8_epi16(a_lo), _mm512_cvtepi8_epi16(b_lo));
        const __m512i p_hi = _mm512_madd_epi16(_mm512_cvtepi8_epi16(a_hi), _mm512_cvtepi8_epi16(b_hi));
        acc = _mm512_add_epi32(acc, _mm512_add_epi32(p_lo, p_hi));
        k += 64;
    }
    return bias + _mm512_reduce_add_epi32(acc);
}

#if defined(__GNUC__) || defined(__clang__)
__attribute__((target("avx512f,avx512bw,avx512dq,avx512vl,avx512vnni")))
static int32_t gl_dot_s8s8_avx512_vnni(
    const int8_t* a,
    const int8_t* b,
    int32_t len,
    int32_t bias
) {
    /*
     * Exact signed int8 x signed int8 via VPDPBUSD (u8 * s8 -> s32):
     * u = (uint8_t)(a + 128) = a ^ 0x80 on active lanes only;
     * sum(a * b) = sum(u * b) - 128 * sum(b). Zero overflow for len <= 128.
     */
    const __m512i v_128 = _mm512_set1_epi8((char)0x80);
    const __m512i v_ones = _mm512_set1_epi8(1);
    __m512i acc = _mm512_setzero_si512();
    __m512i w_sum = _mm512_setzero_si512();
    int32_t k = 0;
    while (k < len) {
        const int32_t rem = len - k;
        const __mmask64 km = (rem >= 64) ? ~0ULL : ((1ULL << (uint32_t)rem) - 1ULL);
        const __m512i va = _mm512_maskz_loadu_epi8(km, a + k);
        const __m512i vb = _mm512_maskz_loadu_epi8(km, b + k);
        const __m512i vu = _mm512_maskz_add_epi8(km, va, v_128);
        acc = _mm512_dpbusd_epi32(acc, vu, vb);
        w_sum = _mm512_dpbusd_epi32(w_sum, v_ones, vb);
        k += 64;
    }
    return bias + _mm512_reduce_add_epi32(acc) - (128 * _mm512_reduce_add_epi32(w_sum));
}

__attribute__((target("avx512f,avx512bw,avx512dq,avx512vl,avx512vnni")))
static int32_t gl_dot_u8s8_avx512_vnni(
    const int8_t* nonneg_a,
    const int8_t* b,
    int32_t len,
    int32_t bias
) {
    /* ReLU activations are in [0, 127], so u8 == s8 and VPDPBUSD is exact directly. */
    __m512i acc = _mm512_setzero_si512();
    int32_t k = 0;
    while (k < len) {
        const int32_t rem = len - k;
        const __mmask64 km = (rem >= 64) ? ~0ULL : ((1ULL << (uint32_t)rem) - 1ULL);
        const __m512i va = _mm512_maskz_loadu_epi8(km, nonneg_a + k);
        const __m512i vb = _mm512_maskz_loadu_epi8(km, b + k);
        acc = _mm512_dpbusd_epi32(acc, va, vb);
        k += 64;
    }
    return bias + _mm512_reduce_add_epi32(acc);
}
#endif

int32_t gl_entity_k4_mlp_eval_batch_avx512(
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
    int32_t sh2,
    int32_t use_vnni
) {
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
#if !defined(__GNUC__) && !defined(__clang__)
    (void)use_vnni;
#endif

    int8_t a1[128];
    int8_t a2[128];
    int32_t logits[64];

    for (int32_t i = 0; i < n; i++) {
        const int8_t* xi = x_in + (size_t)i * (size_t)d_in;
        for (int32_t o = 0; o < h1; o++) {
            const int8_t* wo = w1 + (size_t)o * (size_t)d_in;
#if defined(__GNUC__) || defined(__clang__)
            int32_t acc = use_vnni ? gl_dot_s8s8_avx512_vnni(xi, wo, d_in, b1[o])
                                   : gl_dot_i8_avx512_baseline(xi, wo, d_in, b1[o]);
#else
            int32_t acc = gl_dot_i8_avx512_baseline(xi, wo, d_in, b1[o]);
#endif
            if (acc < 0) acc = 0;
            const int64_t sc = ((int64_t)acc * (int64_t)m1) >> (uint32_t)sh1;
            a1[o] = (int8_t)(sc > 127 ? 127 : sc);
        }
        for (int32_t o = 0; o < h2; o++) {
            const int8_t* wo = w2 + (size_t)o * (size_t)h1;
#if defined(__GNUC__) || defined(__clang__)
            int32_t acc = use_vnni ? gl_dot_u8s8_avx512_vnni(a1, wo, h1, b2[o])
                                   : gl_dot_i8_avx512_baseline(a1, wo, h1, b2[o]);
#else
            int32_t acc = gl_dot_i8_avx512_baseline(a1, wo, h1, b2[o]);
#endif
            if (acc < 0) acc = 0;
            const int64_t sc = ((int64_t)acc * (int64_t)m2) >> (uint32_t)sh2;
            a2[o] = (int8_t)(sc > 127 ? 127 : sc);
        }
        int32_t* dst = (out_logits != NULL) ? (out_logits + (size_t)i * (size_t)d_out) : logits;
        for (int32_t o = 0; o < d_out; o++) {
            const int8_t* wo = w3 + (size_t)o * (size_t)h2;
#if defined(__GNUC__) || defined(__clang__)
            dst[o] = use_vnni ? gl_dot_u8s8_avx512_vnni(a2, wo, h2, b3[o])
                              : gl_dot_i8_avx512_baseline(a2, wo, h2, b3[o]);
#else
            dst[o] = gl_dot_i8_avx512_baseline(a2, wo, h2, b3[o]);
#endif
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
} GlAvx512TrackerEntity64;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(GlAvx512TrackerEntity64) == 64, "GlAvx512TrackerEntity64 must be 64 bytes");
#endif

static inline int8_t gl_avx512_pack_degrees(float angle) {
    const float scaled = (angle * 256.0f) / 360.0f;
    const int32_t i = (int32_t)scaled;
    const int32_t fl = (scaled < (float)i) ? (i - 1) : i;
    return (int8_t)(fl & 0xFF);
}

int32_t gl_entity_tracker_eval_batch_avx512(
    const uint8_t* in_records64,
    uint8_t* out_flags,
    int32_t count
) {
    if (count == 0) {
        return GL_OK;
    }
    if (in_records64 == NULL || out_flags == NULL) {
        return GL_ERR_NULL;
    }
    if (count < 0) {
        return GL_ERR_INVALID_ARG;
    }

    const GlAvx512TrackerEntity64* recs = (const GlAvx512TrackerEntity64*)in_records64;
    const __m512d v_thresh = _mm512_set1_pd(7.62939453125E-6);
    const __m256 v_256 = _mm256_set1_ps(256.0f);
    const __m256 v_360 = _mm256_set1_ps(360.0f);
    const __m256i v_ff = _mm256_set1_epi32(0xFF);

    int32_t i = 0;
    for (; i + 8 <= count; i += 8) {
        const GlAvx512TrackerEntity64* r = recs + i;
        const __m512d cx = _mm512_setr_pd(r[0].cur_x, r[1].cur_x, r[2].cur_x, r[3].cur_x, r[4].cur_x, r[5].cur_x, r[6].cur_x, r[7].cur_x);
        const __m512d cy = _mm512_setr_pd(r[0].cur_y, r[1].cur_y, r[2].cur_y, r[3].cur_y, r[4].cur_y, r[5].cur_y, r[6].cur_y, r[7].cur_y);
        const __m512d cz = _mm512_setr_pd(r[0].cur_z, r[1].cur_z, r[2].cur_z, r[3].cur_z, r[4].cur_z, r[5].cur_z, r[6].cur_z, r[7].cur_z);
        const __m512d bx = _mm512_setr_pd(r[0].base_x, r[1].base_x, r[2].base_x, r[3].base_x, r[4].base_x, r[5].base_x, r[6].base_x, r[7].base_x);
        const __m512d by = _mm512_setr_pd(r[0].base_y, r[1].base_y, r[2].base_y, r[3].base_y, r[4].base_y, r[5].base_y, r[6].base_y, r[7].base_y);
        const __m512d bz = _mm512_setr_pd(r[0].base_z, r[1].base_z, r[2].base_z, r[3].base_z, r[4].base_z, r[5].base_z, r[6].base_z, r[7].base_z);

        const __m512d dx = _mm512_sub_pd(cx, bx);
        const __m512d dy = _mm512_sub_pd(cy, by);
        const __m512d dz = _mm512_sub_pd(cz, bz);
        /* Unfused mul+add matches scalar -ffp-contract=off bit-for-bit. */
        const __m512d d2 = _mm512_add_pd(_mm512_add_pd(_mm512_mul_pd(dx, dx), _mm512_mul_pd(dy, dy)), _mm512_mul_pd(dz, dz));
        const uint32_t moved_mask = (uint32_t)_mm512_cmp_pd_mask(d2, v_thresh, _CMP_GE_OQ);

        const __m256 yr_f = _mm256_setr_ps(r[0].y_rot, r[1].y_rot, r[2].y_rot, r[3].y_rot, r[4].y_rot, r[5].y_rot, r[6].y_rot, r[7].y_rot);
        const __m256 xr_f = _mm256_setr_ps(r[0].x_rot, r[1].x_rot, r[2].x_rot, r[3].x_rot, r[4].x_rot, r[5].x_rot, r[6].x_rot, r[7].x_rot);
        const __m256 hr_f = _mm256_setr_ps(r[0].y_head_rot, r[1].y_head_rot, r[2].y_head_rot, r[3].y_head_rot, r[4].y_head_rot, r[5].y_head_rot, r[6].y_head_rot, r[7].y_head_rot);

        const __m256i yr_q = _mm256_and_si256(_mm256_cvttps_epi32(_mm256_floor_ps(_mm256_div_ps(_mm256_mul_ps(yr_f, v_256), v_360))), v_ff);
        const __m256i xr_q = _mm256_and_si256(_mm256_cvttps_epi32(_mm256_floor_ps(_mm256_div_ps(_mm256_mul_ps(xr_f, v_256), v_360))), v_ff);
        const __m256i hr_q = _mm256_and_si256(_mm256_cvttps_epi32(_mm256_floor_ps(_mm256_div_ps(_mm256_mul_ps(hr_f, v_256), v_360))), v_ff);

        const __m256i last_yr = _mm256_setr_epi32(
            (int32_t)(uint8_t)r[0].last_y_rot, (int32_t)(uint8_t)r[1].last_y_rot, (int32_t)(uint8_t)r[2].last_y_rot, (int32_t)(uint8_t)r[3].last_y_rot,
            (int32_t)(uint8_t)r[4].last_y_rot, (int32_t)(uint8_t)r[5].last_y_rot, (int32_t)(uint8_t)r[6].last_y_rot, (int32_t)(uint8_t)r[7].last_y_rot
        );
        const __m256i last_xr = _mm256_setr_epi32(
            (int32_t)(uint8_t)r[0].last_x_rot, (int32_t)(uint8_t)r[1].last_x_rot, (int32_t)(uint8_t)r[2].last_x_rot, (int32_t)(uint8_t)r[3].last_x_rot,
            (int32_t)(uint8_t)r[4].last_x_rot, (int32_t)(uint8_t)r[5].last_x_rot, (int32_t)(uint8_t)r[6].last_x_rot, (int32_t)(uint8_t)r[7].last_x_rot
        );
        const __m256i last_hr = _mm256_setr_epi32(
            (int32_t)(uint8_t)r[0].last_y_head_rot, (int32_t)(uint8_t)r[1].last_y_head_rot, (int32_t)(uint8_t)r[2].last_y_head_rot, (int32_t)(uint8_t)r[3].last_y_head_rot,
            (int32_t)(uint8_t)r[4].last_y_head_rot, (int32_t)(uint8_t)r[5].last_y_head_rot, (int32_t)(uint8_t)r[6].last_y_head_rot, (int32_t)(uint8_t)r[7].last_y_head_rot
        );

        const uint32_t rot_mask = (uint32_t)(_mm256_cmpneq_epi32_mask(yr_q, last_yr) | _mm256_cmpneq_epi32_mask(xr_q, last_xr));
        const uint32_t head_mask = (uint32_t)_mm256_cmpneq_epi32_mask(hr_q, last_hr);

        for (int32_t k = 0; k < 8; k++) {
            const uint32_t bit = 1u << (uint32_t)k;
            uint8_t f = 0u;
            if ((moved_mask & bit) != 0u) f |= 1u;
            if ((rot_mask & bit) != 0u) f |= 2u;
            if ((head_mask & bit) != 0u) f |= 4u;
            out_flags[i + k] = f;
        }
    }

    for (; i < count; i++) {
        const GlAvx512TrackerEntity64 r = recs[i];
        const double dx = r.cur_x - r.base_x;
        const double dy = r.cur_y - r.base_y;
        const double dz = r.cur_z - r.base_z;
        uint8_t flags = (dx * dx + dy * dy + dz * dz >= 7.62939453125E-6) ? 1u : 0u;
        const int32_t yr = (int32_t)gl_avx512_pack_degrees(r.y_rot);
        const int32_t xr = (int32_t)gl_avx512_pack_degrees(r.x_rot);
        if (yr != (int32_t)r.last_y_rot || xr != (int32_t)r.last_x_rot) flags |= 2u;
        const int32_t hr = (int32_t)gl_avx512_pack_degrees(r.y_head_rot);
        if (hr != (int32_t)r.last_y_head_rot) flags |= 4u;
        out_flags[i] = flags;
    }
    return GL_OK;
}

/* =========================================================================
 * Single-pass MC 26.3 wire fast paths (AVX-512F/BW/VL, goldleaf-ADR-045 ZCR-05)
 * ========================================================================= */

void gl_wire_bswap_clamp_flat4_avx512(const uint8_t* src2048, uint8_t* dst2048, int32_t pal_len) {
    const __m512i v_bswap = _mm512_broadcast_i32x4(_mm_setr_epi8(
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8
    ));
    if (pal_len >= 16) {
        for (int32_t i = 0; i < 2048; i += 64) {
            const __m512i v = _mm512_loadu_si512((const void*)(src2048 + i));
            _mm512_storeu_si512((void*)(dst2048 + i), _mm512_shuffle_epi8(v, v_bswap));
        }
        return;
    }
    const __m512i v_nmask = _mm512_set1_epi8(0x0F);
    const __m512i v_pal = _mm512_set1_epi8((char)(uint8_t)pal_len);
    for (int32_t i = 0; i < 2048; i += 64) {
        const __m512i v = _mm512_loadu_si512((const void*)(src2048 + i));
        __m512i lo = _mm512_and_si512(v, v_nmask);
        __m512i hi = _mm512_and_si512(_mm512_srli_epi16(v, 4), v_nmask);
        lo = _mm512_maskz_mov_epi8(_mm512_cmplt_epu8_mask(lo, v_pal), lo);
        hi = _mm512_maskz_mov_epi8(_mm512_cmplt_epu8_mask(hi, v_pal), hi);
        const __m512i merged = _mm512_or_si512(lo, _mm512_slli_epi16(hi, 4));
        _mm512_storeu_si512((void*)(dst2048 + i), _mm512_shuffle_epi8(merged, v_bswap));
    }
}

void gl_wire_bswap_clamp_flat8_avx512(const uint8_t* src4096, uint8_t* dst4096, int32_t pal_len) {
    const __m512i v_bswap = _mm512_broadcast_i32x4(_mm_setr_epi8(
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8
    ));
    if (pal_len >= 256) {
        for (int32_t i = 0; i < 4096; i += 64) {
            const __m512i v = _mm512_loadu_si512((const void*)(src4096 + i));
            _mm512_storeu_si512((void*)(dst4096 + i), _mm512_shuffle_epi8(v, v_bswap));
        }
        return;
    }
    const __m512i v_pal = _mm512_set1_epi8((char)(uint8_t)pal_len);
    for (int32_t i = 0; i < 4096; i += 64) {
        const __m512i v = _mm512_loadu_si512((const void*)(src4096 + i));
        const __m512i clamped = _mm512_maskz_mov_epi8(_mm512_cmplt_epu8_mask(v, v_pal), v);
        _mm512_storeu_si512((void*)(dst4096 + i), _mm512_shuffle_epi8(clamped, v_bswap));
    }
}

void gl_wire_spread_flat1to4_avx512(const uint8_t* src512, uint8_t* dst2048) {
    const __m512i v_lut = _mm512_broadcast_i32x4(_mm_setr_epi8(
        0x00, 0x01, 0x10, 0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    ));
    const __m512i v_mask2 = _mm512_set1_epi8(0x03);
    const __m512i v_bswap = _mm512_broadcast_i32x4(_mm_setr_epi8(
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8
    ));
    const __m128i shuf_0 = _mm_setr_epi8(0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3);
    const __m128i shuf_1 = _mm_setr_epi8(4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 6, 6, 7, 7, 7, 7);
    const __m128i shuf_2 = _mm_setr_epi8(8, 8, 8, 8, 9, 9, 9, 9, 10, 10, 10, 10, 11, 11, 11, 11);
    const __m128i shuf_3 = _mm_setr_epi8(12, 12, 12, 12, 13, 13, 13, 13, 14, 14, 14, 14, 15, 15, 15, 15);
    const __mmask64 km_b1 = 0x2222222222222222ULL;
    const __mmask64 km_b2 = 0x4444444444444444ULL;
    const __mmask64 km_b3 = 0x8888888888888888ULL;
    /* 16 input bytes (128 1-bit voxels) -> 64 output bytes (8 big-endian u64 words). */
    for (int32_t i = 0; i < 512; i += 16) {
        const __m128i in16 = _mm_loadu_si128((const __m128i*)(src512 + i));
        const __m256i lo256 = _mm256_set_m128i(_mm_shuffle_epi8(in16, shuf_1), _mm_shuffle_epi8(in16, shuf_0));
        const __m256i hi256 = _mm256_set_m128i(_mm_shuffle_epi8(in16, shuf_3), _mm_shuffle_epi8(in16, shuf_2));
        const __m512i rep = _mm512_inserti64x4(_mm512_castsi256_si512(lo256), hi256, 1);
        __m512i pairs = _mm512_and_si512(rep, v_mask2);
        pairs = _mm512_mask_mov_epi8(pairs, km_b1, _mm512_and_si512(_mm512_srli_epi16(rep, 2), v_mask2));
        pairs = _mm512_mask_mov_epi8(pairs, km_b2, _mm512_and_si512(_mm512_srli_epi16(rep, 4), v_mask2));
        pairs = _mm512_mask_mov_epi8(pairs, km_b3, _mm512_and_si512(_mm512_srli_epi16(rep, 6), v_mask2));
        const __m512i nibs = _mm512_shuffle_epi8(v_lut, pairs);
        _mm512_storeu_si512((void*)(dst2048 + (i << 2)), _mm512_shuffle_epi8(nibs, v_bswap));
    }
}

void gl_wire_spread_flat2to4_avx512(const uint8_t* src1024, uint8_t* dst2048, int32_t pal_len) {
    uint8_t lut16[16];
    for (int32_t k = 0; k < 16; k++) {
        const int32_t v0 = k & 3;
        const int32_t v1 = (k >> 2) & 3;
        const uint8_t c0 = (uint8_t)(v0 < pal_len ? v0 : 0);
        const uint8_t c1 = (uint8_t)(v1 < pal_len ? v1 : 0);
        lut16[k] = (uint8_t)(c0 | (c1 << 4));
    }
    const __m512i v_lut = _mm512_broadcast_i32x4(_mm_loadu_si128((const __m128i*)lut16));
    const __m512i v_nmask = _mm512_set1_epi8(0x0F);
    const __m512i v_bswap = _mm512_broadcast_i32x4(_mm_setr_epi8(
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8
    ));
    /* 32 input bytes (128 2-bit voxels) -> 64 output bytes (8 big-endian u64 words). */
    for (int32_t i = 0; i < 1024; i += 32) {
        const __m128i q0 = _mm_loadu_si128((const __m128i*)(src1024 + i));
        const __m128i q1 = _mm_loadu_si128((const __m128i*)(src1024 + i + 16));
        const __m256i lo256 = _mm256_set_m128i(_mm_srli_si128(q0, 8), q0);
        const __m256i hi256 = _mm256_set_m128i(_mm_srli_si128(q1, 8), q1);
        const __m512i v = _mm512_inserti64x4(_mm512_castsi256_si512(lo256), hi256, 1);
        const __m512i lo_b = _mm512_shuffle_epi8(v_lut, _mm512_and_si512(v, v_nmask));
        const __m512i hi_b = _mm512_shuffle_epi8(v_lut, _mm512_and_si512(_mm512_srli_epi16(v, 4), v_nmask));
        const __m512i interleaved = _mm512_unpacklo_epi8(lo_b, hi_b);
        _mm512_storeu_si512((void*)(dst2048 + (i << 1)), _mm512_shuffle_epi8(interleaved, v_bswap));
    }
}

/* =========================================================================
 * ABI 4u: AVX-512F/BW/VL CRC-32C, LCP flat octant bitpack/unpack, SEC-DED
 * ========================================================================= */

uint32_t gl_crc32c_avx512(const uint8_t* data, int32_t len) {
    uint64_t crc = 0xFFFFFFFFULL;
    int32_t i = 0;
    while (i + 8 <= len) {
        uint64_t v = 0ULL;
        memcpy(&v, data + i, 8);
        crc = _mm_crc32_u64(crc, v);
        i += 8;
    }
    while (i < len) {
        crc = _mm_crc32_u8((uint32_t)crc, data[i]);
        i++;
    }
    return (uint32_t)(crc ^ 0xFFFFFFFFULL);
}

int32_t gl_lcp_pack_flat_octant_avx512(const uint8_t* indices64, int32_t bits, uint8_t* out_packed) {
    if (bits == 8) {
        _mm512_storeu_si512((void*)out_packed, _mm512_loadu_si512((const void*)indices64));
        return GL_OK;
    }
    if (bits == 1) {
        const __m512i v = _mm512_loadu_si512((const void*)indices64);
        const __m512i v_one = _mm512_set1_epi8(1);
        const uint64_t mask = (uint64_t)_mm512_cmpeq_epi8_mask(_mm512_and_si512(v, v_one), v_one);
        memcpy(out_packed, &mask, 8);
        return GL_OK;
    }
    return gl_lcp_pack_flat_octant_avx2(indices64, bits, out_packed);
}

int32_t gl_lcp_unpack_flat_octant_avx512(
    const uint8_t* slice,
    int32_t bits,
    const int32_t* palette,
    int32_t pal_len,
    int32_t* out_morton64
) {
    if (bits == 8) {
        const __m512i v_max = _mm512_set1_epi32(pal_len - 1);
        for (int32_t i = 0; i < 64; i += 16) {
            const __m512i v = _mm512_cvtepu8_epi32(_mm_loadu_si128((const __m128i*)(slice + i)));
            if (GL_UNLIKELY(_mm512_cmpgt_epi32_mask(v, v_max) != 0u)) {
                return GL_ERR_CORRUPT;
            }
            _mm512_storeu_si512((void*)(out_morton64 + i), _mm512_i32gather_epi32(v, palette, 4));
        }
        return GL_OK;
    }
    if (bits == 4) {
        const __m512i v_max = _mm512_set1_epi32(pal_len - 1);
        const __m128i v_nmask = _mm_set1_epi8(0x0F);
        for (int32_t i = 0; i < 32; i += 8) {
            const __m128i b8 = _mm_loadl_epi64((const __m128i*)(slice + i));
            const __m128i lo = _mm_and_si128(b8, v_nmask);
            const __m128i hi = _mm_and_si128(_mm_srli_epi16(b8, 4), v_nmask);
            const __m512i v = _mm512_cvtepu8_epi32(_mm_unpacklo_epi8(lo, hi));
            if (GL_UNLIKELY(_mm512_cmpgt_epi32_mask(v, v_max) != 0u)) {
                return GL_ERR_CORRUPT;
            }
            _mm512_storeu_si512((void*)(out_morton64 + (i << 1)), _mm512_i32gather_epi32(v, palette, 4));
        }
        return GL_OK;
    }
    return gl_lcp_unpack_flat_octant_avx2(slice, bits, palette, pal_len, out_morton64);
}

int32_t gl_lcp_secded_encode_batch_avx512(const int64_t* words, int32_t count, uint8_t* out_bytes) {
    return gl_lcp_secded_encode_batch_avx2(words, count, out_bytes);
}

int32_t gl_lcp_secded_decode_batch_avx512(
    const uint8_t* in_bytes,
    int32_t count,
    int64_t* out_words,
    int32_t* out_corrected1
) {
    return gl_lcp_secded_decode_batch_avx2(in_bytes, count, out_words, out_corrected1);
}

#endif /* __x86_64__ || _M_X64 */
