/*
 * Isolated ARM64 (AArch64) NEON + optional runtime-gated ARMv8.2-A SDOT SIMD
 * translation unit for libgoldleaf_native (goldleaf-ADR-028, goldleaf-ADR-029).
 * Dispatched only after getauxval(AT_HWCAP) verification in goldleaf_native_core.c.
 */

#include "goldleaf_native.h"

#if defined(__aarch64__) || defined(_M_ARM64)

#include <arm_neon.h>
#include <limits.h>
#include <stddef.h>
#include <string.h>

static const uint16_t kNeonNibbleToRow16[16] = {
    0x0000u, 0x000Fu, 0x00F0u, 0x00FFu,
    0x0F00u, 0x0F0Fu, 0x0FF0u, 0x0FFFu,
    0xF000u, 0xF00Fu, 0xF0F0u, 0xF0FFu,
    0xFF00u, 0xFF0Fu, 0xFFF0u, 0xFFFFu
};

static inline int gl_neon_is_opaque_id(int32_t id, const uint8_t* opaque_mask, int32_t opaque_mask_len) {
    return (uint32_t)id < (uint32_t)opaque_mask_len && opaque_mask[id] != 0u;
}

static inline uint32_t gl_neon_mask_bits4(
    const int32_t* row4,
    const uint8_t* mask,
    int32_t mask_len
) {
    const uint32_t ulen = (uint32_t)mask_len;
    const uint32_t id0 = (uint32_t)row4[0];
    const uint32_t id1 = (uint32_t)row4[1];
    const uint32_t id2 = (uint32_t)row4[2];
    const uint32_t id3 = (uint32_t)row4[3];
    uint32_t bits = 0u;
    if (id0 < ulen && mask[id0] != 0u) bits |= 1u;
    if (id1 < ulen && mask[id1] != 0u) bits |= 2u;
    if (id2 < ulen && mask[id2] != 0u) bits |= 4u;
    if (id3 < ulen && mask[id3] != 0u) bits |= 8u;
    return bits;
}

static inline void gl_build_bitplane_neon(
    const int32_t* src_ids,
    const uint8_t* mask,
    int32_t mask_len,
    uint16_t out_plane[16][16]
) {
    if (mask_len <= 0) {
        memset(out_plane, 0, (size_t)16 * 16 * sizeof(uint16_t));
        return;
    }
    for (int32_t y = 0; y < 16; y++) {
        for (int32_t z = 0; z < 16; z++) {
            const int32_t* row = src_ids + ((y << 8) | (z << 4));
            const uint32_t b0 = gl_neon_mask_bits4(row + 0, mask, mask_len);
            const uint32_t b1 = gl_neon_mask_bits4(row + 4, mask, mask_len);
            const uint32_t b2 = gl_neon_mask_bits4(row + 8, mask, mask_len);
            const uint32_t b3 = gl_neon_mask_bits4(row + 12, mask, mask_len);
            out_plane[y][z] = (uint16_t)(b0 | (b1 << 4) | (b2 << 8) | (b3 << 12));
        }
    }
}

int32_t gl_antixray_octree_mask64_neon(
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

    const int32x4_t v_air = vdupq_n_s32(air_id);
    uint64_t mask = 0ULL;

    /* Each 16-voxel X row splits into four 4-voxel NEON loads matching 4x4x4 sub-cubes 1:1. */
    for (int32_t y = 0; y < 16; y++) {
        const uint32_t sub_y = ((uint32_t)y >> 2) << 4;
        for (int32_t z = 0; z < 16; z++) {
            const uint32_t sub_yz = sub_y | (((uint32_t)z >> 2) << 2);
            const int32_t* row = block_ids + ((y << 8) | (z << 4));

            const uint32x4_t eq0 = vceqq_s32(vld1q_s32(row + 0), v_air);
            const uint32x4_t eq1 = vceqq_s32(vld1q_s32(row + 4), v_air);
            const uint32x4_t eq2 = vceqq_s32(vld1q_s32(row + 8), v_air);
            const uint32x4_t eq3 = vceqq_s32(vld1q_s32(row + 12), v_air);

            if (vminvq_u32(eq0) == 0u) mask |= 1ULL << (sub_yz | 0u);
            if (vminvq_u32(eq1) == 0u) mask |= 1ULL << (sub_yz | 1u);
            if (vminvq_u32(eq2) == 0u) mask |= 1ULL << (sub_yz | 2u);
            if (vminvq_u32(eq3) == 0u) mask |= 1ULL << (sub_yz | 3u);
        }
    }

    *out_mask = mask;
    return GL_OK;
}

int32_t gl_antixray_obfuscate_mode1_neon(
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

    const uint16_t interior_x_mask = assume_boundary_opaque ? 0xFFFFu : 0x7FFEu;
    int32_t blocks_obfuscated = 0;

    for (int32_t y = 0; y < 16; y++) {
        const int y_boundary_skip = (!assume_boundary_opaque && (y == 0 || y == 15));
        const uint32_t sub_y = ((uint32_t)y >> 2) << 4;
        for (int32_t z = 0; z < 16; z++) {
            const int32_t row_offset = (y << 8) | (z << 4);
            const int32_t* src_row = src_ids + row_offset;
            int32_t* dst_row = dst_ids + row_offset;
            if (need_copy) {
                vst1q_s32(dst_row + 0, vld1q_s32(src_row + 0));
                vst1q_s32(dst_row + 4, vld1q_s32(src_row + 4));
                vst1q_s32(dst_row + 8, vld1q_s32(src_row + 8));
                vst1q_s32(dst_row + 12, vld1q_s32(src_row + 12));
            }
            if (y_boundary_skip || (!assume_boundary_opaque && (z == 0 || z == 15))) {
                continue;
            }
            const uint32_t sub_yz = sub_y | (((uint32_t)z >> 2) << 2);
            const uint16_t active_x = (uint16_t)(kNeonNibbleToRow16[(octree_mask64 >> sub_yz) & 0xFu] & interior_x_mask);
            if (active_x == 0u) {
                continue;
            }
            uint32_t ore_bits = 0u;
            if ((active_x & 0x000Fu) != 0u) ore_bits |= gl_neon_mask_bits4(src_row + 0, hidden_ore_mask, hidden_ore_mask_len);
            if ((active_x & 0x00F0u) != 0u) ore_bits |= gl_neon_mask_bits4(src_row + 4, hidden_ore_mask, hidden_ore_mask_len) << 4;
            if ((active_x & 0x0F00u) != 0u) ore_bits |= gl_neon_mask_bits4(src_row + 8, hidden_ore_mask, hidden_ore_mask_len) << 8;
            if ((active_x & 0xF000u) != 0u) ore_bits |= gl_neon_mask_bits4(src_row + 12, hidden_ore_mask, hidden_ore_mask_len) << 12;

            uint32_t cand = ore_bits & (uint32_t)active_x;
            while (cand != 0u) {
                const int32_t x = gl_ctz32(cand);
                cand &= (cand - 1u);
                const int32_t idx = row_offset | x;
                if ((x == 0 || gl_neon_is_opaque_id(src_ids[idx - 1], opaque_mask, opaque_mask_len))
                    && (x == 15 || gl_neon_is_opaque_id(src_ids[idx + 1], opaque_mask, opaque_mask_len))
                    && (z == 0 || gl_neon_is_opaque_id(src_ids[idx - 16], opaque_mask, opaque_mask_len))
                    && (z == 15 || gl_neon_is_opaque_id(src_ids[idx + 16], opaque_mask, opaque_mask_len))
                    && (y == 0 || gl_neon_is_opaque_id(src_ids[idx - 256], opaque_mask, opaque_mask_len))
                    && (y == 15 || gl_neon_is_opaque_id(src_ids[idx + 256], opaque_mask, opaque_mask_len))) {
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

int32_t gl_antixray_obfuscate_mode2_neon(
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
    gl_build_bitplane_neon(src_ids, opaque_mask, opaque_mask_len, opaque_plane);

    const uint16_t b_row = assume_boundary_opaque ? 0xFFFFu : 0x0000u;
    const uint16_t b_lo = assume_boundary_opaque ? 0x0001u : 0x0000u;
    const uint16_t b_hi = assume_boundary_opaque ? 0x8000u : 0x0000u;
    const int is_pow2 = (replacement_len & (replacement_len - 1)) == 0;
    const int need_copy = (dst_ids != src_ids);

    const uint32x4_t v_golden = vdupq_n_u32(0x9E3779B9u);
    const uint32x4_t v_rep_mask = vdupq_n_u32((uint32_t)(replacement_len - 1));
    static const uint32_t kLane0[4] = { 0u, 1u, 2u, 3u };
    static const uint32_t kBitMask4[4] = { 1u, 2u, 4u, 8u };
    static const uint32_t kX31Base[4] = { 0u, 31u, 62u, 93u };
    const uint32x4_t v_lane0 = vld1q_u32(kLane0);
    const uint32x4_t v_bit4 = vld1q_u32(kBitMask4);
    const uint32x4_t v_x31_base = vld1q_u32(kX31Base);

    int32_t blocks_obfuscated = 0;

    for (int32_t y = 0; y < 16; y++) {
        const uint32_t sub_y = ((uint32_t)y >> 2) << 4;
        const int32_t y17 = y * 17;
        for (int32_t z = 0; z < 16; z++) {
            const int32_t row_offset = (y << 8) | (z << 4);
            const int32_t* src_row = src_ids + row_offset;
            int32_t* dst_row = dst_ids + row_offset;

            const uint32_t sub_yz = sub_y | (((uint32_t)z >> 2) << 2);
            const uint16_t active_x = kNeonNibbleToRow16[(octree_mask64 >> sub_yz) & 0xFu];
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
                    vst1q_s32(dst_row + 0, vld1q_s32(src_row + 0));
                    vst1q_s32(dst_row + 4, vld1q_s32(src_row + 4));
                    vst1q_s32(dst_row + 8, vld1q_s32(src_row + 8));
                    vst1q_s32(dst_row + 12, vld1q_s32(src_row + 12));
                }
                continue;
            }

            blocks_obfuscated += gl_popcount32((uint32_t)obf);
            const uint32_t yz_term = (uint32_t)(y17 + z * 13);

            if (is_pow2) {
                for (int32_t g = 0; g < 4; g++) {
                    const uint32_t nib = ((uint32_t)obf >> (uint32_t)(g << 2)) & 0xFu;
                    const int32_t x_base = g << 2;
                    if (nib == 0u) {
                        if (need_copy) {
                            vst1q_s32(dst_row + x_base, vld1q_s32(src_row + x_base));
                        }
                        continue;
                    }
                    const uint32x4_t v_idx = vaddq_u32(vdupq_n_u32((uint32_t)(row_offset + x_base)), v_lane0);
                    const uint32x4_t v_xyz = vaddq_u32(vdupq_n_u32(yz_term + (uint32_t)(x_base * 31)), v_x31_base);
                    const uint32x4_t v_hash = veorq_u32(vmulq_u32(v_idx, v_golden), v_xyz);
                    const uint32x4_t v_rem = vandq_u32(v_hash, v_rep_mask);
                    uint32_t rem_arr[4];
                    vst1q_u32(rem_arr, v_rem);
                    const int32_t repl_arr[4] = {
                        replacement_ids[rem_arr[0]],
                        replacement_ids[rem_arr[1]],
                        replacement_ids[rem_arr[2]],
                        replacement_ids[rem_arr[3]]
                    };
                    const int32x4_t v_repl = vld1q_s32(repl_arr);
                    const uint32x4_t v_m = vceqq_u32(vandq_u32(vdupq_n_u32(nib), v_bit4), v_bit4);
                    const int32x4_t v_src = vld1q_s32(src_row + x_base);
                    vst1q_s32(dst_row + x_base, vbslq_s32(v_m, v_repl, v_src));
                }
            } else {
                if (need_copy) {
                    vst1q_s32(dst_row + 0, vld1q_s32(src_row + 0));
                    vst1q_s32(dst_row + 4, vld1q_s32(src_row + 4));
                    vst1q_s32(dst_row + 8, vld1q_s32(src_row + 8));
                    vst1q_s32(dst_row + 12, vld1q_s32(src_row + 12));
                }
                uint32_t bits = (uint32_t)obf;
                while (bits != 0u) {
                    const uint32_t x = (uint32_t)gl_ctz32(bits);
                    bits &= (bits - 1u);
                    const int32_t idx = row_offset | (int32_t)x;
                    const uint32_t hash_u = ((uint32_t)idx * 0x9E3779B9u) ^ (uint32_t)((int32_t)x * 31 + (int32_t)yz_term);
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

int32_t gl_lca_encode_flat_bitpack_neon(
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
        const uint8x16_t v_nib_mask = vdupq_n_u8(0x0Fu);
        const uint8x16_t v_max_ord = vdupq_n_u8((uint8_t)(pal_len - 1));
        for (int32_t w = 0; w < 256; w += 2) {
            const uint8_t* src_b = (const uint8_t*)(storage_raw + w);
            const uint8x16_t v = vld1q_u8(src_b);
            if (vmaxvq_u8(v) != 0u) {
                if (need_check) {
                    const uint8x16_t lo = vandq_u8(v, v_nib_mask);
                    const uint8x16_t hi = vshrq_n_u8(v, 4);
                    const uint8x16_t bad = vorrq_u8(vcgtq_u8(lo, v_max_ord), vcgtq_u8(hi, v_max_ord));
                    if (vmaxvq_u8(bad) != 0u) {
                        return GL_ERR_BOUNDS;
                    }
                }
                for (int32_t j = 0; j < 2; j++) {
                    const uint64_t word = (uint64_t)storage_raw[w + j];
                    if (word != 0ULL) {
                        const int32_t base_idx = (w + j) << 4;
                        if ((word & 0xFFFFULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx] & 63);
                        if ((word & 0xFFFF0000ULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 4] & 63);
                        if ((word & 0xFFFF00000000ULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 8] & 63);
                        if ((word & 0xFFFF000000000000ULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 12] & 63);
                    }
                }
            }
            vst1q_u8(dst_base + ((size_t)w << 3), v);
        }
        *out_octree_mask64 = octree_mask64;
        return GL_OK;
    }

    if (storage_bits == 8 && flat_bits == 8) {
        const int need_check = pal_len < 256;
        const uint8x16_t v_max_ord = vdupq_n_u8((uint8_t)(pal_len - 1));
        for (int32_t w = 0; w < 512; w += 2) {
            const uint8_t* src_b = (const uint8_t*)(storage_raw + w);
            const uint8x16_t v = vld1q_u8(src_b);
            if (vmaxvq_u8(v) != 0u) {
                if (need_check) {
                    if (vmaxvq_u8(vcgtq_u8(v, v_max_ord)) != 0u) {
                        return GL_ERR_BOUNDS;
                    }
                }
                for (int32_t j = 0; j < 2; j++) {
                    const uint64_t word = (uint64_t)storage_raw[w + j];
                    if (word != 0ULL) {
                        const int32_t base_idx = (w + j) << 3;
                        if ((word & 0xFFFFFFFFULL) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx] & 63);
                        if ((word >> 32) != 0ULL) octree_mask64 |= 1ULL << (uint32_t)(yzx_to_octant6[base_idx | 4] & 63);
                    }
                }
            }
            vst1q_u8(dst_base + ((size_t)w << 3), v);
        }
        *out_octree_mask64 = octree_mask64;
        return GL_OK;
    }

    if (storage_bits == 5 && flat_bits == 5) {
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

int32_t gl_lca_unpack_flat_ordinals_neon(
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

    const uint32x4_t v_pal = vdupq_n_u32((uint32_t)pal_len);

    if (flat_bits == 8) {
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i += 16) {
            const uint8x16_t raw = vld1q_u8(flat_payload + i);
            const uint16x8_t lo16 = vmovl_u8(vget_low_u8(raw));
            const uint16x8_t hi16 = vmovl_u8(vget_high_u8(raw));
            const uint32x4_t v0 = vmovl_u16(vget_low_u16(lo16));
            const uint32x4_t v1 = vmovl_u16(vget_high_u16(lo16));
            const uint32x4_t v2 = vmovl_u16(vget_low_u16(hi16));
            const uint32x4_t v3 = vmovl_u16(vget_high_u16(hi16));
            vst1q_s32(out_yzx + i + 0, vreinterpretq_s32_u32(vandq_u32(v0, vcltq_u32(v0, v_pal))));
            vst1q_s32(out_yzx + i + 4, vreinterpretq_s32_u32(vandq_u32(v1, vcltq_u32(v1, v_pal))));
            vst1q_s32(out_yzx + i + 8, vreinterpretq_s32_u32(vandq_u32(v2, vcltq_u32(v2, v_pal))));
            vst1q_s32(out_yzx + i + 12, vreinterpretq_s32_u32(vandq_u32(v3, vcltq_u32(v3, v_pal))));
        }
        return GL_OK;
    }

    if (flat_bits == 4) {
        const uint8x8_t v_nib = vdup_n_u8(0x0Fu);
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i += 16) {
            const uint8x8_t raw8 = vld1_u8(flat_payload + (i >> 1));
            const uint8x8_t lo = vand_u8(raw8, v_nib);
            const uint8x8_t hi = vshr_n_u8(raw8, 4);
            const uint8x8_t p0 = vzip1_u8(lo, hi);
            const uint8x8_t p1 = vzip2_u8(lo, hi);
            const uint16x8_t w0 = vmovl_u8(p0);
            const uint16x8_t w1 = vmovl_u8(p1);
            const uint32x4_t v0 = vmovl_u16(vget_low_u16(w0));
            const uint32x4_t v1 = vmovl_u16(vget_high_u16(w0));
            const uint32x4_t v2 = vmovl_u16(vget_low_u16(w1));
            const uint32x4_t v3 = vmovl_u16(vget_high_u16(w1));
            vst1q_s32(out_yzx + i + 0, vreinterpretq_s32_u32(vandq_u32(v0, vcltq_u32(v0, v_pal))));
            vst1q_s32(out_yzx + i + 4, vreinterpretq_s32_u32(vandq_u32(v1, vcltq_u32(v1, v_pal))));
            vst1q_s32(out_yzx + i + 8, vreinterpretq_s32_u32(vandq_u32(v2, vcltq_u32(v2, v_pal))));
            vst1q_s32(out_yzx + i + 12, vreinterpretq_s32_u32(vandq_u32(v3, vcltq_u32(v3, v_pal))));
        }
        return GL_OK;
    }

    if (flat_bits >= 1 && flat_bits <= 7) {
        /*
         * General 8-voxel NEON bit-unpack for flat_bits in {1, 2, 3, 5, 6, 7}:
         * 8 voxels span exactly flat_bits bytes (<= 7 bytes). Load 16 bytes, use vqtbl1q_u8
         * to gather each voxel's 1-2 covering bytes into two 4x32-bit registers, apply variable
         * logical right shift (vshlq_u32 with negative shifts) + mask + palette clamp.
         * Tail runs scalar so the 16-byte load never reads past required_bytes under ASan.
         */
        uint8_t shuf_lo[16];
        uint8_t shuf_hi[16];
        int32_t neg_sh_lo[4];
        int32_t neg_sh_hi[4];
        for (int32_t k = 0; k < 8; k++) {
            const int32_t bit = k * flat_bits;
            const int32_t lo_b = bit >> 3;
            const int32_t sh = bit & 7;
            uint8_t* dst_shuf = (k < 4) ? (shuf_lo + k * 4) : (shuf_hi + (k - 4) * 4);
            dst_shuf[0] = (uint8_t)lo_b;
            dst_shuf[1] = (sh + flat_bits > 8) ? (uint8_t)(lo_b + 1) : (uint8_t)0xFFu;
            dst_shuf[2] = 0xFFu;
            dst_shuf[3] = 0xFFu;
            if (k < 4) {
                neg_sh_lo[k] = -sh;
            } else {
                neg_sh_hi[k - 4] = -sh;
            }
        }
        const uint8x16_t v_shuf_lo = vld1q_u8(shuf_lo);
        const uint8x16_t v_shuf_hi = vld1q_u8(shuf_hi);
        const int32x4_t v_nsh_lo = vld1q_s32(neg_sh_lo);
        const int32x4_t v_nsh_hi = vld1q_s32(neg_sh_hi);
        const uint32x4_t v_mask = vdupq_n_u32((1u << (uint32_t)flat_bits) - 1u);

        /* Safe bound: byte_pos + 16 <= required_bytes even at flat_bits == 1 (512 B). */
        const int32_t simd_limit = GOLDLEAF_SECTION_VOXELS - 128;
        int32_t byte_pos = 0;
        for (int32_t i = 0; i <= simd_limit; i += 8) {
            const uint8x16_t raw16 = vld1q_u8(flat_payload + byte_pos);
            const uint32x4_t l0 = vreinterpretq_u32_u8(vqtbl1q_u8(raw16, v_shuf_lo));
            const uint32x4_t l1 = vreinterpretq_u32_u8(vqtbl1q_u8(raw16, v_shuf_hi));
            const uint32x4_t s0 = vandq_u32(vshlq_u32(l0, v_nsh_lo), v_mask);
            const uint32x4_t s1 = vandq_u32(vshlq_u32(l1, v_nsh_hi), v_mask);
            vst1q_s32(out_yzx + i + 0, vreinterpretq_s32_u32(vandq_u32(s0, vcltq_u32(s0, v_pal))));
            vst1q_s32(out_yzx + i + 4, vreinterpretq_s32_u32(vandq_u32(s1, vcltq_u32(s1, v_pal))));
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

/* 16-voxel X-row NEON Starlight propagation + nibble packing (bit-exact monotone fixed point). */
int32_t gl_light_compute_chunk_neon(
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
    const uint8x16_t v_zero = vdupq_n_u8(0u);
    const uint8x16_t v_one = vdupq_n_u8(1u);
    const uint8x16_t v_15 = vdupq_n_u8(15u);

    /* Pass 1: 16-column-wide NEON vertical sky-column drop + block emission seeding. */
    for (int32_t lz = 0; lz < 16; lz++) {
        uint8x16_t sky_open = vdupq_n_u8(0xFFu);
        for (int32_t y = H - 1; y >= 0; y--) {
            const int32_t row_idx = (y << 8) | (lz << 4);
            const uint8x16_t info = vld1q_u8(voxel_info + row_idx);
            const uint8x16_t op = vandq_u8(info, v_15);
            sky_open = vandq_u8(sky_open, vceqq_u8(op, v_zero));
            const uint8x16_t sky = vandq_u8(sky_open, v_15);
            const uint8x16_t blk = has_blk ? vandq_u8(info, vdupq_n_u8(0xF0u)) : v_zero;
            vst1q_u8(scratch_light_grid + row_idx, vorrq_u8(blk, sky));
        }
    }

    /* Pass 2: Exact 3D monotone fixed-point propagation via 16-voxel X-row NEON stencil. */
    for (int32_t iter = 0; iter < 15; iter++) {
        uint8x16_t any_changed = v_zero;

        /* Top-down + forward-Z + intra-row X relaxation sweep. */
        for (int32_t y = H - 1; y >= 0; y--) {
            const int32_t row_base = y << 8;
            for (int32_t lz = 0; lz < 16; lz++) {
                const int32_t z_base = row_base | (lz << 4);
                const uint8x16_t op = vandq_u8(vld1q_u8(voxel_info + z_base), v_15);
                const uint8x16_t passable = vcltq_u8(op, v_15);
                if (vmaxvq_u8(passable) == 0u) {
                    continue;
                }
                const uint8x16_t atten = vmaxq_u8(op, v_one);
                const uint8x16_t cur_packed = vld1q_u8(scratch_light_grid + z_base);
                uint8x16_t cur_sky = vandq_u8(cur_packed, v_15);
                uint8x16_t cur_blk = vshrq_n_u8(cur_packed, 4);

                uint8x16_t max_sky;
                uint8x16_t max_blk;
                if (y == H - 1) {
                    max_sky = v_15;
                    max_blk = v_zero;
                } else {
                    const uint8x16_t up = vld1q_u8(scratch_light_grid + z_base + 256);
                    max_sky = vandq_u8(up, v_15);
                    max_blk = vshrq_n_u8(up, 4);
                }
                if (y > 0) {
                    const uint8x16_t dn = vld1q_u8(scratch_light_grid + z_base - 256);
                    max_sky = vmaxq_u8(max_sky, vandq_u8(dn, v_15));
                    if (has_blk) max_blk = vmaxq_u8(max_blk, vshrq_n_u8(dn, 4));
                }
                if (lz > 0) {
                    const uint8x16_t zm = vld1q_u8(scratch_light_grid + z_base - 16);
                    max_sky = vmaxq_u8(max_sky, vandq_u8(zm, v_15));
                    if (has_blk) max_blk = vmaxq_u8(max_blk, vshrq_n_u8(zm, 4));
                }
                if (lz < 15) {
                    const uint8x16_t zp = vld1q_u8(scratch_light_grid + z_base + 16);
                    max_sky = vmaxq_u8(max_sky, vandq_u8(zp, v_15));
                    if (has_blk) max_blk = vmaxq_u8(max_blk, vshrq_n_u8(zp, 4));
                }

                cur_sky = vmaxq_u8(cur_sky, vandq_u8(vqsubq_u8(max_sky, atten), passable));
                if (has_blk) {
                    cur_blk = vmaxq_u8(cur_blk, vandq_u8(vqsubq_u8(max_blk, atten), passable));
                }

                /* Converge intra-row +/-X propagation in registers (bounded <= 15 hops). */
                for (int32_t hop = 0; hop < 15; hop++) {
                    const uint8x16_t s_nb = vmaxq_u8(vextq_u8(v_zero, cur_sky, 15), vextq_u8(cur_sky, v_zero, 1));
                    const uint8x16_t next_sky = vmaxq_u8(cur_sky, vandq_u8(vqsubq_u8(s_nb, atten), passable));
                    uint8x16_t diff = veorq_u8(next_sky, cur_sky);
                    cur_sky = next_sky;
                    if (has_blk) {
                        const uint8x16_t b_nb = vmaxq_u8(vextq_u8(v_zero, cur_blk, 15), vextq_u8(cur_blk, v_zero, 1));
                        const uint8x16_t next_blk = vmaxq_u8(cur_blk, vandq_u8(vqsubq_u8(b_nb, atten), passable));
                        diff = vorrq_u8(diff, veorq_u8(next_blk, cur_blk));
                        cur_blk = next_blk;
                    }
                    if (vmaxvq_u8(diff) == 0u) {
                        break;
                    }
                }

                const uint8x16_t new_packed = vorrq_u8(vshlq_n_u8(cur_blk, 4), cur_sky);
                const uint8x16_t row_diff = veorq_u8(new_packed, cur_packed);
                if (vmaxvq_u8(row_diff) != 0u) {
                    vst1q_u8(scratch_light_grid + z_base, new_packed);
                    any_changed = vorrq_u8(any_changed, row_diff);
                }
            }
        }

        /* Bottom-up + reverse-Z + intra-row X relaxation sweep. */
        for (int32_t y = 0; y < H; y++) {
            const int32_t row_base = y << 8;
            for (int32_t lz = 15; lz >= 0; lz--) {
                const int32_t z_base = row_base | (lz << 4);
                const uint8x16_t op = vandq_u8(vld1q_u8(voxel_info + z_base), v_15);
                const uint8x16_t passable = vcltq_u8(op, v_15);
                if (vmaxvq_u8(passable) == 0u) {
                    continue;
                }
                const uint8x16_t atten = vmaxq_u8(op, v_one);
                const uint8x16_t cur_packed = vld1q_u8(scratch_light_grid + z_base);
                uint8x16_t cur_sky = vandq_u8(cur_packed, v_15);
                uint8x16_t cur_blk = vshrq_n_u8(cur_packed, 4);

                uint8x16_t max_sky = v_zero;
                uint8x16_t max_blk = v_zero;
                if (y > 0) {
                    const uint8x16_t dn = vld1q_u8(scratch_light_grid + z_base - 256);
                    max_sky = vandq_u8(dn, v_15);
                    if (has_blk) max_blk = vshrq_n_u8(dn, 4);
                }
                if (lz < 15) {
                    const uint8x16_t zp = vld1q_u8(scratch_light_grid + z_base + 16);
                    max_sky = vmaxq_u8(max_sky, vandq_u8(zp, v_15));
                    if (has_blk) max_blk = vmaxq_u8(max_blk, vshrq_n_u8(zp, 4));
                }

                cur_sky = vmaxq_u8(cur_sky, vandq_u8(vqsubq_u8(max_sky, atten), passable));
                if (has_blk) {
                    cur_blk = vmaxq_u8(cur_blk, vandq_u8(vqsubq_u8(max_blk, atten), passable));
                }

                for (int32_t hop = 0; hop < 15; hop++) {
                    const uint8x16_t s_nb = vmaxq_u8(vextq_u8(v_zero, cur_sky, 15), vextq_u8(cur_sky, v_zero, 1));
                    const uint8x16_t next_sky = vmaxq_u8(cur_sky, vandq_u8(vqsubq_u8(s_nb, atten), passable));
                    uint8x16_t diff = veorq_u8(next_sky, cur_sky);
                    cur_sky = next_sky;
                    if (has_blk) {
                        const uint8x16_t b_nb = vmaxq_u8(vextq_u8(v_zero, cur_blk, 15), vextq_u8(cur_blk, v_zero, 1));
                        const uint8x16_t next_blk = vmaxq_u8(cur_blk, vandq_u8(vqsubq_u8(b_nb, atten), passable));
                        diff = vorrq_u8(diff, veorq_u8(next_blk, cur_blk));
                        cur_blk = next_blk;
                    }
                    if (vmaxvq_u8(diff) == 0u) {
                        break;
                    }
                }

                const uint8x16_t new_packed = vorrq_u8(vshlq_n_u8(cur_blk, 4), cur_sky);
                const uint8x16_t row_diff = veorq_u8(new_packed, cur_packed);
                if (vmaxvq_u8(row_diff) != 0u) {
                    vst1q_u8(scratch_light_grid + z_base, new_packed);
                    any_changed = vorrq_u8(any_changed, row_diff);
                }
            }
        }

        if (vmaxvq_u8(any_changed) == 0u) {
            break;
        }
    }

    /* Pass 3: NEON nibble packing (16 voxels -> 8 bytes) + per-section summary flags. */
    for (int32_t s = 0; s < active_secs; s++) {
        const int32_t y_base = s << 4;
        const int32_t out_sec_off = s * 2048;
        uint8x16_t v_sky_or = v_zero;
        uint8x16_t v_sky_and = v_15;
        uint8x16_t v_blk_or = v_zero;
        uint8x16_t v_leak = v_zero;

        for (int32_t ly = 0; ly < 16; ly++) {
            const uint8_t* row = scratch_light_grid + ((y_base + ly) << 8);
            uint8_t* sky_out = out_sky_nibbles + out_sec_off + (ly << 7);
            uint8_t* blk_out = has_blk ? (out_blk_nibbles + out_sec_off + (ly << 7)) : NULL;

            for (int32_t chunk = 0; chunk < 16; chunk++) {
                const uint8x16_t v = vld1q_u8(row + (chunk << 4));
                const uint8x16_t sky = vandq_u8(v, v_15);
                const uint8x16_t blk = vshrq_n_u8(v, 4);
                v_sky_or = vorrq_u8(v_sky_or, sky);
                v_sky_and = vandq_u8(v_sky_and, sky);
                v_blk_or = vorrq_u8(v_blk_or, blk);
                if (s == 0 && ly == 0) {
                    v_leak = vorrq_u8(v_leak, v);
                }
                const uint8x8_t sky_even = vget_low_u8(vuzp1q_u8(sky, sky));
                const uint8x8_t sky_odd = vget_low_u8(vuzp2q_u8(sky, sky));
                vst1_u8(sky_out + (chunk << 3), vorr_u8(sky_even, vshl_n_u8(sky_odd, 4)));
                if (blk_out != NULL) {
                    const uint8x8_t blk_even = vget_low_u8(vuzp1q_u8(blk, blk));
                    const uint8x8_t blk_odd = vget_low_u8(vuzp2q_u8(blk, blk));
                    vst1_u8(blk_out + (chunk << 3), vorr_u8(blk_even, vshl_n_u8(blk_odd, 4)));
                }
            }
        }
        uint8_t f = 0u;
        if (vmaxvq_u8(v_sky_or) == 0u) f |= 1u;
        if (vminvq_u8(v_sky_and) == 15u) f |= 2u;
        if (vmaxvq_u8(v_blk_or) == 0u) f |= 4u;
        if (vmaxvq_u8(v_leak) != 0u) f |= 8u;
        out_sec_flags[s] = f;
    }

    return GL_OK;
}

/* Overflow-safe baseline ARMv8-A NEON int8 x int8 -> int32 dot product. */
static inline int32_t gl_dot_i8_neon_baseline(const int8_t* a, const int8_t* b, int32_t len, int32_t bias) {
    int32x4_t acc = vdupq_n_s32(0);
    int32_t k = 0;
    for (; k + 16 <= len; k += 16) {
        const int8x16_t va = vld1q_s8(a + k);
        const int8x16_t vb = vld1q_s8(b + k);
        const int16x8_t p_lo = vmull_s8(vget_low_s8(va), vget_low_s8(vb));
        const int16x8_t p_hi = vmull_s8(vget_high_s8(va), vget_high_s8(vb));
        acc = vpadalq_s16(acc, p_lo);
        acc = vpadalq_s16(acc, p_hi);
    }
    int32_t sum = bias + vaddvq_s32(acc);
    for (; k < len; k++) {
        sum += (int32_t)a[k] * (int32_t)b[k];
    }
    return sum;
}

#if defined(__GNUC__) || defined(__clang__)
__attribute__((target("+dotprod")))
static int32_t gl_dot_i8_neon_sdot(const int8_t* a, const int8_t* b, int32_t len, int32_t bias) {
    int32x4_t acc = vdupq_n_s32(0);
    int32_t k = 0;
    for (; k + 16 <= len; k += 16) {
        const int8x16_t va = vld1q_s8(a + k);
        const int8x16_t vb = vld1q_s8(b + k);
        acc = vdotq_s32(acc, va, vb);
    }
    int32_t sum = bias + vaddvq_s32(acc);
    for (; k < len; k++) {
        sum += (int32_t)a[k] * (int32_t)b[k];
    }
    return sum;
}
#endif

int32_t gl_entity_k4_mlp_eval_batch_neon(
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
    int32_t use_dotprod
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

#if !defined(__GNUC__) && !defined(__clang__)
    (void)use_dotprod;
#endif

    for (int32_t i = 0; i < n; i++) {
        const int8_t* xi = x_in + (size_t)i * (size_t)d_in;
        for (int32_t o = 0; o < h1; o++) {
            const int8_t* wo = w1 + (size_t)o * (size_t)d_in;
#if defined(__GNUC__) || defined(__clang__)
            int32_t acc = use_dotprod ? gl_dot_i8_neon_sdot(xi, wo, d_in, b1[o])
                                      : gl_dot_i8_neon_baseline(xi, wo, d_in, b1[o]);
#else
            int32_t acc = gl_dot_i8_neon_baseline(xi, wo, d_in, b1[o]);
#endif
            if (acc < 0) acc = 0;
            const int64_t sc = ((int64_t)acc * (int64_t)m1) >> (uint32_t)sh1;
            a1[o] = (int8_t)(sc > 127 ? 127 : sc);
        }
        for (int32_t o = 0; o < h2; o++) {
            const int8_t* wo = w2 + (size_t)o * (size_t)h1;
#if defined(__GNUC__) || defined(__clang__)
            int32_t acc = use_dotprod ? gl_dot_i8_neon_sdot(a1, wo, h1, b2[o])
                                      : gl_dot_i8_neon_baseline(a1, wo, h1, b2[o]);
#else
            int32_t acc = gl_dot_i8_neon_baseline(a1, wo, h1, b2[o]);
#endif
            if (acc < 0) acc = 0;
            const int64_t sc = ((int64_t)acc * (int64_t)m2) >> (uint32_t)sh2;
            a2[o] = (int8_t)(sc > 127 ? 127 : sc);
        }
        int32_t* dst = (out_logits != NULL) ? (out_logits + (size_t)i * (size_t)d_out) : logits;
        for (int32_t o = 0; o < d_out; o++) {
            const int8_t* wo = w3 + (size_t)o * (size_t)h2;
#if defined(__GNUC__) || defined(__clang__)
            dst[o] = use_dotprod ? gl_dot_i8_neon_sdot(a2, wo, h2, b3[o])
                                 : gl_dot_i8_neon_baseline(a2, wo, h2, b3[o]);
#else
            dst[o] = gl_dot_i8_neon_baseline(a2, wo, h2, b3[o]);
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
} GlNeonTrackerEntity64;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(GlNeonTrackerEntity64) == 64, "GlNeonTrackerEntity64 must be 64 bytes");
#endif

static inline int8_t gl_neon_pack_degrees(float angle) {
    const float scaled = (angle * 256.0f) / 360.0f;
    const int32_t i = (int32_t)scaled;
    const int32_t fl = (scaled < (float)i) ? (i - 1) : i;
    return (int8_t)(fl & 0xFF);
}

int32_t gl_entity_tracker_eval_batch_neon(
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

    const GlNeonTrackerEntity64* recs = (const GlNeonTrackerEntity64*)in_records64;
    const float64x2_t v_thresh = vdupq_n_f64(7.62939453125E-6);
    const float32x4_t v_256 = vdupq_n_f32(256.0f);
    const float32x4_t v_360 = vdupq_n_f32(360.0f);

    int32_t i = 0;
    for (; i + 2 <= count; i += 2) {
        const GlNeonTrackerEntity64 r0 = recs[i];
        const GlNeonTrackerEntity64 r1 = recs[i + 1];

        const float64x2_t cx = { r0.cur_x, r1.cur_x };
        const float64x2_t cy = { r0.cur_y, r1.cur_y };
        const float64x2_t cz = { r0.cur_z, r1.cur_z };
        const float64x2_t bx = { r0.base_x, r1.base_x };
        const float64x2_t by = { r0.base_y, r1.base_y };
        const float64x2_t bz = { r0.base_z, r1.base_z };

        const float64x2_t dx = vsubq_f64(cx, bx);
        const float64x2_t dy = vsubq_f64(cy, by);
        const float64x2_t dz = vsubq_f64(cz, bz);
        /* Unfused mul+add matches scalar -ffp-contract=off bit-for-bit. */
        const float64x2_t d2 = vaddq_f64(vaddq_f64(vmulq_f64(dx, dx), vmulq_f64(dy, dy)), vmulq_f64(dz, dz));
        const uint64x2_t moved = vcgeq_f64(d2, v_thresh);

        /* Pack y_rot, x_rot, y_head_rot for r0 (lanes 0..2) and r1 (lanes 0..2). */
        const float32x4_t a0 = { r0.y_rot, r0.x_rot, r0.y_head_rot, 0.0f };
        const float32x4_t a1 = { r1.y_rot, r1.x_rot, r1.y_head_rot, 0.0f };
        const int32x4_t p0 = vcvtq_s32_f32(vrndmq_f32(vdivq_f32(vmulq_f32(a0, v_256), v_360)));
        const int32x4_t p1 = vcvtq_s32_f32(vrndmq_f32(vdivq_f32(vmulq_f32(a1, v_256), v_360)));
        int32_t q0[4], q1[4];
        vst1q_s32(q0, p0);
        vst1q_s32(q1, p1);

        uint8_t f0 = (vgetq_lane_u64(moved, 0) != 0ULL) ? 1u : 0u;
        const int32_t yr0 = (int32_t)(int8_t)(q0[0] & 0xFF);
        const int32_t xr0 = (int32_t)(int8_t)(q0[1] & 0xFF);
        const int32_t hr0 = (int32_t)(int8_t)(q0[2] & 0xFF);
        if (yr0 != (int32_t)r0.last_y_rot || xr0 != (int32_t)r0.last_x_rot) f0 |= 2u;
        if (hr0 != (int32_t)r0.last_y_head_rot) f0 |= 4u;
        out_flags[i] = f0;

        uint8_t f1 = (vgetq_lane_u64(moved, 1) != 0ULL) ? 1u : 0u;
        const int32_t yr1 = (int32_t)(int8_t)(q1[0] & 0xFF);
        const int32_t xr1 = (int32_t)(int8_t)(q1[1] & 0xFF);
        const int32_t hr1 = (int32_t)(int8_t)(q1[2] & 0xFF);
        if (yr1 != (int32_t)r1.last_y_rot || xr1 != (int32_t)r1.last_x_rot) f1 |= 2u;
        if (hr1 != (int32_t)r1.last_y_head_rot) f1 |= 4u;
        out_flags[i + 1] = f1;
    }

    for (; i < count; i++) {
        const GlNeonTrackerEntity64 r = recs[i];
        const double dx = r.cur_x - r.base_x;
        const double dy = r.cur_y - r.base_y;
        const double dz = r.cur_z - r.base_z;
        uint8_t flags = (dx * dx + dy * dy + dz * dz >= 7.62939453125E-6) ? 1u : 0u;
        const int32_t yr = (int32_t)gl_neon_pack_degrees(r.y_rot);
        const int32_t xr = (int32_t)gl_neon_pack_degrees(r.x_rot);
        if (yr != (int32_t)r.last_y_rot || xr != (int32_t)r.last_x_rot) flags |= 2u;
        const int32_t hr = (int32_t)gl_neon_pack_degrees(r.y_head_rot);
        if (hr != (int32_t)r.last_y_head_rot) flags |= 4u;
        out_flags[i] = flags;
    }
    return GL_OK;
}

/* =========================================================================
 * Single-pass MC 26.3 wire fast paths (ARM64 NEON, goldleaf-ADR-045 ZCR-05)
 * ========================================================================= */

void gl_wire_bswap_clamp_flat4_neon(const uint8_t* src2048, uint8_t* dst2048, int32_t pal_len) {
    if (pal_len >= 16) {
        for (int32_t i = 0; i < 2048; i += 16) {
            const uint8x16_t v = vld1q_u8(src2048 + i);
            vst1q_u8(dst2048 + i, vrev64q_u8(v));
        }
        return;
    }
    const uint8x16_t v_nmask = vdupq_n_u8(0x0Fu);
    const uint8x16_t v_pal = vdupq_n_u8((uint8_t)pal_len);
    for (int32_t i = 0; i < 2048; i += 16) {
        const uint8x16_t v = vld1q_u8(src2048 + i);
        uint8x16_t lo = vandq_u8(v, v_nmask);
        uint8x16_t hi = vshrq_n_u8(v, 4);
        lo = vandq_u8(lo, vcltq_u8(lo, v_pal));
        hi = vandq_u8(hi, vcltq_u8(hi, v_pal));
        const uint8x16_t merged = vorrq_u8(lo, vshlq_n_u8(hi, 4));
        vst1q_u8(dst2048 + i, vrev64q_u8(merged));
    }
}

void gl_wire_bswap_clamp_flat8_neon(const uint8_t* src4096, uint8_t* dst4096, int32_t pal_len) {
    if (pal_len >= 256) {
        for (int32_t i = 0; i < 4096; i += 16) {
            const uint8x16_t v = vld1q_u8(src4096 + i);
            vst1q_u8(dst4096 + i, vrev64q_u8(v));
        }
        return;
    }
    const uint8x16_t v_pal = vdupq_n_u8((uint8_t)pal_len);
    for (int32_t i = 0; i < 4096; i += 16) {
        const uint8x16_t v = vld1q_u8(src4096 + i);
        const uint8x16_t clamped = vandq_u8(v, vcltq_u8(v, v_pal));
        vst1q_u8(dst4096 + i, vrev64q_u8(clamped));
    }
}

void gl_wire_spread_flat1to4_neon(const uint8_t* src512, uint8_t* dst2048) {
    static const uint8_t kLut[16] = {
        0x00u, 0x01u, 0x10u, 0x11u, 0u, 0u, 0u, 0u, 0u, 0u, 0u, 0u, 0u, 0u, 0u, 0u
    };
    const uint8x16_t v_lut = vld1q_u8(kLut);
    const uint8x16_t v_mask2 = vdupq_n_u8(0x03u);
    /* 4 input bytes (32 1-bit voxels) -> 16 output bytes (2 big-endian u64 words). */
    for (int32_t i = 0; i < 512; i += 4) {
        const uint8_t b0 = src512[i + 0];
        const uint8_t b1 = src512[i + 1];
        const uint8_t b2 = src512[i + 2];
        const uint8_t b3 = src512[i + 3];
        const uint8_t raw[16] = {
            (uint8_t)(b0 & 3u), (uint8_t)((b0 >> 2) & 3u), (uint8_t)((b0 >> 4) & 3u), (uint8_t)((b0 >> 6) & 3u),
            (uint8_t)(b1 & 3u), (uint8_t)((b1 >> 2) & 3u), (uint8_t)((b1 >> 4) & 3u), (uint8_t)((b1 >> 6) & 3u),
            (uint8_t)(b2 & 3u), (uint8_t)((b2 >> 2) & 3u), (uint8_t)((b2 >> 4) & 3u), (uint8_t)((b2 >> 6) & 3u),
            (uint8_t)(b3 & 3u), (uint8_t)((b3 >> 2) & 3u), (uint8_t)((b3 >> 4) & 3u), (uint8_t)((b3 >> 6) & 3u)
        };
        const uint8x16_t pairs = vandq_u8(vld1q_u8(raw), v_mask2);
        const uint8x16_t nibs = vqtbl1q_u8(v_lut, pairs);
        vst1q_u8(dst2048 + (i << 2), vrev64q_u8(nibs));
    }
}

void gl_wire_spread_flat2to4_neon(const uint8_t* src1024, uint8_t* dst2048, int32_t pal_len) {
    uint8_t lut16[16];
    for (int32_t k = 0; k < 16; k++) {
        const int32_t v0 = k & 3;
        const int32_t v1 = (k >> 2) & 3;
        const uint8_t c0 = (uint8_t)(v0 < pal_len ? v0 : 0);
        const uint8_t c1 = (uint8_t)(v1 < pal_len ? v1 : 0);
        lut16[k] = (uint8_t)(c0 | (c1 << 4));
    }
    const uint8x16_t v_lut = vld1q_u8(lut16);
    const uint8x16_t v_nmask = vdupq_n_u8(0x0Fu);
    /* 16 input bytes (64 2-bit voxels) -> 32 output bytes (4 big-endian u64 words). */
    for (int32_t i = 0; i < 1024; i += 16) {
        const uint8x16_t v = vld1q_u8(src1024 + i);
        const uint8x16_t lo_b = vqtbl1q_u8(v_lut, vandq_u8(v, v_nmask));
        const uint8x16_t hi_b = vqtbl1q_u8(v_lut, vshrq_n_u8(v, 4));
        const uint8x16_t out0 = vrev64q_u8(vzip1q_u8(lo_b, hi_b));
        const uint8x16_t out1 = vrev64q_u8(vzip2q_u8(lo_b, hi_b));
        vst1q_u8(dst2048 + (i << 1), out0);
        vst1q_u8(dst2048 + (i << 1) + 16, out1);
    }
}

/* =========================================================================
 * ABI 4u: ARM64 NEON LCP flat octant bitpack/unpack & SEC-DED (72,64)
 * ========================================================================= */

static const uint64_t kNeonHammingMasks[7] = {
    0xAB55555556AAAD5BULL,
    0xCD9999999B33366DULL,
    0xF1E1E1E1E3C3C78EULL,
    0x01FE01FE03FC07F0ULL,
    0x01FFFE0003FFF800ULL,
    0x01FFFFFFFC000000ULL,
    0xFE00000000000000ULL
};

static const int8_t kNeonSyndromeToBit[128] = {
     -1,  -1,  -1,   0,  -1,   1,   2,   3,  -1,   4,   5,   6,   7,   8,   9,  10,
     -1,  11,  12,  13,  14,  15,  16,  17,  18,  19,  20,  21,  22,  23,  24,  25,
     -1,  26,  27,  28,  29,  30,  31,  32,  33,  34,  35,  36,  37,  38,  39,  40,
     41,  42,  43,  44,  45,  46,  47,  48,  49,  50,  51,  52,  53,  54,  55,  56,
     -1,  57,  58,  59,  60,  61,  62,  63,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,
     -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1,  -1
};

static inline uint32_t gl_neon_popcnt64(uint64_t x) {
    const uint8x8_t v = vcnt_u8(vreinterpret_u8_u64(vdup_n_u64(x)));
    return (uint32_t)vaddv_u8(v);
}

int32_t gl_lcp_pack_flat_octant_neon(const uint8_t* indices64, int32_t bits, uint8_t* out_packed) {
    if (bits == 8) {
        for (int32_t i = 0; i < 64; i += 16) {
            vst1q_u8(out_packed + i, vld1q_u8(indices64 + i));
        }
        return GL_OK;
    }
    if (bits == 4) {
        const uint8x16_t v_nmask = vdupq_n_u8(0x0Fu);
        for (int32_t i = 0; i < 64; i += 32) {
            const uint8x16x2_t d = vld2q_u8(indices64 + i);
            const uint8x16_t lo = vandq_u8(d.val[0], v_nmask);
            const uint8x16_t hi = vshlq_n_u8(vandq_u8(d.val[1], v_nmask), 4);
            vst1q_u8(out_packed + (i >> 1), vorrq_u8(lo, hi));
        }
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

int32_t gl_lcp_unpack_flat_octant_neon(
    const uint8_t* slice,
    int32_t bits,
    const int32_t* palette,
    int32_t pal_len,
    int32_t* out_morton64
) {
    if (bits == 8) {
        for (int32_t i = 0; i < 64; i++) {
            const int32_t idx = (int32_t)slice[i];
            if (GL_UNLIKELY(idx >= pal_len)) return GL_ERR_CORRUPT;
            out_morton64[i] = palette[idx];
        }
        return GL_OK;
    }
    if (bits == 4) {
        const uint8x16_t v_nmask = vdupq_n_u8(0x0Fu);
        for (int32_t i = 0; i < 32; i += 16) {
            const uint8x16_t v = vld1q_u8(slice + i);
            uint8_t lo[16], hi[16];
            vst1q_u8(lo, vandq_u8(v, v_nmask));
            vst1q_u8(hi, vshrq_n_u8(v, 4));
            for (int32_t k = 0; k < 16; k++) {
                if (GL_UNLIKELY((int32_t)lo[k] >= pal_len || (int32_t)hi[k] >= pal_len)) {
                    return GL_ERR_CORRUPT;
                }
                out_morton64[(i + k) * 2] = palette[lo[k]];
                out_morton64[(i + k) * 2 + 1] = palette[hi[k]];
            }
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
        out_morton64[m] = palette[idx];
        bit_pos += bits;
    }
    return GL_OK;
}

int32_t gl_lcp_secded_encode_batch_neon(const int64_t* words, int32_t count, uint8_t* out_bytes) {
    for (int32_t i = 0; i < count; i++) {
        const uint64_t w = (uint64_t)words[i];
        uint32_t pbits = 0u;
        for (int32_t p = 0; p < 7; p++) {
            pbits |= (gl_neon_popcnt64(w & kNeonHammingMasks[p]) & 1u) << (uint32_t)p;
        }
        const uint32_t overall = (gl_neon_popcnt64(w) + (uint32_t)gl_popcount32(pbits)) & 1u;
        uint8_t* dst = out_bytes + (size_t)i * 9u;
        memcpy(dst, &w, 8);
        dst[8] = (uint8_t)(pbits | (overall << 7));
    }
    return GL_OK;
}

int32_t gl_lcp_secded_decode_batch_neon(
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
        for (int32_t p = 0; p < 7; p++) {
            comp_h |= (gl_neon_popcnt64(w & kNeonHammingMasks[p]) & 1u) << (uint32_t)p;
        }
        const uint32_t syn = stored_h ^ comp_h;
        const uint32_t total_ones = (gl_neon_popcnt64(w) + (uint32_t)gl_popcount32(stored_h) + stored_ov) & 1u;
        if (syn == 0u && total_ones == 0u) {
            out_words[i] = (int64_t)w;
        } else if (total_ones == 1u) {
            if (syn == 0u || (syn & (syn - 1u)) == 0u) {
                out_words[i] = (int64_t)w;
                corrected++;
            } else {
                const int32_t bit = (syn < 128u) ? (int32_t)kNeonSyndromeToBit[syn] : -1;
                if (bit < 0) return GL_ERR_CORRUPT;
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

#endif /* __aarch64__ || _M_ARM64 */
