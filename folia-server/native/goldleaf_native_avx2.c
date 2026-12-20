/*
 * Isolated x86_64 AVX2 + BMI2 SIMD translation unit for libgoldleaf_native
 * (goldleaf-ADR-028 §3.3). Compiled separately with -mavx2 -mbmi2 -mfma and
 * dispatched only after CPUID verification in goldleaf_native_core.c.
 */

#include "goldleaf_native.h"

#if defined(__x86_64__) || defined(_M_X64)

#include <immintrin.h>
#include <stddef.h>
#include <string.h>

static const uint16_t kNibbleToRow16[16] = {
    0x0000u, 0x000Fu, 0x00F0u, 0x00FFu,
    0x0F00u, 0x0F0Fu, 0x0FF0u, 0x0FFFu,
    0xF000u, 0xF00Fu, 0xF0F0u, 0xF0FFu,
    0xFF00u, 0xFF0Fu, 0xFFF0u, 0xFFFFu
};

static inline uint32_t gl_mask_bits8_avx2(
    const int32_t* row8,
    const uint8_t* mask,
    int32_t mask_len,
    __m256i v_zero,
    __m256i v_neg1,
    __m256i v_safe_lim,
    __m256i v_len,
    __m256i v_ff
) {
    const __m256i v = _mm256_loadu_si256((const __m256i*)row8);
    const __m256i ge0 = _mm256_cmpgt_epi32(v, v_neg1);
    const __m256i lt_safe = _mm256_cmpgt_epi32(v_safe_lim, v);
    const __m256i gather_mask = _mm256_and_si256(ge0, lt_safe);
    const __m256i gathered = _mm256_mask_i32gather_epi32(v_zero, (const int*)mask, v, gather_mask, 1);
    const __m256i low_byte = _mm256_and_si256(gathered, v_ff);
    const __m256i eq0 = _mm256_cmpeq_epi32(low_byte, v_zero);
    uint32_t bits8 = (~(uint32_t)_mm256_movemask_ps(_mm256_castsi256_ps(eq0))) & 0xFFu;

    const __m256i lt_len = _mm256_cmpgt_epi32(v_len, v);
    const __m256i in_tail = _mm256_andnot_si256(lt_safe, _mm256_and_si256(ge0, lt_len));
    uint32_t tail_bits = (uint32_t)_mm256_movemask_ps(_mm256_castsi256_ps(in_tail));
    if (GL_UNLIKELY(tail_bits != 0u)) {
        while (tail_bits != 0u) {
            const uint32_t lane = (uint32_t)gl_ctz32(tail_bits);
            tail_bits &= (tail_bits - 1u);
            const int32_t id = row8[lane];
            if (id >= 0 && id < mask_len && mask[id] != 0u) {
                bits8 |= (1u << lane);
            }
        }
    }
    return bits8;
}

static inline void gl_build_bitplane_avx2(
    const int32_t* src_ids,
    const uint8_t* mask,
    int32_t mask_len,
    uint16_t out_plane[16][16]
) {
    if (mask_len <= 0) {
        memset(out_plane, 0, (size_t)16 * 16 * sizeof(uint16_t));
        return;
    }
    const __m256i v_zero = _mm256_setzero_si256();
    const __m256i v_neg1 = _mm256_set1_epi32(-1);
    const __m256i v_safe_lim = _mm256_set1_epi32(mask_len >= 4 ? (mask_len - 3) : 0);
    const __m256i v_len = _mm256_set1_epi32(mask_len);
    const __m256i v_ff = _mm256_set1_epi32(0xFF);

    for (int32_t y = 0; y < 16; y++) {
        for (int32_t z = 0; z < 16; z++) {
            const int32_t* row = src_ids + ((y << 8) | (z << 4));
            const uint32_t lo = gl_mask_bits8_avx2(row, mask, mask_len, v_zero, v_neg1, v_safe_lim, v_len, v_ff);
            const uint32_t hi = gl_mask_bits8_avx2(row + 8, mask, mask_len, v_zero, v_neg1, v_safe_lim, v_len, v_ff);
            out_plane[y][z] = (uint16_t)(lo | (hi << 8));
        }
    }
}

int32_t gl_antixray_octree_mask64_avx2(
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

    const __m256i v_air = _mm256_set1_epi32(air_id);
    uint64_t mask = 0ULL;

    /* Each 16-voxel X row splits into two 8-voxel AVX2 loads covering 4x4x4 sub-cubes. */
    for (int32_t y = 0; y < 16; y++) {
        const uint32_t sub_y = ((uint32_t)y >> 2) << 4;
        for (int32_t z = 0; z < 16; z++) {
            const uint32_t sub_yz = sub_y | (((uint32_t)z >> 2) << 2);
            const int32_t* row = block_ids + ((y << 8) | (z << 4));

            const __m256i lo = _mm256_loadu_si256((const __m256i*)row);
            const __m256i hi = _mm256_loadu_si256((const __m256i*)(row + 8));

            const uint32_t eq_lo = (uint32_t)_mm256_movemask_ps(_mm256_castsi256_ps(_mm256_cmpeq_epi32(lo, v_air)));
            const uint32_t eq_hi = (uint32_t)_mm256_movemask_ps(_mm256_castsi256_ps(_mm256_cmpeq_epi32(hi, v_air)));

            const uint32_t neq_lo = (~eq_lo) & 0xFFu;
            const uint32_t neq_hi = (~eq_hi) & 0xFFu;

            if ((neq_lo & 0x0Fu) != 0u) mask |= 1ULL << (sub_yz | 0u);
            if ((neq_lo & 0xF0u) != 0u) mask |= 1ULL << (sub_yz | 1u);
            if ((neq_hi & 0x0Fu) != 0u) mask |= 1ULL << (sub_yz | 2u);
            if ((neq_hi & 0xF0u) != 0u) mask |= 1ULL << (sub_yz | 3u);
        }
    }

    *out_mask = mask;
    return GL_OK;
}

static inline int gl_is_opaque_id(int32_t id, const uint8_t* opaque_mask, int32_t opaque_mask_len) {
    return (uint32_t)id < (uint32_t)opaque_mask_len && opaque_mask[id] != 0u;
}

int32_t gl_antixray_obfuscate_mode1_avx2(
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
    const int need_copy = (dst_ids != src_ids);
    if (octree_mask64 == 0ULL || hidden_ore_mask_len == 0) {
        if (need_copy) {
            memcpy(dst_ids, src_ids, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
        }
        out_stats3[0] = sub_cubes_evaluated;
        out_stats3[1] = sub_cubes_skipped;
        out_stats3[2] = 0;
        return GL_OK;
    }

    const __m256i v_zero = _mm256_setzero_si256();
    const __m256i v_neg1 = _mm256_set1_epi32(-1);
    const __m256i v_ore_safe = _mm256_set1_epi32(hidden_ore_mask_len >= 4 ? (hidden_ore_mask_len - 3) : 0);
    const __m256i v_ore_len = _mm256_set1_epi32(hidden_ore_mask_len);
    const __m256i v_ff = _mm256_set1_epi32(0xFF);
    const uint16_t interior_x_mask = assume_boundary_opaque ? 0xFFFFu : 0x7FFEu;

    int32_t blocks_obfuscated = 0;

    /* Single-pass fused copy + AVX2 hidden_ore_mask scan; check 6-neighbor opacity only for actual ores. */
    for (int32_t y = 0; y < 16; y++) {
        const int y_boundary_skip = (!assume_boundary_opaque && (y == 0 || y == 15));
        const uint32_t sub_y = ((uint32_t)y >> 2) << 4;
        for (int32_t z = 0; z < 16; z++) {
            const int32_t row_offset = (y << 8) | (z << 4);
            const int32_t* src_row = src_ids + row_offset;
            int32_t* dst_row = dst_ids + row_offset;
            if (need_copy) {
                _mm256_storeu_si256((__m256i*)dst_row, _mm256_loadu_si256((const __m256i*)src_row));
                _mm256_storeu_si256((__m256i*)(dst_row + 8), _mm256_loadu_si256((const __m256i*)(src_row + 8)));
            }
            if (y_boundary_skip || (!assume_boundary_opaque && (z == 0 || z == 15))) {
                continue;
            }
            const uint32_t sub_yz = sub_y | (((uint32_t)z >> 2) << 2);
            const uint16_t active_x = (uint16_t)(kNibbleToRow16[(octree_mask64 >> sub_yz) & 0xFu] & interior_x_mask);
            if (active_x == 0u) {
                continue;
            }
            uint32_t ore_bits = 0u;
            if ((active_x & 0x00FFu) != 0u) {
                ore_bits |= gl_mask_bits8_avx2(src_row, hidden_ore_mask, hidden_ore_mask_len, v_zero, v_neg1, v_ore_safe, v_ore_len, v_ff);
            }
            if ((active_x & 0xFF00u) != 0u) {
                ore_bits |= gl_mask_bits8_avx2(src_row + 8, hidden_ore_mask, hidden_ore_mask_len, v_zero, v_neg1, v_ore_safe, v_ore_len, v_ff) << 8;
            }
            uint32_t cand = ore_bits & (uint32_t)active_x;
            while (cand != 0u) {
                const int32_t x = gl_ctz32(cand);
                cand &= (cand - 1u);
                const int32_t idx = row_offset | x;
                if ((x == 0 || gl_is_opaque_id(src_ids[idx - 1], opaque_mask, opaque_mask_len))
                    && (x == 15 || gl_is_opaque_id(src_ids[idx + 1], opaque_mask, opaque_mask_len))
                    && (z == 0 || gl_is_opaque_id(src_ids[idx - 16], opaque_mask, opaque_mask_len))
                    && (z == 15 || gl_is_opaque_id(src_ids[idx + 16], opaque_mask, opaque_mask_len))
                    && (y == 0 || gl_is_opaque_id(src_ids[idx - 256], opaque_mask, opaque_mask_len))
                    && (y == 15 || gl_is_opaque_id(src_ids[idx + 256], opaque_mask, opaque_mask_len))) {
                    dst_row[x] = replacement_id;
                    blocks_obfuscated++;
                }
            }
        }
    }

    out_stats3[0] = sub_cubes_evaluated;
    out_stats3[1] = sub_cubes_skipped;
    out_stats3[2] = blocks_obfuscated;
    return GL_OK;
}

int32_t gl_antixray_obfuscate_mode2_avx2(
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
        if (dst_ids != src_ids) {
            memcpy(dst_ids, src_ids, (size_t)GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
        }
        out_stats3[0] = sub_cubes_evaluated;
        out_stats3[1] = sub_cubes_skipped;
        out_stats3[2] = 0;
        return GL_OK;
    }

    uint16_t opaque_plane[16][16];
    gl_build_bitplane_avx2(src_ids, opaque_mask, opaque_mask_len, opaque_plane);

    const uint16_t b_row = assume_boundary_opaque ? 0xFFFFu : 0x0000u;
    const uint16_t b_lo = assume_boundary_opaque ? 0x0001u : 0x0000u;
    const uint16_t b_hi = assume_boundary_opaque ? 0x8000u : 0x0000u;
    const int is_pow2 = (replacement_len & (replacement_len - 1)) == 0;
    const int need_copy = (dst_ids != src_ids);

    const __m256i v_golden = _mm256_set1_epi32((int32_t)0x9E3779B9u);
    const __m256i v_rep_mask = _mm256_set1_epi32(replacement_len - 1);
    const __m256i v_x_lo = _mm256_setr_epi32(0, 1, 2, 3, 4, 5, 6, 7);
    const __m256i v_x_hi = _mm256_setr_epi32(8, 9, 10, 11, 12, 13, 14, 15);
    const __m256i v_x31_lo = _mm256_setr_epi32(0, 31, 62, 93, 124, 155, 186, 217);
    const __m256i v_x31_hi = _mm256_setr_epi32(248, 279, 310, 341, 372, 403, 434, 465);
    const __m256i v_bit_mask = _mm256_setr_epi32(1, 2, 4, 8, 16, 32, 64, 128);

    int32_t blocks_obfuscated = 0;

    for (int32_t y = 0; y < 16; y++) {
        const uint32_t sub_y = ((uint32_t)y >> 2) << 4;
        const int32_t y17 = y * 17;
        for (int32_t z = 0; z < 16; z++) {
            const int32_t row_offset = (y << 8) | (z << 4);
            const int32_t* src_row = src_ids + row_offset;
            int32_t* dst_row = dst_ids + row_offset;

            const uint32_t sub_yz = sub_y | (((uint32_t)z >> 2) << 2);
            const uint16_t active_x = kNibbleToRow16[(octree_mask64 >> sub_yz) & 0xFu];
            const uint16_t cur = opaque_plane[y][z];
            const uint16_t xm = (uint16_t)((cur << 1) | b_lo);
            const uint16_t xp = (uint16_t)((cur >> 1) | b_hi);
            const uint16_t zm = (z > 0) ? opaque_plane[y][z - 1] : b_row;
            const uint16_t zp = (z < 15) ? opaque_plane[y][z + 1] : b_row;
            const uint16_t ym = (y > 0) ? opaque_plane[y - 1][z] : b_row;
            const uint16_t yp = (y < 15) ? opaque_plane[y + 1][z] : b_row;
            const uint16_t obf = (uint16_t)(cur & xm & xp & zm & zp & ym & yp & active_x);

            if (obf == 0u) {
                if (need_copy) {
                    _mm256_storeu_si256((__m256i*)dst_row, _mm256_loadu_si256((const __m256i*)src_row));
                    _mm256_storeu_si256((__m256i*)(dst_row + 8), _mm256_loadu_si256((const __m256i*)(src_row + 8)));
                }
                continue;
            }

            blocks_obfuscated += gl_popcount32((uint32_t)obf);

            if (is_pow2) {
                const __m256i v_row = _mm256_set1_epi32(row_offset);
                const __m256i v_yz = _mm256_set1_epi32(y17 + z * 13);

                const uint32_t obf_lo = (uint32_t)(obf & 0xFFu);
                if (obf_lo != 0u) {
                    const __m256i v_idx = _mm256_add_epi32(v_row, v_x_lo);
                    const __m256i v_hash = _mm256_xor_si256(
                        _mm256_mullo_epi32(v_idx, v_golden),
                        _mm256_add_epi32(v_yz, v_x31_lo)
                    );
                    const __m256i v_rem = _mm256_and_si256(v_hash, v_rep_mask);
                    const __m256i v_repl = _mm256_i32gather_epi32(replacement_ids, v_rem, 4);
                    const __m256i v_m = _mm256_cmpeq_epi32(
                        _mm256_and_si256(_mm256_set1_epi32((int32_t)obf_lo), v_bit_mask),
                        v_bit_mask
                    );
                    const __m256i v_src = _mm256_loadu_si256((const __m256i*)src_row);
                    _mm256_storeu_si256((__m256i*)dst_row, _mm256_blendv_epi8(v_src, v_repl, v_m));
                } else if (need_copy) {
                    _mm256_storeu_si256((__m256i*)dst_row, _mm256_loadu_si256((const __m256i*)src_row));
                }

                const uint32_t obf_hi = (uint32_t)(obf >> 8);
                if (obf_hi != 0u) {
                    const __m256i v_idx = _mm256_add_epi32(v_row, v_x_hi);
                    const __m256i v_hash = _mm256_xor_si256(
                        _mm256_mullo_epi32(v_idx, v_golden),
                        _mm256_add_epi32(v_yz, v_x31_hi)
                    );
                    const __m256i v_rem = _mm256_and_si256(v_hash, v_rep_mask);
                    const __m256i v_repl = _mm256_i32gather_epi32(replacement_ids, v_rem, 4);
                    const __m256i v_m = _mm256_cmpeq_epi32(
                        _mm256_and_si256(_mm256_set1_epi32((int32_t)obf_hi), v_bit_mask),
                        v_bit_mask
                    );
                    const __m256i v_src = _mm256_loadu_si256((const __m256i*)(src_row + 8));
                    _mm256_storeu_si256((__m256i*)(dst_row + 8), _mm256_blendv_epi8(v_src, v_repl, v_m));
                } else if (need_copy) {
                    _mm256_storeu_si256((__m256i*)(dst_row + 8), _mm256_loadu_si256((const __m256i*)(src_row + 8)));
                }
            } else {
                if (need_copy) {
                    _mm256_storeu_si256((__m256i*)dst_row, _mm256_loadu_si256((const __m256i*)src_row));
                    _mm256_storeu_si256((__m256i*)(dst_row + 8), _mm256_loadu_si256((const __m256i*)(src_row + 8)));
                }
                const int32_t yz_term = y17 + z * 13;
                uint32_t bits = (uint32_t)obf;
                while (bits != 0u) {
                    const uint32_t x = (uint32_t)gl_ctz32(bits);
                    bits &= (bits - 1u);
                    const int32_t idx = row_offset | (int32_t)x;
                    const uint32_t hash_u = ((uint32_t)idx * 0x9E3779B9u) ^ (uint32_t)((int32_t)x * 31 + yz_term);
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
    out_stats3[2] = blocks_obfuscated;
    return GL_OK;
}

int32_t gl_lca_encode_flat_bitpack_avx2(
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
        const int need_check = pal_len < 16;
        const uint64_t add_val = (uint64_t)(16 - pal_len) * 0x0101010101010101ULL;
        for (int32_t w = 0; w < 256; w++) {
            const uint64_t word = (uint64_t)storage_raw[w];
            if (word != 0ULL) {
                if (need_check) {
                    const uint64_t even = word & 0x0F0F0F0F0F0F0F0FULL;
                    const uint64_t odd = (word >> 4) & 0x0F0F0F0F0F0F0F0FULL;
                    if ((((even + add_val) | (odd + add_val)) & 0x1010101010101010ULL) != 0ULL) {
                        return GL_ERR_BOUNDS;
                    }
                }
                const int32_t base_idx = w << 4;
                if ((word & 0xFFFFULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx] & 63);
                if ((word & 0xFFFF0000ULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 4] & 63);
                if ((word & 0xFFFF00000000ULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 8] & 63);
                if ((word & 0xFFFF000000000000ULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 12] & 63);
            }
            memcpy(dst_base + ((size_t)w << 3), &word, sizeof(uint64_t));
        }
        *out_octree_mask64 = octree_mask64;
        return GL_OK;
    }

    if (storage_bits == 5 && flat_bits == 5) {
        /* 12 entries/long = 60 useful bits = 3 exact 4-voxel octant groups. */
        const int need_check = pal_len < 32;
        const uint64_t ones = 0x0004010040100401ULL;
        const uint64_t lane_mask = ones * 0x1FULL;
        const uint64_t carry_bit = ones << 5;
        const uint64_t add_val = ones * (uint64_t)(32 - pal_len);
        const uint64_t used_mask = (1ULL << 60) - 1ULL;

        unsigned __int128 acc = 0;
        int32_t acc_bits = 0;
        uint8_t* dst_ptr = dst_base;

        for (int32_t w = 0; w < 341; w++) {
            const uint64_t word = ((uint64_t)storage_raw[w]) & used_mask;
            if (word != 0ULL) {
                if (need_check) {
                    const uint64_t even = word & lane_mask;
                    const uint64_t odd = (word >> 5) & lane_mask;
                    if ((((even + add_val) | (odd + add_val)) & carry_bit) != 0ULL) {
                        return GL_ERR_BOUNDS;
                    }
                }
                const int32_t base_idx = w * 12;
                if ((word & 0xFFFFFULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx] & 63);
                if (((word >> 20) & 0xFFFFFULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx + 4] & 63);
                if (((word >> 40) & 0xFFFFFULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx + 8] & 63);
            }
            acc |= ((unsigned __int128)word) << (uint32_t)acc_bits;
            acc_bits += 60;
            if (acc_bits >= 64) {
                const uint64_t lo = (uint64_t)acc;
                memcpy(dst_ptr, &lo, sizeof(uint64_t));
                dst_ptr += 8;
                acc >>= 64;
                acc_bits -= 64;
            }
        }
        /* Final partial long (4092..4095 = 4 entries = 20 bits). */
        const uint64_t last_word = ((uint64_t)storage_raw[341]) & 0xFFFFFULL;
        if (last_word != 0ULL) {
            if (need_check) {
                const uint64_t even = last_word & lane_mask;
                const uint64_t odd = (last_word >> 5) & lane_mask;
                if ((((even + add_val) | (odd + add_val)) & carry_bit) != 0ULL) {
                    return GL_ERR_BOUNDS;
                }
            }
            octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[4092] & 63);
        }
        acc |= ((unsigned __int128)last_word) << (uint32_t)acc_bits;
        acc_bits += 20;
        while (acc_bits >= 64) {
            const uint64_t lo = (uint64_t)acc;
            memcpy(dst_ptr, &lo, sizeof(uint64_t));
            dst_ptr += 8;
            acc >>= 64;
            acc_bits -= 64;
        }
        while (acc_bits > 0) {
            *dst_ptr++ = (uint8_t)(acc & 0xFFu);
            acc >>= 8;
            acc_bits -= 8;
        }
        *out_octree_mask64 = octree_mask64;
        return GL_OK;
    }

    if (storage_bits == 8 && flat_bits == 8) {
        const int need_check = pal_len < 256;
        const uint64_t ones = 0x0001000100010001ULL;
        const uint64_t carry_bit = ones << 8;
        const uint64_t add_val = ones * (uint64_t)(256 - pal_len);
        for (int32_t w = 0; w < 512; w++) {
            const uint64_t word = (uint64_t)storage_raw[w];
            if (word != 0ULL) {
                if (need_check) {
                    const uint64_t even = word & 0x00FF00FF00FF00FFULL;
                    const uint64_t odd = (word >> 8) & 0x00FF00FF00FF00FFULL;
                    if ((((even + add_val) | (odd + add_val)) & carry_bit) != 0ULL) {
                        return GL_ERR_BOUNDS;
                    }
                }
                const int32_t base_idx = w << 3;
                if ((word & 0xFFFFFFFFULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx] & 63);
                if ((word >> 32) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 4] & 63);
            }
            memcpy(dst_base + ((size_t)w << 3), &word, sizeof(uint64_t));
        }
        *out_octree_mask64 = octree_mask64;
        return GL_OK;
    }

    if ((storage_bits == 6 && flat_bits == 6) || (storage_bits == 7 && flat_bits == 7)) {
        const uint64_t entry_mask = (1ULL << (uint32_t)storage_bits) - 1ULL;
        const int32_t full_bits = entries_per_long * storage_bits;
        const uint64_t used_mask = (1ULL << (uint32_t)full_bits) - 1ULL;
        unsigned __int128 acc = 0;
        int32_t acc_bits = 0;
        uint8_t* dst_ptr = dst_base;
        int32_t vox = 0;

        for (int32_t w = 0; w < expected_longs && vox < GOLDLEAF_SECTION_VOXELS; w++) {
            const int32_t count = (GOLDLEAF_SECTION_VOXELS - vox < entries_per_long)
                ? (GOLDLEAF_SECTION_VOXELS - vox) : entries_per_long;
            const int32_t bits_in_word = count * storage_bits;
            const uint64_t wmask = (count == entries_per_long) ? used_mask : ((1ULL << (uint32_t)bits_in_word) - 1ULL);
            const uint64_t word = ((uint64_t)storage_raw[w]) & wmask;
            if (word != 0ULL) {
                uint64_t tmp = word;
                for (int32_t k = 0; k < count; k++) {
                    const int32_t val = (int32_t)(tmp & entry_mask);
                    tmp >>= (uint32_t)storage_bits;
                    if (val >= pal_len) {
                        return GL_ERR_BOUNDS;
                    }
                    if (val != 0) {
                        octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[vox + k] & 63);
                    }
                }
            }
            acc |= ((unsigned __int128)word) << (uint32_t)acc_bits;
            acc_bits += bits_in_word;
            while (acc_bits >= 64) {
                const uint64_t lo = (uint64_t)acc;
                memcpy(dst_ptr, &lo, sizeof(uint64_t));
                dst_ptr += 8;
                acc >>= 64;
                acc_bits -= 64;
            }
            vox += count;
        }
        while (acc_bits > 0) {
            *dst_ptr++ = (uint8_t)(acc & 0xFFu);
            acc >>= 8;
            acc_bits -= 8;
        }
        *out_octree_mask64 = octree_mask64;
        return GL_OK;
    }

    return gl_lca_encode_flat_bitpack_scalar(
        storage_raw, storage_raw_len, storage_bits, flat_bits, pal_len,
        yzx_to_octant6, yzx_lut_len, out_buf, out_offset, out_buf_len, out_octree_mask64
    );
}

int32_t gl_lca_unpack_flat_ordinals_avx2(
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

    if (flat_bits == 8) {
        const __m256i v_pal = _mm256_set1_epi32(pal_len);
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i += 8) {
            const __m128i raw8 = _mm_loadl_epi64((const __m128i*)(flat_payload + i));
            const __m256i v = _mm256_cvtepu8_epi32(raw8);
            const __m256i in_range = _mm256_cmpgt_epi32(v_pal, v);
            const __m256i clamped = _mm256_and_si256(v, in_range);
            _mm256_storeu_si256((__m256i*)(out_yzx + i), clamped);
        }
        return GL_OK;
    }

    if (flat_bits == 4) {
        const __m256i v_pal = _mm256_set1_epi32(pal_len);
        const __m256i v_mask = _mm256_set1_epi32(0x0F);
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i += 16) {
            /* 8 bytes = 16 nibbles -> expand to 16 int32 ordinals. */
            const __m128i raw8 = _mm_loadl_epi64((const __m128i*)(flat_payload + (i >> 1)));
            const __m256i bytes = _mm256_cvtepu8_epi32(raw8);
            const __m256i lo_nib = _mm256_and_si256(bytes, v_mask);
            const __m256i hi_nib = _mm256_srli_epi32(bytes, 4);

            /* Interleave lo_nib and hi_nib in order [lo0, hi0, lo1, hi1, ...]. */
            const __m256i lo_01_45 = _mm256_unpacklo_epi32(lo_nib, hi_nib);
            const __m256i hi_23_67 = _mm256_unpackhi_epi32(lo_nib, hi_nib);
            const __m256i first8 = _mm256_permute2x128_si256(lo_01_45, hi_23_67, 0x20);
            const __m256i next8 = _mm256_permute2x128_si256(lo_01_45, hi_23_67, 0x31);

            const __m256i clamped0 = _mm256_and_si256(first8, _mm256_cmpgt_epi32(v_pal, first8));
            const __m256i clamped1 = _mm256_and_si256(next8, _mm256_cmpgt_epi32(v_pal, next8));
            _mm256_storeu_si256((__m256i*)(out_yzx + i), clamped0);
            _mm256_storeu_si256((__m256i*)(out_yzx + i + 8), clamped1);
        }
        return GL_OK;
    }

    if (flat_bits >= 1 && flat_bits <= 7) {
        /*
         * General 8-wide AVX2 bit-unpack for flat_bits in {1, 2, 3, 5, 6, 7}:
         * 8 voxels span exactly flat_bits bytes (<= 7 bytes). Broadcast 8 bytes into both
         * 128-bit lanes, pshufb each voxel's 1-2 covering bytes into its 32-bit lane, then
         * apply variable right shift + mask + palette clamp. Final 56 voxels run scalar so
         * the 8-byte load never reads past required_bytes under ASan.
         */
        int8_t shuf_bytes[32];
        int32_t shift_arr[8];
        for (int32_t k = 0; k < 8; k++) {
            const int32_t bit = k * flat_bits;
            const int32_t lo_b = bit >> 3;
            const int32_t sh = bit & 7;
            shift_arr[k] = sh;
            shuf_bytes[k * 4 + 0] = (int8_t)lo_b;
            shuf_bytes[k * 4 + 1] = (int8_t)((sh + flat_bits > 8) ? (lo_b + 1) : 0x80);
            shuf_bytes[k * 4 + 2] = (int8_t)0x80;
            shuf_bytes[k * 4 + 3] = (int8_t)0x80;
        }
        const __m256i v_shuf = _mm256_loadu_si256((const __m256i*)shuf_bytes);
        const __m256i v_shifts = _mm256_loadu_si256((const __m256i*)shift_arr);
        const __m256i v_mask = _mm256_set1_epi32((1 << flat_bits) - 1);
        const __m256i v_pal = _mm256_set1_epi32(pal_len);

        const int32_t simd_limit = GOLDLEAF_SECTION_VOXELS - 64; /* byte_start + 8 <= required_bytes even for 1-bit */
        int32_t byte_pos = 0;
        for (int32_t i = 0; i <= simd_limit; i += 8) {
            const __m128i raw8 = _mm_loadl_epi64((const __m128i*)(flat_payload + byte_pos));
            const __m256i bcast = _mm256_broadcastq_epi64(raw8);
            const __m256i lanes = _mm256_shuffle_epi8(bcast, v_shuf);
            const __m256i shifted = _mm256_and_si256(_mm256_srlv_epi32(lanes, v_shifts), v_mask);
            const __m256i clamped = _mm256_and_si256(shifted, _mm256_cmpgt_epi32(v_pal, shifted));
            _mm256_storeu_si256((__m256i*)(out_yzx + i), clamped);
            byte_pos += flat_bits;
        }

        const uint32_t mask = (1u << (uint32_t)flat_bits) - 1u;
        for (int32_t i = simd_limit + 8; i < GOLDLEAF_SECTION_VOXELS; i++) {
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

static inline int32_t gl_hsum_epi32_avx2(__m256i v) {
    const __m128i lo = _mm256_castsi256_si128(v);
    const __m128i hi = _mm256_extracti128_si256(v, 1);
    __m128i s = _mm_add_epi32(lo, hi);
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, _MM_SHUFFLE(1, 0, 3, 2)));
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, _MM_SHUFFLE(2, 3, 0, 1)));
    return _mm_cvtsi128_si32(s);
}

/* Exact signed int8 x int8 dot product: cvtepi8_epi16 + pmaddwd (zero saturation). */
static inline int32_t gl_dot_s8s8_avx2(const int8_t* a, const int8_t* b, int32_t len, int32_t bias) {
    __m256i acc = _mm256_setzero_si256();
    int32_t k = 0;
    for (; k + 16 <= len; k += 16) {
        const __m128i va8 = _mm_loadu_si128((const __m128i*)(a + k));
        const __m128i vb8 = _mm_loadu_si128((const __m128i*)(b + k));
        const __m256i va16 = _mm256_cvtepi8_epi16(va8);
        const __m256i vb16 = _mm256_cvtepi8_epi16(vb8);
        acc = _mm256_add_epi32(acc, _mm256_madd_epi16(va16, vb16));
    }
    int32_t sum = bias + gl_hsum_epi32_avx2(acc);
    for (; k < len; k++) {
        sum += (int32_t)a[k] * (int32_t)b[k];
    }
    return sum;
}

/*
 * Exact non-negative int8 [0..127] x signed int8 [-128..127] dot product using
 * vpmaddubsw + vpmaddwd: 32 MACs per iteration. Pair sums lie in [-32512, +32258],
 * strictly within signed int16 [-32768, +32767], so saturation is impossible.
 */
static inline int32_t gl_dot_u7s8_avx2(const int8_t* nonneg_a, const int8_t* b, int32_t len, int32_t bias) {
    __m256i acc = _mm256_setzero_si256();
    const __m256i ones = _mm256_set1_epi16(1);
    int32_t k = 0;
    for (; k + 32 <= len; k += 32) {
        const __m256i va = _mm256_loadu_si256((const __m256i*)(nonneg_a + k));
        const __m256i vb = _mm256_loadu_si256((const __m256i*)(b + k));
        const __m256i prod16 = _mm256_maddubs_epi16(va, vb);
        acc = _mm256_add_epi32(acc, _mm256_madd_epi16(prod16, ones));
    }
    int32_t sum = bias + gl_hsum_epi32_avx2(acc);
    for (; k < len; k++) {
        sum += (int32_t)nonneg_a[k] * (int32_t)b[k];
    }
    return sum;
}

int32_t gl_entity_k4_mlp_eval_batch_avx2(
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

    int8_t a1[128];
    int8_t a2[128];
    int32_t logits[64];

    for (int32_t i = 0; i < n; i++) {
        const int8_t* xi = x_in + (size_t)i * (size_t)d_in;
        for (int32_t o = 0; o < h1; o++) {
            int32_t acc = gl_dot_s8s8_avx2(xi, w1 + (size_t)o * (size_t)d_in, d_in, b1[o]);
            if (acc < 0) acc = 0;
            const int64_t sc = ((int64_t)acc * (int64_t)m1) >> (uint32_t)sh1;
            a1[o] = (int8_t)(sc > 127 ? 127 : sc);
        }
        for (int32_t o = 0; o < h2; o++) {
            int32_t acc = gl_dot_u7s8_avx2(a1, w2 + (size_t)o * (size_t)h1, h1, b2[o]);
            if (acc < 0) acc = 0;
            const int64_t sc = ((int64_t)acc * (int64_t)m2) >> (uint32_t)sh2;
            a2[o] = (int8_t)(sc > 127 ? 127 : sc);
        }
        int32_t* dst = (out_logits != NULL) ? (out_logits + (size_t)i * (size_t)d_out) : logits;
        for (int32_t o = 0; o < d_out; o++) {
            dst[o] = gl_dot_u7s8_avx2(a2, w3 + (size_t)o * (size_t)h2, h2, b3[o]);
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

/* =========================================================================
 * Single-pass MC 26.3 wire fast paths (AVX2, goldleaf-ADR-045 ZCR-05)
 * ========================================================================= */

void gl_wire_bswap_clamp_flat4_avx2(const uint8_t* src2048, uint8_t* dst2048, int32_t pal_len) {
    const __m256i v_bswap = _mm256_setr_epi8(
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8,
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8
    );
    if (pal_len >= 16) {
        for (int32_t i = 0; i < 2048; i += 32) {
            const __m256i v = _mm256_loadu_si256((const __m256i*)(src2048 + i));
            _mm256_storeu_si256((__m256i*)(dst2048 + i), _mm256_shuffle_epi8(v, v_bswap));
        }
        return;
    }
    const __m256i v_nmask = _mm256_set1_epi8(0x0F);
    const __m256i v_pal = _mm256_set1_epi8((char)pal_len);
    for (int32_t i = 0; i < 2048; i += 32) {
        const __m256i v = _mm256_loadu_si256((const __m256i*)(src2048 + i));
        __m256i lo = _mm256_and_si256(v, v_nmask);
        __m256i hi = _mm256_and_si256(_mm256_srli_epi16(v, 4), v_nmask);
        lo = _mm256_and_si256(lo, _mm256_cmpgt_epi8(v_pal, lo));
        hi = _mm256_and_si256(hi, _mm256_cmpgt_epi8(v_pal, hi));
        const __m256i merged = _mm256_or_si256(lo, _mm256_slli_epi16(hi, 4));
        _mm256_storeu_si256((__m256i*)(dst2048 + i), _mm256_shuffle_epi8(merged, v_bswap));
    }
}

void gl_wire_bswap_clamp_flat8_avx2(const uint8_t* src4096, uint8_t* dst4096, int32_t pal_len) {
    const __m256i v_bswap = _mm256_setr_epi8(
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8,
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8
    );
    if (pal_len >= 256) {
        for (int32_t i = 0; i < 4096; i += 32) {
            const __m256i v = _mm256_loadu_si256((const __m256i*)(src4096 + i));
            _mm256_storeu_si256((__m256i*)(dst4096 + i), _mm256_shuffle_epi8(v, v_bswap));
        }
        return;
    }
    const __m256i v_max = _mm256_set1_epi8((char)(uint8_t)(pal_len - 1));
    for (int32_t i = 0; i < 4096; i += 32) {
        const __m256i v = _mm256_loadu_si256((const __m256i*)(src4096 + i));
        const __m256i valid = _mm256_cmpeq_epi8(_mm256_min_epu8(v, v_max), v);
        const __m256i clamped = _mm256_and_si256(v, valid);
        _mm256_storeu_si256((__m256i*)(dst4096 + i), _mm256_shuffle_epi8(clamped, v_bswap));
    }
}

void gl_wire_spread_flat1to4_avx2(const uint8_t* src512, uint8_t* dst2048) {
    const __m256i v_lut = _mm256_setr_epi8(
        0x00, 0x01, 0x10, 0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0x00, 0x01, 0x10, 0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    );
    const __m256i v_mask2 = _mm256_set1_epi8(0x03);
    const __m256i v_bswap = _mm256_setr_epi8(
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8,
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8
    );
    /* 8 input bytes (64 1-bit voxels) -> 32 output bytes (4 big-endian u64 words). */
    for (int32_t i = 0; i < 512; i += 8) {
        const __m128i in8 = _mm_loadl_epi64((const __m128i*)(src512 + i));
        /* Spread each input byte b[0..7] into 4 copies inside 256-bit lane order:
         * low 128b: [b0,b0,b0,b0, b1,b1,b1,b1, b2,b2,b2,b2, b3,b3,b3,b3]
         * hi  128b: [b4,b4,b4,b4, b5,b5,b5,b5, b6,b6,b6,b6, b7,b7,b7,b7]. */
        const __m128i lo_rep = _mm_shuffle_epi8(in8, _mm_setr_epi8(
            0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3
        ));
        const __m128i hi_rep = _mm_shuffle_epi8(in8, _mm_setr_epi8(
            4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 6, 6, 7, 7, 7, 7
        ));
        const __m256i rep = _mm256_set_m128i(hi_rep, lo_rep);
        /* Extract 2-bit pairs at offsets {0,2,4,6} inside each 4-byte group. */
        const __m256i sh0 = _mm256_and_si256(rep, v_mask2);
        const __m256i sh2 = _mm256_and_si256(_mm256_srli_epi16(rep, 2), v_mask2);
        const __m256i sh4 = _mm256_and_si256(_mm256_srli_epi16(rep, 4), v_mask2);
        const __m256i sh6 = _mm256_and_si256(_mm256_srli_epi16(rep, 6), v_mask2);
        const __m256i m01 = _mm256_blendv_epi8(sh0, sh2, _mm256_set1_epi32(0x0000FF00));
        const __m256i m23 = _mm256_blendv_epi8(sh4, sh6, _mm256_set1_epi32((int)0xFF000000u));
        const __m256i pairs = _mm256_blendv_epi8(m01, m23, _mm256_set1_epi32((int)0xFFFF0000u));
        const __m256i nibs = _mm256_shuffle_epi8(v_lut, pairs);
        _mm256_storeu_si256((__m256i*)(dst2048 + (i << 2)), _mm256_shuffle_epi8(nibs, v_bswap));
    }
}

void gl_wire_spread_flat2to4_avx2(const uint8_t* src1024, uint8_t* dst2048, int32_t pal_len) {
    uint8_t lut16[16];
    for (int32_t k = 0; k < 16; k++) {
        const int32_t v0 = k & 3;
        const int32_t v1 = (k >> 2) & 3;
        const uint8_t c0 = (uint8_t)(v0 < pal_len ? v0 : 0);
        const uint8_t c1 = (uint8_t)(v1 < pal_len ? v1 : 0);
        lut16[k] = (uint8_t)(c0 | (c1 << 4));
    }
    const __m128i lut_128 = _mm_loadu_si128((const __m128i*)lut16);
    const __m256i v_lut = _mm256_broadcastsi128_si256(lut_128);
    const __m256i v_nmask = _mm256_set1_epi8(0x0F);
    const __m256i v_bswap = _mm256_setr_epi8(
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8,
        7, 6, 5, 4, 3, 2, 1, 0, 15, 14, 13, 12, 11, 10, 9, 8
    );
    /* 16 input bytes (64 2-bit voxels) -> 32 output bytes (4 big-endian u64 words). */
    for (int32_t i = 0; i < 1024; i += 16) {
        const __m128i in16 = _mm_loadu_si128((const __m128i*)(src1024 + i));
        /* Place low 8 bytes in lane 0 [0..7] and high 8 bytes in lane 1 [0..7] so unpacklo_epi8
         * interleaves (lo_byte, hi_byte) cleanly within each 128-bit lane. */
        const __m256i v = _mm256_set_m128i(_mm_srli_si128(in16, 8), in16);
        const __m256i lo_idx = _mm256_and_si256(v, v_nmask);
        const __m256i hi_idx = _mm256_and_si256(_mm256_srli_epi16(v, 4), v_nmask);
        const __m256i lo_b = _mm256_shuffle_epi8(v_lut, lo_idx);
        const __m256i hi_b = _mm256_shuffle_epi8(v_lut, hi_idx);
        const __m256i interleaved = _mm256_unpacklo_epi8(lo_b, hi_b);
        _mm256_storeu_si256((__m256i*)(dst2048 + (i << 1)), _mm256_shuffle_epi8(interleaved, v_bswap));
    }
}

/* =========================================================================
 * ABI 4u: AVX2/SSE4.2 CRC-32C, LCP flat octant bitpack/unpack, SEC-DED (72,64)
 * ========================================================================= */

static const uint64_t kAvx2HammingMasks[7] = {
    0xAB55555556AAAD5BULL,
    0xCD9999999B33366DULL,
    0xF1E1E1E1E3C3C78EULL,
    0x01FE01FE03FC07F0ULL,
    0x01FFFE0003FFF800ULL,
    0x01FFFFFFFC000000ULL,
    0xFE00000000000000ULL
};

static const int8_t kAvx2SyndromeToBit[128] = {
     -1,  -1,  -1,   0,  -1,   1,   2,   3,  -1,   4,   5,   6,   7,   8,   9,  10,
     -1,  11,  12,  13,  14,  15,  16,  17,  18,  19,  20,  21,  22,  23,  24,  25,
     -1,  26,  27,  28,  29,  30,  31,  32,  33,  34,  35,  36,  37,  38,  39,  40,
     41,  42,  43,  44,  45,  46,  47,  48,  49,  50,  51,  52,  53,  54,  55,  56,
     -1,  57,  58,  59,  60,  61,  62,  63,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1
};

uint32_t gl_crc32c_avx2(const uint8_t* data, int32_t len) {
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

int32_t gl_lcp_pack_flat_octant_avx2(const uint8_t* indices64, int32_t bits, uint8_t* out_packed) {
    if (bits == 8) {
        const __m256i v0 = _mm256_loadu_si256((const __m256i*)(indices64 + 0));
        const __m256i v1 = _mm256_loadu_si256((const __m256i*)(indices64 + 32));
        _mm256_storeu_si256((__m256i*)(out_packed + 0), v0);
        _mm256_storeu_si256((__m256i*)(out_packed + 32), v1);
        return GL_OK;
    }
    if (bits == 4) {
        for (int32_t i = 0; i < 64; i += 32) {
            const __m256i v = _mm256_loadu_si256((const __m256i*)(indices64 + i));
            const __m256i lo = _mm256_and_si256(v, _mm256_set1_epi16(0x000F));
            const __m256i hi = _mm256_srli_epi16(_mm256_and_si256(v, _mm256_set1_epi16(0x0F00)), 4);
            const __m256i packed16 = _mm256_or_si256(lo, hi);
            const __m128i p_lo = _mm256_castsi256_si128(packed16);
            const __m128i p_hi = _mm256_extracti128_si256(packed16, 1);
            const __m128i bytes16 = _mm_packus_epi16(p_lo, p_hi);
            _mm_storeu_si128((__m128i*)(out_packed + (i >> 1)), bytes16);
        }
        return GL_OK;
    }
    if (bits == 2) {
        for (int32_t i = 0; i < 16; i++) {
            const int32_t b = i << 2;
            out_packed[i] = (uint8_t)((indices64[b] & 3u)
                | ((indices64[b + 1] & 3u) << 2)
                | ((indices64[b + 2] & 3u) << 4)
                | ((indices64[b + 3] & 3u) << 6));
        }
        return GL_OK;
    }
    if (bits == 1) {
        const __m256i v_one = _mm256_set1_epi8(1);
        const __m256i lo = _mm256_cmpeq_epi8(_mm256_and_si256(_mm256_loadu_si256((const __m256i*)indices64), v_one), v_one);
        const __m256i hi = _mm256_cmpeq_epi8(_mm256_and_si256(_mm256_loadu_si256((const __m256i*)(indices64 + 32)), v_one), v_one);
        const uint32_t m0 = (uint32_t)_mm256_movemask_epi8(lo);
        const uint32_t m1 = (uint32_t)_mm256_movemask_epi8(hi);
        memcpy(out_packed, &m0, 4);
        memcpy(out_packed + 4, &m1, 4);
        return GL_OK;
    }
    const int32_t slice_bytes = (64 * bits + 7) >> 3;
    memset(out_packed, 0, (size_t)slice_bytes);
    uint64_t acc = 0ULL;
    int32_t acc_bits = 0;
    int32_t out_pos = 0;
    for (int32_t m = 0; m < 64; m++) {
        acc |= ((uint64_t)indices64[m]) << acc_bits;
        acc_bits += bits;
        while (acc_bits >= 8) {
            out_packed[out_pos++] = (uint8_t)(acc & 0xFFu);
            acc >>= 8;
            acc_bits -= 8;
        }
    }
    if (acc_bits > 0) {
        out_packed[out_pos] = (uint8_t)(acc & 0xFFu);
    }
    return GL_OK;
}

int32_t gl_lcp_unpack_flat_octant_avx2(
    const uint8_t* slice,
    int32_t bits,
    const int32_t* palette,
    int32_t pal_len,
    int32_t* out_morton64
) {
    uint32_t idx64[64];
    if (bits == 8) {
        for (int32_t i = 0; i < 64; i += 8) {
            const __m128i b8 = _mm_loadl_epi64((const __m128i*)(slice + i));
            const __m256i v = _mm256_cvtepu8_epi32(b8);
            const __m256i oob = _mm256_cmpgt_epi32(v, _mm256_set1_epi32(pal_len - 1));
            if (GL_UNLIKELY(_mm256_movemask_epi8(oob) != 0)) {
                return GL_ERR_CORRUPT;
            }
            const __m256i gathered = _mm256_i32gather_epi32(palette, v, 4);
            _mm256_storeu_si256((__m256i*)(out_morton64 + i), gathered);
        }
        return GL_OK;
    }
    if (bits == 4) {
        const __m256i v_max = _mm256_set1_epi32(pal_len - 1);
        const __m128i v_nmask = _mm_set1_epi8(0x0F);
        for (int32_t i = 0; i < 32; i += 8) {
            const __m128i b8 = _mm_loadl_epi64((const __m128i*)(slice + i));
            const __m128i lo = _mm_and_si128(b8, v_nmask);
            const __m128i hi = _mm_and_si128(_mm_srli_epi16(b8, 4), v_nmask);
            const __m128i interleaved = _mm_unpacklo_epi8(lo, hi);
            const __m256i v0 = _mm256_cvtepu8_epi32(interleaved);
            const __m256i v1 = _mm256_cvtepu8_epi32(_mm_srli_si128(interleaved, 8));
            if (GL_UNLIKELY(_mm256_movemask_epi8(_mm256_or_si256(
                    _mm256_cmpgt_epi32(v0, v_max), _mm256_cmpgt_epi32(v1, v_max))) != 0)) {
                return GL_ERR_CORRUPT;
            }
            _mm256_storeu_si256((__m256i*)(out_morton64 + (i << 1)), _mm256_i32gather_epi32(palette, v0, 4));
            _mm256_storeu_si256((__m256i*)(out_morton64 + (i << 1) + 8), _mm256_i32gather_epi32(palette, v1, 4));
        }
        return GL_OK;
    }
    const uint32_t mask = (1u << (uint32_t)bits) - 1u;
    int32_t bit_pos = 0;
    for (int32_t m = 0; m < 64; m++) {
        const int32_t byte_idx = bit_pos >> 3;
        const int32_t shift = bit_pos & 7;
        uint32_t raw = (uint32_t)slice[byte_idx];
        if (shift + bits > 8) {
            raw |= ((uint32_t)slice[byte_idx + 1]) << 8;
        }
        const uint32_t idx = (raw >> (uint32_t)shift) & mask;
        if (GL_UNLIKELY((int32_t)idx >= pal_len)) {
            return GL_ERR_CORRUPT;
        }
        idx64[m] = idx;
        bit_pos += bits;
    }
    for (int32_t i = 0; i < 64; i += 8) {
        const __m256i v = _mm256_loadu_si256((const __m256i*)(idx64 + i));
        _mm256_storeu_si256((__m256i*)(out_morton64 + i), _mm256_i32gather_epi32(palette, v, 4));
    }
    return GL_OK;
}

int32_t gl_lcp_secded_encode_batch_avx2(const int64_t* words, int32_t count, uint8_t* out_bytes) {
    for (int32_t i = 0; i < count; i++) {
        const uint64_t w = (uint64_t)words[i];
        uint32_t pbits = 0u;
        pbits |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[0]) & 1u) << 0;
        pbits |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[1]) & 1u) << 1;
        pbits |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[2]) & 1u) << 2;
        pbits |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[3]) & 1u) << 3;
        pbits |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[4]) & 1u) << 4;
        pbits |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[5]) & 1u) << 5;
        pbits |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[6]) & 1u) << 6;
        const uint32_t overall = ((uint32_t)_mm_popcnt_u64(w) + (uint32_t)_mm_popcnt_u32(pbits)) & 1u;
        uint8_t* dst = out_bytes + (size_t)i * 9u;
        memcpy(dst, &w, 8);
        dst[8] = (uint8_t)(pbits | (overall << 7));
    }
    return GL_OK;
}

int32_t gl_lcp_secded_decode_batch_avx2(
    const uint8_t* in_bytes,
    int32_t count,
    int64_t* out_words,
    int32_t* out_corrected1
) {
    int32_t corrected = 0;
    for (int32_t i = 0; i < count; i++) {
        const uint8_t* src = in_bytes + (size_t)i * 9u;
        uint64_t w = 0ULL;
        memcpy(&w, src, 8);
        const uint32_t stored = (uint32_t)src[8];
        const uint32_t stored_h = stored & 0x7Fu;
        const uint32_t stored_ov = (stored >> 7) & 1u;
        uint32_t comp_h = 0u;
        comp_h |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[0]) & 1u) << 0;
        comp_h |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[1]) & 1u) << 1;
        comp_h |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[2]) & 1u) << 2;
        comp_h |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[3]) & 1u) << 3;
        comp_h |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[4]) & 1u) << 4;
        comp_h |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[5]) & 1u) << 5;
        comp_h |= ((uint32_t)_mm_popcnt_u64(w & kAvx2HammingMasks[6]) & 1u) << 6;
        const uint32_t syn = stored_h ^ comp_h;
        const uint32_t total_ones = ((uint32_t)_mm_popcnt_u64(w) + (uint32_t)_mm_popcnt_u32(stored_h) + stored_ov) & 1u;
        if (syn == 0u && total_ones == 0u) {
            out_words[i] = (int64_t)w;
        } else if (total_ones == 1u) {
            if (syn == 0u || (syn & (syn - 1u)) == 0u) {
                out_words[i] = (int64_t)w;
                corrected++;
            } else {
                const int32_t bit = (syn < 128u) ? (int32_t)kAvx2SyndromeToBit[syn] : -1;
                if (bit < 0) {
                    return GL_ERR_CORRUPT;
                }
                out_words[i] = (int64_t)(w ^ (1ULL << (uint32_t)bit));
                corrected++;
            }
        } else {
            return GL_ERR_CORRUPT;
        }
    }
    *out_corrected1 = corrected;
    return GL_OK;
}

#endif /* __x86_64__ || _M_X64 */
