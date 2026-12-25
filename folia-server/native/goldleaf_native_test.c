/*
 * Standalone C11 ASan + UBSan parity and adversarial bounds test harness for
 * libgoldleaf_native (goldleaf-ADR-028 §5 Gate 2).
 */

#include "goldleaf_native.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define ASSERT_EQ_I32(expected, actual, msg) do { \
    int32_t _e = (expected); \
    int32_t _a = (actual); \
    if (_e != _a) { \
        fprintf(stderr, "FAIL [%s]: expected=%d actual=%d\n", (msg), _e, _a); \
        return 1; \
    } \
} while (0)

#define ASSERT_EQ_U64(expected, actual, msg) do { \
    uint64_t _e = (expected); \
    uint64_t _a = (actual); \
    if (_e != _a) { \
        fprintf(stderr, "FAIL [%s]: expected=0x%llx actual=0x%llx\n", \
            (msg), (unsigned long long)_e, (unsigned long long)_a); \
        return 1; \
    } \
} while (0)

#define ASSERT_EQ_I32_CLEANUP(expected, actual, msg) do { \
    int32_t _e = (expected); \
    int32_t _a = (actual); \
    if (_e != _a) { \
        fprintf(stderr, "FAIL [%s]: expected=%d actual=%d\n", (msg), _e, _a); \
        rc = 1; \
        goto cleanup; \
    } \
} while (0)

#define ASSERT_EQ_U64_CLEANUP(expected, actual, msg) do { \
    uint64_t _e = (expected); \
    uint64_t _a = (actual); \
    if (_e != _a) { \
        fprintf(stderr, "FAIL [%s]: expected=0x%llx actual=0x%llx\n", \
            (msg), (unsigned long long)_e, (unsigned long long)_a); \
        rc = 1; \
        goto cleanup; \
    } \
} while (0)

static uint32_t next_u32(uint32_t* state) {
    uint32_t x = *state;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    *state = x;
    return x;
}

static int test_abi_and_bounds(void) {
    ASSERT_EQ_I32((int32_t)GOLDLEAF_NATIVE_ABI_VERSION, (int32_t)goldleaf_native_abi_version(), "abi_version");

    uint64_t mask = 0;
    int32_t dummy[4] = {0, 0, 0, 0};
    ASSERT_EQ_I32(GL_ERR_NULL, gl_antixray_octree_mask64(NULL, 4096, 0, &mask), "octree_null_in");
    ASSERT_EQ_I32(GL_ERR_NULL, gl_antixray_octree_mask64(dummy, 4096, 0, NULL), "octree_null_out");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_antixray_octree_mask64(dummy, 4095, 0, &mask), "octree_bad_len");

    int32_t stats[3] = {0, 0, 0};
    uint8_t tiny_mask[1] = {0};
    ASSERT_EQ_I32(GL_ERR_NULL, gl_antixray_obfuscate_mode1(
        NULL, dummy, 4096, 0, tiny_mask, 1, tiny_mask, 1, 1, 0, stats), "mode1_null");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_antixray_obfuscate_mode2(
        dummy, dummy, 4096, 0, tiny_mask, 1, dummy, 0, 0, stats), "mode2_empty_repl");

    int64_t raw[1] = {0};
    uint8_t out_b[4] = {0};
    int32_t lut[4] = {0};
    ASSERT_EQ_I32(GL_ERR_NULL, gl_lca_encode_flat_bitpack(
        NULL, 1, 4, 4, 4, lut, 4096, out_b, 0, 4, &mask), "lca_enc_null");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_lca_encode_flat_bitpack(
        raw, 256, 3, 4, 4, lut, 4096, out_b, 0, 4, &mask), "lca_enc_bad_bits");
    ASSERT_EQ_I32(GL_ERR_OUTPUT_TOO_SMALL, gl_lca_encode_flat_bitpack(
        raw, 256, 4, 4, 4, lut, 4096, out_b, 0, 4, &mask), "lca_enc_small_out");
    ASSERT_EQ_I32(GL_ERR_OUTPUT_TOO_SMALL, gl_lca_unpack_flat_ordinals(
        out_b, 4, 4, 4, dummy, 4), "lca_unpack_small_out");
    int32_t* scratch = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    if (!scratch) return 1;
    const int32_t short_res = gl_lca_unpack_flat_ordinals(out_b, 4, 4, 4, scratch, GOLDLEAF_SECTION_VOXELS);
    free(scratch);
    ASSERT_EQ_I32(GL_ERR_BOUNDS, short_res, "lca_unpack_short_payload");
    return 0;
}

static int test_octree_and_unpack_parity(void) {
    int rc = 0;
    int32_t* blocks = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* out_scalar = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* out_active = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    uint8_t* payload = (uint8_t*)calloc(6144, sizeof(uint8_t));
    if (!blocks || !out_scalar || !out_active || !payload) {
        rc = 1;
        goto cleanup;
    }

    uint32_t rng = 0x12345678u;
    for (int trial = 0; trial < 16; trial++) {
        for (int i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            blocks[i] = (next_u32(&rng) % 10 == 0) ? (int32_t)(next_u32(&rng) & 31u) : 0;
        }
        uint64_t m_scalar = 0, m_active = 0;
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_octree_mask64_scalar(blocks, GOLDLEAF_SECTION_VOXELS, 0, &m_scalar), "oct_s");
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_octree_mask64(blocks, GOLDLEAF_SECTION_VOXELS, 0, &m_active), "oct_a");
        ASSERT_EQ_U64_CLEANUP(m_scalar, m_active, "octree_parity");
    }

    const int32_t bit_widths[] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 12};
    for (size_t b = 0; b < sizeof(bit_widths) / sizeof(bit_widths[0]); b++) {
        const int32_t bits = bit_widths[b];
        const int32_t bytes = (GOLDLEAF_SECTION_VOXELS * bits + 7) >> 3;
        for (int32_t i = 0; i < bytes; i++) {
            payload[i] = (uint8_t)(next_u32(&rng) & 0xFFu);
        }
        const int32_t pal_len = (1 << (bits > 4 ? 4 : bits)) - 1;
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_flat_ordinals_scalar(payload, bytes, bits, pal_len, out_scalar, GOLDLEAF_SECTION_VOXELS), "upk_s");
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_flat_ordinals(payload, bytes, bits, pal_len, out_active, GOLDLEAF_SECTION_VOXELS), "upk_a");
        if (memcmp(out_scalar, out_active, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0) {
            fprintf(stderr, "FAIL: unpack parity mismatch for bits=%d\n", bits);
            rc = 1;
            goto cleanup;
        }
    }

cleanup:
    free(blocks);
    free(out_scalar);
    free(out_active);
    free(payload);
    return rc;
}

static int test_lca_encode_roundtrip(void) {
    int rc = 0;
    int32_t* lut = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* unpacked = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int64_t* raw = (int64_t*)calloc(512, sizeof(int64_t));
    uint8_t* out = (uint8_t*)calloc(4128, sizeof(uint8_t));
    if (!lut || !unpacked || !raw || !out) {
        rc = 1;
        goto cleanup;
    }
    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        lut[i] = (i >> 6) & 63;
    }

    const int32_t storage_bits = 4;
    const int32_t flat_bits = 3;
    const int32_t pal_len = 6;
    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        const int32_t val = (i * 5 + 1) % pal_len;
        const int32_t w = i >> 4;
        const int32_t shift = (i & 15) << 2;
        raw[w] |= ((int64_t)val) << shift;
    }

    uint64_t octree_mask = 0;
    const int32_t off = 16;
    ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_encode_flat_bitpack(
        raw, 256, storage_bits, flat_bits, pal_len, lut, GOLDLEAF_SECTION_VOXELS, out, off, 4128, &octree_mask), "lca_enc_rt");
    ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_flat_ordinals(
        out + off, (GOLDLEAF_SECTION_VOXELS * flat_bits) >> 3, flat_bits, pal_len, unpacked, GOLDLEAF_SECTION_VOXELS), "lca_upk_rt");
    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        ASSERT_EQ_I32_CLEANUP((i * 5 + 1) % pal_len, unpacked[i], "lca_rt_voxel");
    }

    /* Inject out-of-range ordinal -> must return GL_ERR_BOUNDS. */
    raw[0] |= ((int64_t)pal_len);
    ASSERT_EQ_I32_CLEANUP(GL_ERR_BOUNDS, gl_lca_encode_flat_bitpack(
        raw, 256, storage_bits, flat_bits, pal_len, lut, GOLDLEAF_SECTION_VOXELS, out, off, 4128, &octree_mask), "lca_enc_oob");

cleanup:
    free(lut);
    free(unpacked);
    free(raw);
    free(out);
    return rc;
}

static int test_ore_rasterize_batch(void) {
    int32_t meta4[8] = {
        10, 20, 10, (17) | (10 << 8) | (10 << 16),
        12, -20, 14, (9) | (6 << 8) | (6 << 16)
    };
    float rel6[12] = {
        2.0f, 7.0f, 2.0f, 6.0f, 2.0f, 7.0f,
        1.0f, 4.0f, 1.0f, 4.0f, 1.0f, 4.0f
    };
    uint64_t seeds2[4] = {
        0x123456789ABCDEF0ULL, 0x0FEDCBA987654321ULL,
        0xCAFEBABE1337BEEFULL, 0xDEADBEEF42424242ULL
    };
    int32_t slices[4] = {0, 0, 0, 0};
    uint32_t voxels[2048];
    int32_t total = -1;

    ASSERT_EQ_I32(GL_ERR_NULL, gl_ore_rasterize_veins_batch(
        NULL, rel6, seeds2, 2, 0, 0, -64, 319, slices, voxels, 2048, &total), "ore_null");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_ore_rasterize_veins_batch(
        meta4, rel6, seeds2, -1, 0, 0, -64, 319, slices, voxels, 2048, &total), "ore_neg_cnt");
    ASSERT_EQ_I32(GL_OK, gl_ore_rasterize_veins_batch(
        meta4, rel6, seeds2, 2, 0, 0, -64, 319, slices, voxels, 2048, &total), "ore_ok");
    if (total <= 0 || slices[1] <= 0 || slices[3] <= 0 || slices[0] != 0 || slices[2] != slices[1] || total != slices[1] + slices[3]) {
        fprintf(stderr, "FAIL [ore_counts]: total=%d s0=(%d,%d) s1=(%d,%d)\n",
            total, slices[0], slices[1], slices[2], slices[3]);
        return 1;
    }

    /* Tight buffer forces overflow -> slice count must report -1 fail-closed without OOB writes. */
    int32_t tiny_total = -1;
    ASSERT_EQ_I32(GL_OK, gl_ore_rasterize_veins_batch(
        meta4, rel6, seeds2, 2, 0, 0, -64, 319, slices, voxels, 4, &tiny_total), "ore_overflow_safe");
    ASSERT_EQ_I32(-1, slices[1], "ore_overflow_v0");
    return 0;
}

static int test_light_compute_chunk(void) {
    int rc = 0;
    const int32_t secs = 2;
    uint8_t* voxels = (uint8_t*)calloc((size_t)secs * 4096u, 1);
    uint8_t* scratch = (uint8_t*)calloc((size_t)secs * 4096u, 1);
    uint8_t* sky_out = (uint8_t*)calloc((size_t)secs * 2048u, 1);
    uint8_t* blk_out = (uint8_t*)calloc((size_t)secs * 2048u, 1);
    uint8_t flags[2] = {0, 0};
    if (!voxels || !scratch || !sky_out || !blk_out) {
        rc = 1;
        goto cleanup;
    }

    /* Solid opaque floor at y=0..15 (section 0), open air in section 1, torch at (8,16,8). */
    for (int32_t y = 0; y < 16; y++) {
        memset(voxels + (y << 8), 15, 256);
    }
    voxels[(16 << 8) | (8 << 4) | 8] = (uint8_t)(14u << 4u);

    ASSERT_EQ_I32_CLEANUP(GL_ERR_NULL, gl_light_compute_chunk(
        NULL, secs, 1, scratch, secs * 4096, sky_out, blk_out, flags), "light_null");
    ASSERT_EQ_I32_CLEANUP(GL_ERR_OUTPUT_TOO_SMALL, gl_light_compute_chunk(
        voxels, secs, 1, scratch, 100, sky_out, blk_out, flags), "light_small");
    ASSERT_EQ_I32_CLEANUP(GL_OK, gl_light_compute_chunk(
        voxels, secs, 1, scratch, secs * 4096, sky_out, blk_out, flags), "light_ok");

    /* Section 0 is completely opaque -> SKY_ALL_ZERO (1) | BLK_ALL_ZERO (4) == 5, no bottom leak. */
    ASSERT_EQ_I32_CLEANUP(5, (int32_t)flags[0], "light_sec0_flags");
    /* Section 1 is completely open sky -> SKY_ALL_15 (2), has block light -> not BLK_ALL_ZERO. */
    ASSERT_EQ_I32_CLEANUP(2, (int32_t)flags[1], "light_sec1_flags");
    /* Torch at (8,16,8) -> section 1, ly=0, pair=(8<<3)|(8>>1)=68, low nibble=14, neighbor (9,16,8)=13. */
    ASSERT_EQ_I32_CLEANUP(0xDE, (int32_t)blk_out[2048 + 68], "light_torch_pair");

cleanup:
    free(voxels); free(scratch); free(sky_out); free(blk_out);
    return rc;
}

static int test_lca_unpack_delta_roaring(void) {
    int rc = 0;
    int32_t* lut = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* out = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    if (!lut || !out) {
        rc = 1;
        goto cleanup;
    }
    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        lut[i] = i;
    }
    /* Container 0 (ord=1): TAG_SINGLETON subTag=0 at idx=42 -> 0x002A.
     * Container 1 (ord=2): TAG_DELTA_ARRAY count=2 gaps 10, 5 -> idx 10 and 17 -> 0x8002, 10, 5. */
    const uint8_t payload[7] = { 0x00, 0x2A, 0x80, 0x02, 10, 5, 0 };
    const int16_t offsets[2] = { 0, 2 };

    ASSERT_EQ_I32_CLEANUP(GL_ERR_NULL, gl_lca_unpack_delta_roaring(
        NULL, 7, offsets, 2, 0, ~0ULL, lut, 4096, out, 4096), "dr_null");
    ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_delta_roaring(
        payload, 7, offsets, 2, 0, ~0ULL, lut, 4096, out, 4096), "dr_ok");
    ASSERT_EQ_I32_CLEANUP(1, out[42], "dr_ord1");
    ASSERT_EQ_I32_CLEANUP(2, out[10], "dr_ord2_a");
    ASSERT_EQ_I32_CLEANUP(2, out[17], "dr_ord2_b");
    ASSERT_EQ_I32_CLEANUP(0, out[0], "dr_bg");

    /* Truncated payload must fail closed with GL_ERR_BOUNDS. */
    ASSERT_EQ_I32_CLEANUP(GL_ERR_BOUNDS, gl_lca_unpack_delta_roaring(
        payload, 4, offsets, 2, 0, ~0ULL, lut, 4096, out, 4096), "dr_trunc");

cleanup:
    free(lut); free(out);
    return rc;
}

static int test_antixray_and_encode_avx2_parity(void) {
    int rc = 0;
    int32_t* src = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* dst_s = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* dst_a = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    uint8_t* opaque = (uint8_t*)calloc(19, sizeof(uint8_t)); /* non-multiple-of-4 length tests tail gather guard */
    uint8_t* hidden = (uint8_t*)calloc(19, sizeof(uint8_t));
    int32_t* lut = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    uint8_t* enc_s = (uint8_t*)calloc(4096, sizeof(uint8_t));
    uint8_t* enc_a = (uint8_t*)calloc(4096, sizeof(uint8_t));
    int64_t* raw = (int64_t*)calloc(512, sizeof(int64_t));
    if (!src || !dst_s || !dst_a || !opaque || !hidden || !lut || !enc_s || !enc_a || !raw) {
        rc = 1;
        goto cleanup;
    }

    opaque[1] = 1; opaque[2] = 1; opaque[17] = 1; opaque[18] = 1; /* includes mask_len-1 tail index */
    hidden[17] = 1; hidden[18] = 1;
    uint32_t rng = 0x99887766u;
    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        const uint32_t r = next_u32(&rng) % 100u;
        if (r < 12u) src[i] = 0;
        else if (r < 18u) src[i] = (r & 1u) ? 17 : 18;
        else if (r == 19u) src[i] = 25; /* out-of-range block id */
        else src[i] = (r & 1u) ? 1 : 2;
        const int32_t x = i & 15;
        const int32_t z = (i >> 4) & 15;
        const int32_t y = (i >> 8) & 15;
        lut[i] = ((y >> 2) << 4) | ((z >> 2) << 2) | (x >> 2);
    }

    uint64_t octree = 0ULL;
    ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_octree_mask64(src, GOLDLEAF_SECTION_VOXELS, 0, &octree), "ax_oct");
    const uint64_t masks[2] = { octree, octree & 0x0F0F0F0F0F0F0F0FULL };
    const int32_t repl_pow2[4] = { 1, 2, 17, 18 };
    const int32_t repl_nonpow2[3] = { 1, 17, 18 };

    for (int m = 0; m < 2; m++) {
        for (int bound = 0; bound <= 1; bound++) {
            int32_t st_s[3] = {0}, st_a[3] = {0};
            ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_obfuscate_mode1_scalar(
                src, dst_s, GOLDLEAF_SECTION_VOXELS, masks[m], hidden, 19, opaque, 19, 1, bound, st_s), "m1_s");
            ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_obfuscate_mode1(
                src, dst_a, GOLDLEAF_SECTION_VOXELS, masks[m], hidden, 19, opaque, 19, 1, bound, st_a), "m1_a");
            if (memcmp(dst_s, dst_a, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0
                || memcmp(st_s, st_a, sizeof(st_s)) != 0) {
                fprintf(stderr, "FAIL: mode1 scalar vs active mismatch (m=%d bound=%d)\n", m, bound);
                rc = 1;
                goto cleanup;
            }

            ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_obfuscate_mode2_scalar(
                src, dst_s, GOLDLEAF_SECTION_VOXELS, masks[m], opaque, 19, repl_pow2, 4, bound, st_s), "m2p_s");
            ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_obfuscate_mode2(
                src, dst_a, GOLDLEAF_SECTION_VOXELS, masks[m], opaque, 19, repl_pow2, 4, bound, st_a), "m2p_a");
            if (memcmp(dst_s, dst_a, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0
                || memcmp(st_s, st_a, sizeof(st_s)) != 0) {
                fprintf(stderr, "FAIL: mode2 pow2 scalar vs active mismatch (m=%d bound=%d)\n", m, bound);
                rc = 1;
                goto cleanup;
            }

            /* In-place Mode 2 with non-pow2 replacement_len */
            memcpy(dst_a, src, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
            ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_obfuscate_mode2_scalar(
                src, dst_s, GOLDLEAF_SECTION_VOXELS, masks[m], opaque, 19, repl_nonpow2, 3, bound, st_s), "m2n_s");
            ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_obfuscate_mode2(
                dst_a, dst_a, GOLDLEAF_SECTION_VOXELS, masks[m], opaque, 19, repl_nonpow2, 3, bound, st_a), "m2n_a");
            if (memcmp(dst_s, dst_a, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0
                || memcmp(st_s, st_a, sizeof(st_s)) != 0) {
                fprintf(stderr, "FAIL: mode2 non-pow2 inplace mismatch (m=%d bound=%d)\n", m, bound);
                rc = 1;
                goto cleanup;
            }
        }
    }

    /* Encode flat bitpack parity across storage_bits == flat_bits in {4, 5, 6, 7, 8} + bounds check */
    const int32_t widths[5] = { 4, 5, 6, 7, 8 };
    const int32_t pals[5] = { 12, 20, 45, 90, 200 };
    for (int w = 0; w < 5; w++) {
        const int32_t bits = widths[w];
        const int32_t pal = pals[w];
        const int32_t epl = 64 / bits;
        const int32_t longs = (GOLDLEAF_SECTION_VOXELS + epl - 1) / epl;
        const int32_t out_bytes = (GOLDLEAF_SECTION_VOXELS * bits + 7) >> 3;
        memset(raw, 0, 512 * sizeof(int64_t));
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const uint64_t ord = (uint64_t)(next_u32(&rng) % (uint32_t)pal);
            const int32_t li = i / epl;
            const uint32_t bi = (uint32_t)((i % epl) * bits);
            raw[li] = (int64_t)((uint64_t)raw[li] | (ord << bi));
        }
        uint64_t ms = 0ULL, ma = 0ULL;
        memset(enc_s, 0xAA, 4096);
        memset(enc_a, 0x55, 4096);
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_encode_flat_bitpack_scalar(
            raw, longs, bits, bits, pal, lut, GOLDLEAF_SECTION_VOXELS, enc_s, 0, out_bytes, &ms), "enc_s");
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_encode_flat_bitpack(
            raw, longs, bits, bits, pal, lut, GOLDLEAF_SECTION_VOXELS, enc_a, 0, out_bytes, &ma), "enc_a");
        ASSERT_EQ_U64_CLEANUP(ms, ma, "enc_octree_parity");
        if (memcmp(enc_s, enc_a, (size_t)out_bytes) != 0) {
            fprintf(stderr, "FAIL: encode flat bitpack mismatch for bits=%d\n", bits);
            rc = 1;
            goto cleanup;
        }
        /* Out-of-bounds ordinal must return GL_ERR_BOUNDS */
        raw[0] = (int64_t)(((uint64_t)raw[0] & ~((1ULL << (uint32_t)bits) - 1ULL)) | (uint64_t)pal);
        ASSERT_EQ_I32_CLEANUP(GL_ERR_BOUNDS, gl_lca_encode_flat_bitpack(
            raw, longs, bits, bits, pal, lut, GOLDLEAF_SECTION_VOXELS, enc_a, 0, out_bytes, &ma), "enc_oob");
    }

cleanup:
    free(src); free(dst_s); free(dst_a); free(opaque); free(hidden);
    free(lut); free(enc_s); free(enc_a); free(raw);
    return rc;
}

static int test_entity_k2_hash_collision_dedup(void) {
    /* Cell (-997, -870) has colliding 3x3 neighbors (+1, 0) and (0, +1) both hashing to bucket 1418. */
    const int32_t cap = 64;
    const size_t in_bytes = (size_t)cap * 32u + (size_t)cap * 24u + 64u;
    uint8_t* in_buf = (uint8_t*)calloc(1, in_bytes);
    uint8_t* out_buf = (uint8_t*)calloc(1, (size_t)cap * 32u);
    if (!in_buf || !out_buf) {
        free(in_buf); free(out_buf);
        return 1;
    }
    typedef struct {
        float pos_x, pos_y, pos_z, half_w, half_y, half_z, speed_sq;
        uint32_t flags;
    } TestEntityIn32;
    typedef struct {
        float push_dx, push_dz;
        int32_t cram_count, np_idx;
        float np_d2;
        uint32_t pad;
        uint64_t beh_mask;
    } TestEntityOut32;
    TestEntityIn32* ent = (TestEntityIn32*)in_buf;
    ent[0].pos_x = -997.0f * 4.0f + 3.9f;
    ent[0].pos_y = 64.0f;
    ent[0].pos_z = -870.0f * 4.0f + 2.0f;
    ent[0].half_w = 0.35f; ent[0].half_y = 0.90f; ent[0].half_z = 0.35f;
    ent[0].flags = GL_ENTITY_FLAG_PUSHABLE | GL_ENTITY_FLAG_SIMPLE_PUSHABLE;

    ent[1] = ent[0];
    ent[1].pos_x = -997.0f * 4.0f + 4.1f;

    const int32_t rc = gl_entity_slab_eval_k1k2k3(
        in_buf, out_buf, cap, 2, 0, 0, GL_ENTITY_MODE_K2 | (24 << 16));
    const TestEntityOut32* out = (const TestEntityOut32*)out_buf;
    int fail = 0;
    if (rc != GL_OK || out[0].cram_count != 1 || out[1].cram_count != 1) {
        fprintf(stderr, "FAIL: K2 hash collision dedup rc=%d cram0=%d cram1=%d\n",
            rc, out[0].cram_count, out[1].cram_count);
        fail = 1;
    }
    free(in_buf);
    free(out_buf);
    return fail;
}

static void set_voxel_nibble(uint8_t* tile, const int32_t lx, const int32_t ly, const int32_t lz, const uint8_t nib) {
    const int32_t v = ((ly & 15) << 8) | ((lz & 15) << 4) | (lx & 15);
    const int32_t bi = v >> 1;
    if ((v & 1) == 0) {
        tile[bi] = (uint8_t)((tile[bi] & 0xF0u) | (nib & 0x0Fu));
    } else {
        tile[bi] = (uint8_t)((tile[bi] & 0x0Fu) | ((nib & 0x0Fu) << 4));
    }
}

static int test_voxel_astar_and_k5_prepass(void) {
    /* 1x1x1 section grid at (0, 0, 0), world blocks [0..15]^3 */
    uint8_t* tile = (uint8_t*)calloc(1, 2048);
    uint8_t* tile_air = (uint8_t*)calloc(1, 2048);
    if (!tile || !tile_air) {
        free(tile); free(tile_air);
        return 1;
    }
    /* Build flat solid floor at y=1, with a 1-block step at x>=6 (y=2), and a wall at x=4, z=2..6 */
    for (int32_t x = 0; x < 16; x++) {
        for (int32_t z = 0; z < 16; z++) {
            set_voxel_nibble(tile, x, 1, z, (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL));
            if (x >= 6) {
                set_voxel_nibble(tile, x, 2, z, (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL));
            }
        }
    }
    for (int32_t z = 2; z <= 6; z++) {
        set_voxel_nibble(tile, 4, 2, z, (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL));
        set_voxel_nibble(tile, 4, 3, z, (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL));
    }

    const uint8_t* ptrs[1] = { tile };
    uint8_t masks[1] = { 0u };
    GlVoxelGridView grid;
    grid.origin_sec_x = 0;
    grid.origin_sec_y = 0;
    grid.origin_sec_z = 0;
    grid.dim_x = 1;
    grid.dim_y = 1;
    grid.dim_z = 1;
    grid.tile_ptrs = ptrs;
    grid.tile_summary_masks = masks;
    grid.live_descs = NULL;

    int32_t out_xyz[512 * 3];
    int32_t out_len = 0;
    /* 1. Path around wall and up 1-block step from (2,2,4) to (10,3,4) */
    int32_t rc = gl_voxel_astar_walk(&grid, 2, 2, 4, 10, 3, 4, 0.6f, 1.8f, 3, 512, 0, out_xyz, 512, &out_len);
    if (rc != GL_ASTAR_OK || out_len < 8 || out_xyz[0] != 2 || out_xyz[1] != 2 || out_xyz[2] != 4
        || out_xyz[(out_len - 1) * 3] != 10 || out_xyz[(out_len - 1) * 3 + 1] != 3 || out_xyz[(out_len - 1) * 3 + 2] != 4) {
        fprintf(stderr, "FAIL: gl_voxel_astar_walk detour+step rc=%d len=%d\n", rc, out_len);
        free(tile); free(tile_air);
        return 1;
    }

    /* 2. Place GL_VOXEL_HAZARD_SPECIAL on path -> must immediately return GL_ASTAR_FALLBACK_SPECIAL */
    set_voxel_nibble(tile, 3, 2, 4, (uint8_t)(GL_VOXEL_HAZARD_SPECIAL | GL_VOXEL_NON_EMPTY_COL));
    rc = gl_voxel_astar_walk(&grid, 2, 2, 4, 5, 2, 4, 0.6f, 1.8f, 3, 512, 0, out_xyz, 512, &out_len);
    if (rc != GL_ASTAR_FALLBACK_SPECIAL) {
        fprintf(stderr, "FAIL: gl_voxel_astar_walk hazard expected FALLBACK_SPECIAL got %d\n", rc);
        free(tile); free(tile_air);
        return 1;
    }

    /* 3. Missing (NULL) section tile -> fail closed to GL_ASTAR_FALLBACK_SPECIAL */
    ptrs[0] = NULL;
    rc = gl_voxel_astar_walk(&grid, 2, 2, 4, 5, 2, 4, 0.6f, 1.8f, 3, 512, 0, out_xyz, 512, &out_len);
    if (rc != GL_ASTAR_FALLBACK_SPECIAL) {
        fprintf(stderr, "FAIL: gl_voxel_astar_walk null tile expected FALLBACK_SPECIAL got %d\n", rc);
        free(tile); free(tile_air);
        return 1;
    }

    /* 4. K5 pre-pass fused into gl_entity_slab_eval_k1k2k3_range + 2-slice range split parity */
    ptrs[0] = tile;
    set_voxel_nibble(tile, 3, 2, 4, 0u); /* clear hazard */
    set_voxel_nibble(tile, 8, 8, 8, (uint8_t)GL_VOXEL_FLUID); /* water at (8,8,8) */

    const int32_t cap = 64;
    const size_t in_bytes = (size_t)cap * 32u + (size_t)GL_ENTITY_SLAB_MAX_PLAYERS * 16u + 128u;
    uint8_t* in_buf = (uint8_t*)calloc(1, in_bytes);
    uint8_t* out_single = (uint8_t*)calloc(1, (size_t)cap * 32u);
    uint8_t* out_split = (uint8_t*)calloc(1, (size_t)cap * 32u);
    int32_t* cell_head = (int32_t*)calloc(GL_ENTITY_SLAB_MAX_CELL_BUCKETS, sizeof(int32_t));
    int32_t* cell_next = (int32_t*)calloc((size_t)cap, sizeof(int32_t));
    if (!in_buf || !out_single || !out_split || !cell_head || !cell_next) {
        free(tile); free(tile_air); free(in_buf); free(out_single); free(out_split); free(cell_head); free(cell_next);
        return 1;
    }
    typedef struct {
        float pos_x, pos_y, pos_z, half_w, half_y, half_z, speed_sq;
        uint32_t flags;
    } TEntIn;
    typedef struct {
        float push_dx, push_dz;
        int32_t cram_count, np_idx;
        float np_d2;
        uint32_t k5_flags;
        uint64_t beh_mask;
    } TEntOut;
    TEntIn* ent = (TEntIn*)in_buf;
    /* Entity 0: open air at (10.5, 10.5, 10.5) -> FLUID_FREE | COLLISION_FREE | SPECIAL_FREE */
    ent[0].pos_x = 10.5f; ent[0].pos_y = 10.5f; ent[0].pos_z = 10.5f;
    ent[0].half_w = 0.25f; ent[0].half_y = 0.25f; ent[0].half_z = 0.25f;
    ent[0].flags = GL_ENTITY_FLAG_PUSHABLE | GL_ENTITY_FLAG_SIMPLE_PUSHABLE | GL_ENTITY_FLAG_DESPAWN_ELIGIBLE;
    /* Entity 1: touching water at (8.5, 8.5, 8.5) -> NOT FLUID_FREE */
    ent[1].pos_x = 8.5f; ent[1].pos_y = 8.5f; ent[1].pos_z = 8.5f;
    ent[1].half_w = 0.25f; ent[1].half_y = 0.25f; ent[1].half_z = 0.25f;
    ent[1].flags = GL_ENTITY_FLAG_PUSHABLE | GL_ENTITY_FLAG_SIMPLE_PUSHABLE | GL_ENTITY_FLAG_DESPAWN_ELIGIBLE;
    /* Entity 2: standing on solid floor at (2.5, 2.5, 2.5) with half_y=0.9 -> touches y=1 solid -> NOT COLLISION_FREE, YES FLUID_FREE */
    ent[2].pos_x = 2.5f; ent[2].pos_y = 2.5f; ent[2].pos_z = 2.5f;
    ent[2].half_w = 0.25f; ent[2].half_y = 0.9f; ent[2].half_z = 0.25f;
    ent[2].flags = GL_ENTITY_FLAG_PUSHABLE | GL_ENTITY_FLAG_SIMPLE_PUSHABLE | GL_ENTITY_FLAG_DESPAWN_ELIGIBLE;

    const int32_t mode = GL_ENTITY_MODE_K2 | GL_ENTITY_MODE_K3 | GL_ENTITY_MODE_K3_FILTER_MOBS | GL_ENTITY_MODE_K5_VOXEL | (8 << 16);
    int32_t bmask = 0;
    int fail = 0;
    if (gl_entity_slab_eval_k1k2k3_range(in_buf, out_single, cap, 3, 0, 3, 0, 0, mode, NULL, NULL, 0u, &grid) != GL_OK) {
        fail = 1;
    }
    if (gl_entity_slab_build_cells(in_buf, cap, 3, mode, cell_head, cell_next, &bmask) != GL_OK
        || gl_entity_slab_eval_k1k2k3_range(in_buf, out_split, cap, 3, 0, 1, 0, 0, mode, cell_head, cell_next, (uint32_t)bmask, &grid) != GL_OK
        || gl_entity_slab_eval_k1k2k3_range(in_buf, out_split, cap, 3, 1, 3, 0, 0, mode, cell_head, cell_next, (uint32_t)bmask, &grid) != GL_OK) {
        fail = 1;
    }
    if (memcmp(out_single, out_split, 3u * sizeof(TEntOut)) != 0) {
        fprintf(stderr, "FAIL: range split output mismatch\n");
        fail = 1;
    }
    const TEntOut* o = (const TEntOut*)out_single;
    if (o[0].k5_flags != (GL_K5_OUT_FLUID_FREE | GL_K5_OUT_COLLISION_FREE | GL_K5_OUT_SPECIAL_FREE)
        || (o[1].k5_flags & GL_K5_OUT_FLUID_FREE) != 0u
        || (o[2].k5_flags & GL_K5_OUT_COLLISION_FREE) != 0u
        || (o[2].k5_flags & GL_K5_OUT_FLUID_FREE) == 0u) {
        fprintf(stderr, "FAIL: K5 flags unexpected f0=%u f1=%u f2=%u\n", o[0].k5_flags, o[1].k5_flags, o[2].k5_flags);
        fail = 1;
    }

    free(tile); free(tile_air); free(in_buf); free(out_single); free(out_split); free(cell_head); free(cell_next);
    return fail;
}

static int test_lca_pack_ordinals_flat_bitpack(void) {
    int32_t ordinals[GOLDLEAF_SECTION_VOXELS];
    int32_t unpacked[GOLDLEAF_SECTION_VOXELS];
    int32_t yzx_to_octant[GOLDLEAF_SECTION_VOXELS];
    uint8_t out_buf[6144 + 16];
    for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        yzx_to_octant[i] = (i >> 6) & 63;
    }

    const int32_t test_bits[5] = { 1, 2, 4, 8, 12 };
    const int32_t test_pals[5] = { 2, 4, 13, 197, 1024 };
    for (int t = 0; t < 5; t++) {
        const int32_t bits = test_bits[t];
        const int32_t pal = test_pals[t];
        const int32_t req = (GOLDLEAF_SECTION_VOXELS * bits + 7) >> 3;
        uint64_t expected_mask = 0ULL;
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            ordinals[i] = (i * 37 + t * 13) % pal;
            if (ordinals[i] != 0) {
                expected_mask |= (1ULL << (uint32_t)yzx_to_octant[i]);
            }
        }
        uint64_t out_mask = 0ULL;
        const int32_t rc = gl_lca_pack_ordinals_flat_bitpack(
            ordinals, GOLDLEAF_SECTION_VOXELS, bits, pal,
            yzx_to_octant, GOLDLEAF_SECTION_VOXELS,
            out_buf, 8, (int32_t)sizeof(out_buf), &out_mask
        );
        if (rc != GL_OK || out_mask != expected_mask) {
            fprintf(stderr, "FAIL: pack_ordinals bits=%d rc=%d mask=0x%llx exp=0x%llx\n",
                    bits, rc, (unsigned long long)out_mask, (unsigned long long)expected_mask);
            return 1;
        }
        if (bits == 1 || bits == 2 || bits == 4 || bits == 8) {
            if (gl_lca_unpack_flat_ordinals(out_buf + 8, req, bits, pal, unpacked, GOLDLEAF_SECTION_VOXELS) != GL_OK
                || memcmp(ordinals, unpacked, sizeof(ordinals)) != 0) {
                fprintf(stderr, "FAIL: pack_ordinals roundtrip mismatch bits=%d\n", bits);
                return 1;
            }
        } else {
            const uint32_t mask = (1u << (uint32_t)bits) - 1u;
            for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
                const int32_t bp = i * bits;
                const int32_t bi = bp >> 3;
                const uint32_t bo = (uint32_t)(bp & 7);
                uint32_t w = (uint32_t)out_buf[8 + bi];
                if (bi + 1 < req) w |= ((uint32_t)out_buf[8 + bi + 1]) << 8u;
                if (bi + 2 < req) w |= ((uint32_t)out_buf[8 + bi + 2]) << 16u;
                const int32_t got = (int32_t)((w >> bo) & mask);
                if (got != ordinals[i]) {
                    fprintf(stderr, "FAIL: pack_ordinals 12-bit mismatch at %d got=%d exp=%d\n", i, got, ordinals[i]);
                    return 1;
                }
            }
        }
    }
    /* Bounds rejection check */
    ordinals[17] = 16;
    if (gl_lca_pack_ordinals_flat_bitpack(ordinals, GOLDLEAF_SECTION_VOXELS, 4, 16, NULL, 0, out_buf, 0, 2048, NULL) != GL_ERR_BOUNDS) {
        fprintf(stderr, "FAIL: pack_ordinals bounds check failed\n");
        return 1;
    }
    return 0;
}

static inline uint64_t pack_dirty64_test(const uint32_t pos12, const uint8_t flags4, const uint32_t state_id) {
    return ((uint64_t)(pos12 + 1u) << GL_DIRTY64_POS_SHIFT)
        | ((uint64_t)(flags4 & 0x0Fu) << GL_DIRTY64_FLAGS_SHIFT)
        | (uint64_t)state_id;
}

static int test_live_flat_bitpack_voxel_parity(void) {
    /* Compare GL_TILE_MODE_LIVE_FLAT_BITPACK (+ dirty overrides) & GL_TILE_MODE_UNIFORM
     * against GL_TILE_MODE_NIBBLE_2KIB for both gl_voxel_astar_walk and K5 across 1/2/4/8 bits. */
    typedef struct {
        float pos_x, pos_y, pos_z, half_w, half_y, half_z, speed_sq;
        uint32_t flags;
    } TEntIn;
    typedef struct {
        float push_dx, push_dz;
        int32_t cram_count, np_idx;
        float np_d2;
        uint32_t k5_flags;
        uint64_t beh_mask;
    } TEntOut;

    uint8_t* ref_tile = (uint8_t*)calloc(2048, 1);
    uint8_t* air_tile = (uint8_t*)calloc(2048, 1);
    int32_t ordinals[GOLDLEAF_SECTION_VOXELS];
    uint8_t packed[4096];
    uint8_t pal_flags[256];
    memset(pal_flags, 0, sizeof(pal_flags));
    pal_flags[0] = 0u; /* air */
    pal_flags[1] = (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL); /* stone */
    pal_flags[2] = (uint8_t)GL_VOXEL_FLUID; /* water */
    pal_flags[3] = (uint8_t)(GL_VOXEL_HAZARD_SPECIAL | GL_VOXEL_NON_EMPTY_COL); /* fence */

    memset(ordinals, 0, sizeof(ordinals));
    for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) {
            ordinals[(1 << 8) | (z << 4) | x] = 1;
            set_voxel_nibble(ref_tile, x, 1, z, pal_flags[1]);
        }
    }
    for (int z = 2; z <= 7; z++) {
        for (int y = 2; y <= 3; y++) {
            ordinals[(y << 8) | (z << 4) | 6] = 1;
            set_voxel_nibble(ref_tile, 6, y, z, pal_flags[1]);
        }
    }
    for (int z = 3; z <= 5; z++) {
        for (int x = 9; x <= 12; x++) {
            ordinals[(2 << 8) | (z << 4) | x] = 1;
            set_voxel_nibble(ref_tile, x, 2, z, pal_flags[1]);
        }
    }
    ordinals[(2 << 8) | (12 << 4) | 12] = 2;
    set_voxel_nibble(ref_tile, 12, 2, 12, pal_flags[2]);

    /* Dirty override at (6, 2, 8) extending the wall by 1 block (only in dirty_entries + ref_tile),
     * exercising a >19-bit runtime_state_id (0x00123456) to verify full int32 state IDs (ZCR-02). */
    const uint32_t dirty_pos = (uint32_t)((2 << 8) | (8 << 4) | 6);
    const uint64_t dirty_entries[1] = { pack_dirty64_test(dirty_pos, pal_flags[1], 0x00123456u) };
    set_voxel_nibble(ref_tile, 6, 2, 8, pal_flags[1]);

    const uint8_t* ref_ptrs[2] = { ref_tile, air_tile };
    uint8_t ref_masks[2] = { GL_TILE_SUMMARY_HAS_FLUID, GL_TILE_SUMMARY_ALL_AIR };
    GlVoxelGridView ref_grid = { 0, 0, 0, 1, 2, 1, ref_ptrs, ref_masks, NULL };
    int32_t ref_xyz[512 * 3];
    int32_t ref_len = 0;
    const int32_t ref_rc = gl_voxel_astar_walk(&ref_grid, 2, 2, 4, 10, 3, 4, 0.6f, 1.8f, 3, 512, 0, ref_xyz, 512, &ref_len);
    if (ref_rc != GL_ASTAR_OK || ref_len < 8) {
        fprintf(stderr, "FAIL: live_flat ref A* rc=%d len=%d\n", ref_rc, ref_len);
        free(ref_tile); free(air_tile);
        return 1;
    }

    const int32_t test_bits[3] = { 2, 4, 8 };
    for (int t = 0; t < 3; t++) {
        const int32_t bits = test_bits[t];
        const int32_t pal_len = bits == 2 ? 4 : (bits == 4 ? 16 : 64);
        if (gl_lca_pack_ordinals_flat_bitpack(ordinals, GOLDLEAF_SECTION_VOXELS, bits, pal_len, NULL, 0, packed, 0, (int32_t)sizeof(packed), NULL) != GL_OK) {
            fprintf(stderr, "FAIL: live_flat pack bits=%d\n", bits);
            free(ref_tile); free(air_tile);
            return 1;
        }
        GlLiveSectionDesc descs[2];
        memset(descs, 0, sizeof(descs));
        descs[0].payload_ptr = packed;
        descs[0].palette_flags = pal_flags;
        descs[0].dirty_entries = dirty_entries;
        descs[0].dirty_slot_cap = 1u;
        descs[0].dirty_is_linear = 1u;
        descs[0].pal_len = (uint16_t)pal_len;
        descs[0].flat_bits = (uint8_t)bits;
        descs[0].mode = GL_TILE_MODE_LIVE_FLAT_BITPACK;
        descs[0].summary_mask = GL_TILE_SUMMARY_HAS_FLUID;

        descs[1].mode = GL_TILE_MODE_UNIFORM;
        descs[1].summary_mask = 0u; /* all air */

        GlVoxelGridView live_grid = { 0, 0, 0, 1, 2, 1, NULL, NULL, descs };
        int32_t live_xyz[512 * 3];
        int32_t live_len = 0;
        const int32_t live_rc = gl_voxel_astar_walk(&live_grid, 2, 2, 4, 10, 3, 4, 0.6f, 1.8f, 3, 512, 0, live_xyz, 512, &live_len);
        if (live_rc != ref_rc || live_len != ref_len || memcmp(live_xyz, ref_xyz, (size_t)ref_len * 3u * sizeof(int32_t)) != 0) {
            fprintf(stderr, "FAIL: live_flat A* parity mismatch bits=%d rc=%d/%d len=%d/%d\n", bits, live_rc, ref_rc, live_len, ref_len);
            free(ref_tile); free(air_tile);
            return 1;
        }

        const int32_t cap = 64;
        const int32_t n = 3;
        uint8_t* in_buf = (uint8_t*)calloc(4096, 1);
        uint8_t* out_ref = (uint8_t*)calloc(4096, 1);
        uint8_t* out_live = (uint8_t*)calloc(4096, 1);
        TEntIn* ents = (TEntIn*)in_buf;
        ents[0].pos_x = 3.5f; ents[0].pos_y = 6.5f; ents[0].pos_z = 3.5f;
        ents[0].half_w = 0.3f; ents[0].half_y = 0.5f; ents[0].half_z = 0.3f;
        ents[1].pos_x = 12.5f; ents[1].pos_y = 2.5f; ents[1].pos_z = 12.5f;
        ents[1].half_w = 0.3f; ents[1].half_y = 0.4f; ents[1].half_z = 0.3f;
        ents[2].pos_x = 4.5f; ents[2].pos_y = 20.5f; ents[2].pos_z = 4.5f;
        ents[2].half_w = 0.3f; ents[2].half_y = 0.5f; ents[2].half_z = 0.3f;

        const int32_t mode = GL_ENTITY_MODE_K5_VOXEL;
        if (gl_entity_slab_eval_k1k2k3_range(in_buf, out_ref, cap, n, 0, n, 0, 0, mode, NULL, NULL, 0u, &ref_grid) != GL_OK
            || gl_entity_slab_eval_k1k2k3_range(in_buf, out_live, cap, n, 0, n, 0, 0, mode, NULL, NULL, 0u, &live_grid) != GL_OK
            || memcmp(out_ref, out_live, (size_t)n * sizeof(TEntOut)) != 0) {
            fprintf(stderr, "FAIL: live_flat K5 parity mismatch bits=%d\n", bits);
            free(in_buf); free(out_ref); free(out_live); free(ref_tile); free(air_tile);
            return 1;
        }
        free(in_buf); free(out_ref); free(out_live);
    }

    /* Also verify 1-bit live FLAT_BITPACK (air + stone floor only) */
    memset(ordinals, 0, sizeof(ordinals));
    memset(ref_tile, 0, 2048);
    for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) {
            ordinals[(1 << 8) | (z << 4) | x] = 1;
            set_voxel_nibble(ref_tile, x, 1, z, pal_flags[1]);
        }
    }
    if (gl_lca_pack_ordinals_flat_bitpack(ordinals, GOLDLEAF_SECTION_VOXELS, 1, 2, NULL, 0, packed, 0, (int32_t)sizeof(packed), NULL) != GL_OK) {
        free(ref_tile); free(air_tile);
        return 1;
    }
    GlLiveSectionDesc d1[2];
    memset(d1, 0, sizeof(d1));
    d1[0].payload_ptr = packed;
    d1[0].palette_flags = pal_flags;
    d1[0].pal_len = 2u;
    d1[0].flat_bits = 1u;
    d1[0].mode = GL_TILE_MODE_LIVE_FLAT_BITPACK;
    d1[1].mode = GL_TILE_MODE_UNIFORM;
    d1[1].summary_mask = 0u;
    GlVoxelGridView g1_live = { 0, 0, 0, 1, 2, 1, NULL, NULL, d1 };
    int32_t xyz1[512 * 3], len1 = 0, xyz1_ref[512 * 3], len1_ref = 0;
    ref_masks[0] = 0u;
    if (gl_voxel_astar_walk(&ref_grid, 2, 2, 4, 10, 2, 4, 0.6f, 1.8f, 3, 512, 0, xyz1_ref, 512, &len1_ref) != GL_ASTAR_OK
        || gl_voxel_astar_walk(&g1_live, 2, 2, 4, 10, 2, 4, 0.6f, 1.8f, 3, 512, 0, xyz1, 512, &len1) != GL_ASTAR_OK
        || len1 != len1_ref
        || memcmp(xyz1, xyz1_ref, (size_t)len1 * 3u * sizeof(int32_t)) != 0) {
        fprintf(stderr, "FAIL: 1-bit live_flat parity mismatch len=%d/%d\n", len1, len1_ref);
        free(ref_tile); free(air_tile);
        return 1;
    }

    free(ref_tile); free(air_tile);
    return 0;
}

static int64_t test_pack_sec_key(const int32_t sx, const int32_t sy, const int32_t sz) {
    const uint64_t ux = ((uint64_t)(uint32_t)sx) & 0x3FFFFFULL;
    const uint64_t uz = ((uint64_t)(uint32_t)sz) & 0x3FFFFFULL;
    const uint64_t uy = ((uint64_t)(uint32_t)sy) & 0xFFFFFULL;
    int64_t k = (int64_t)((ux << 42u) | (uz << 20u) | uy);
    if (k == GL_SPARSE_KEY_EMPTY) k ^= 1LL;
    return k;
}

static void test_sparse_insert(
    int64_t* keys,
    GlLiveSectionDesc* descs,
    const uint32_t mask,
    const int32_t sx, const int32_t sy, const int32_t sz,
    const GlLiveSectionDesc desc
) {
    const int64_t key = test_pack_sec_key(sx, sy, sz);
    uint32_t slot = (uint32_t)(((uint64_t)key * 11400714819323198485ULL) >> 32u) & mask;
    while (keys[slot] != GL_SPARSE_KEY_EMPTY && keys[slot] != key) {
        slot = (slot + 1u) & mask;
    }
    keys[slot] = key;
    descs[slot] = desc;
}

static int test_sparse_voxel_grid_and_parallel_mob_step(void) {
    /* 1. Build a 4-bit LIVE_FLAT_BITPACK section + dirty water override at extreme negative coords (-1800000, 4, -1800000) */
    const int32_t base_sx = -1800000;
    const int32_t base_sy = 4;
    const int32_t base_sz = -1800000;
    const int32_t wx0 = base_sx * 16;
    const int32_t wy0 = base_sy * 16;
    const int32_t wz0 = base_sz * 16;

    int32_t ordinals[GOLDLEAF_SECTION_VOXELS];
    memset(ordinals, 0, sizeof(ordinals));
    uint8_t pal_flags[256];
    memset(pal_flags, 0, sizeof(pal_flags));
    pal_flags[0] = 0u; /* air */
    pal_flags[1] = GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL; /* stone */
    pal_flags[2] = GL_VOXEL_NON_EMPTY_COL; /* stair/fence non-full-cube */
    pal_flags[3] = GL_VOXEL_HAZARD_SPECIAL; /* fire/portal */

    uint8_t* nibble_tile = (uint8_t*)calloc(2048, 1);
    for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) {
            /* solid floor at local y = 0 */
            ordinals[(0 << 8) | (z << 4) | x] = 1;
            set_voxel_nibble(nibble_tile, x, 0, z, pal_flags[1]);
        }
    }
    /* Solid LOS wall at local x = 6, y = 1..3, z = 0..15 */
    for (int y = 1; y <= 3; y++) {
        for (int z = 0; z < 16; z++) {
            ordinals[(y << 8) | (z << 4) | 6] = 1;
            set_voxel_nibble(nibble_tile, 6, y, z, pal_flags[1]);
        }
    }
    /* Non-full-cube stair at (10, 1, 2) */
    ordinals[(1 << 8) | (2 << 4) | 10] = 2;
    set_voxel_nibble(nibble_tile, 10, 1, 2, pal_flags[2]);
    /* Hazard at (12, 1, 2) */
    ordinals[(1 << 8) | (2 << 4) | 12] = 3;
    set_voxel_nibble(nibble_tile, 12, 1, 2, pal_flags[3]);
    /* Dirty water override at (14, 1, 2) */
    const uint64_t dirty_water[1] = { pack_dirty64_test((uint32_t)((1 << 8) | (2 << 4) | 14), GL_VOXEL_FLUID, 0x00200001u) };
    set_voxel_nibble(nibble_tile, 14, 1, 2, GL_VOXEL_FLUID);

    uint8_t packed_flat[2048];
    if (gl_lca_pack_ordinals_flat_bitpack(ordinals, GOLDLEAF_SECTION_VOXELS, 4, 4, NULL, 0, packed_flat, 0, (int32_t)sizeof(packed_flat), NULL) != GL_OK) {
        fprintf(stderr, "FAIL: sparse_mob pack 4-bit failed\n");
        free(nibble_tile);
        return 1;
    }

    const uint32_t table_size = 64u;
    const uint32_t mask = table_size - 1u;
    int64_t keys_live[64];
    int64_t keys_nib[64];
    GlLiveSectionDesc descs_live[64];
    GlLiveSectionDesc descs_nib[64];
    for (uint32_t k = 0; k < table_size; k++) {
        keys_live[k] = GL_SPARSE_KEY_EMPTY;
        keys_nib[k] = GL_SPARSE_KEY_EMPTY;
    }
    memset(descs_live, 0, sizeof(descs_live));
    memset(descs_nib, 0, sizeof(descs_nib));

    GlLiveSectionDesc d_live;
    memset(&d_live, 0, sizeof(d_live));
    d_live.payload_ptr = packed_flat;
    d_live.palette_flags = pal_flags;
    d_live.dirty_entries = dirty_water;
    d_live.dirty_slot_cap = 1u;
    d_live.dirty_is_linear = 1u;
    d_live.pal_len = 4u;
    d_live.flat_bits = 4u;
    d_live.mode = GL_TILE_MODE_LIVE_FLAT_BITPACK;

    GlLiveSectionDesc d_nib;
    memset(&d_nib, 0, sizeof(d_nib));
    d_nib.payload_ptr = nibble_tile;
    d_nib.mode = GL_TILE_MODE_NIBBLE_2KIB;

    GlLiveSectionDesc d_solid_below;
    memset(&d_solid_below, 0, sizeof(d_solid_below));
    d_solid_below.mode = GL_TILE_MODE_UNIFORM;
    d_solid_below.summary_mask = GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL;

    GlLiveSectionDesc d_air_above;
    memset(&d_air_above, 0, sizeof(d_air_above));
    d_air_above.mode = GL_TILE_MODE_UNIFORM;
    d_air_above.summary_mask = 0u;

    test_sparse_insert(keys_live, descs_live, mask, base_sx, base_sy, base_sz, d_live);
    test_sparse_insert(keys_live, descs_live, mask, base_sx, base_sy - 1, base_sz, d_solid_below);
    test_sparse_insert(keys_live, descs_live, mask, base_sx, base_sy + 1, base_sz, d_air_above);

    test_sparse_insert(keys_nib, descs_nib, mask, base_sx, base_sy, base_sz, d_nib);
    test_sparse_insert(keys_nib, descs_nib, mask, base_sx, base_sy - 1, base_sz, d_solid_below);
    test_sparse_insert(keys_nib, descs_nib, mask, base_sx, base_sy + 1, base_sz, d_air_above);

    GlSparseVoxelGrid grid_live = { keys_live, descs_live, mask, 0u };
    GlSparseVoxelGrid grid_nib = { keys_nib, descs_nib, mask, 0u };

    /* 7 test mobs covering all code paths:
     * 0: Ground zombie at (2.5, wy0+1.0, 2.5) walking toward goal (4.5, wy0+1.0, 2.5), player behind solid wall at x=8.5 -> COMMIT_OK
     * 1: Hostile zombie at (8.5, wy0+1.0, 4.5) with clear LOS to player at (8.5, wy0+1.0, 10.5) -> ACQUIRED_TARGET | DEFER_TO_SERIAL
     * 2: Mob on non-full-cube stair at (10.5, wy0+1.0, 2.5) -> DEFER_TO_SERIAL
     * 3: Mob on hazard at (12.5, wy0+1.0, 2.5) -> DEFER_TO_SERIAL
     * 4: Mob on dirty water override at (14.5, wy0+1.0, 2.5) -> DEFER_TO_SERIAL
     * 5: Sun-sensitive zombie during daytime -> DEFER_TO_SERIAL
     * 6: Mob in unmapped section (+50000, 65, +50000) -> DEFER_TO_SERIAL
     */
    GlParallelMobIn96 mobs[7];
    memset(mobs, 0, sizeof(mobs));
    for (int i = 0; i < 7; i++) {
        mobs[i].width = 0.6f;
        mobs[i].height = 1.95f;
        mobs[i].move_speed = 0.23f;
        mobs[i].follow_range = 16.0f;
        mobs[i].entity_id = 100 + i;
        mobs[i].rng_seed = 0x12345678u + (uint32_t)i;
        mobs[i].flags = GL_MOB_FLAG_ON_GROUND;
    }
    mobs[0].x = (double)wx0 + 2.5; mobs[0].y = (double)wy0 + 1.0; mobs[0].z = (double)wz0 + 2.5;
    mobs[0].flags |= GL_MOB_FLAG_HOSTILE | GL_MOB_FLAG_HAS_GOAL_POS;
    mobs[0].goal_x = (float)((double)wx0 + 4.5); mobs[0].goal_y = (float)(wy0 + 1); mobs[0].goal_z = (float)((double)wz0 + 2.5);
    mobs[0].wander_cooldown = 40;

    mobs[1].x = (double)wx0 + 8.5; mobs[1].y = (double)wy0 + 1.0; mobs[1].z = (double)wz0 + 4.5;
    mobs[1].flags |= GL_MOB_FLAG_HOSTILE;

    mobs[2].x = (double)wx0 + 10.5; mobs[2].y = (double)wy0 + 1.0; mobs[2].z = (double)wz0 + 2.5;
    mobs[3].x = (double)wx0 + 12.5; mobs[3].y = (double)wy0 + 1.0; mobs[3].z = (double)wz0 + 2.5;
    mobs[4].x = (double)wx0 + 14.5; mobs[4].y = (double)wy0 + 1.0; mobs[4].z = (double)wz0 + 2.5;
    mobs[5].x = (double)wx0 + 2.5;  mobs[5].y = (double)wy0 + 1.0; mobs[5].z = (double)wz0 + 8.5;
    mobs[5].flags |= GL_MOB_FLAG_SUN_SENSITIVE;
    mobs[6].x = 50000.5; mobs[6].y = 65.0; mobs[6].z = 50000.5;

    GlParallelPlayer32 players[1];
    memset(players, 0, sizeof(players));
    players[0].x = (double)wx0 + 8.5;
    players[0].y = (double)wy0 + 1.0;
    players[0].z = (double)wz0 + 10.5;
    players[0].flags = GL_PLAYER_FLAG_TARGETABLE;

    GlParallelMobOut80 out_live[7];
    GlParallelMobOut80 out_nib[7];
    if (gl_parallel_mob_step_range(mobs, out_live, 0, 7, players, 1, &grid_live, -64, 320, 0) != GL_OK
        || gl_parallel_mob_step_range(mobs, out_nib, 0, 7, players, 1, &grid_nib, -64, 320, 0) != GL_OK) {
        fprintf(stderr, "FAIL: gl_parallel_mob_step_range returned error\n");
        free(nibble_tile);
        return 1;
    }
    if (memcmp(out_live, out_nib, sizeof(out_live)) != 0) {
        fprintf(stderr, "FAIL: LIVE_FLAT_BITPACK vs NIBBLE_2KIB parallel mob output mismatch\n");
        free(nibble_tile);
        return 1;
    }

    /* Check mob 0: solid wall blocks LOS to player at x=8.5, so mob 0 commits movement cleanly */
    if ((out_live[0].out_status_flags & GL_MOB_OUT_COMMIT_OK) == 0u
        || (out_live[0].out_status_flags & GL_MOB_OUT_ON_GROUND) == 0u
        || out_live[0].out_x <= mobs[0].x) {
        fprintf(stderr, "FAIL: mob 0 expected COMMIT_OK + forward X motion (flags=0x%x, dx=%f)\n",
            out_live[0].out_status_flags, out_live[0].out_x - mobs[0].x);
        free(nibble_tile);
        return 1;
    }
    /* Check mob 1: clear LOS to player 0 -> ACQUIRED_TARGET | DEFER_TO_SERIAL */
    if ((out_live[1].out_status_flags & (GL_MOB_OUT_ACQUIRED_TARGET | GL_MOB_OUT_DEFER_TO_SERIAL))
            != (GL_MOB_OUT_ACQUIRED_TARGET | GL_MOB_OUT_DEFER_TO_SERIAL)
        || out_live[1].out_target_player_idx != 0) {
        fprintf(stderr, "FAIL: mob 1 expected ACQUIRED_TARGET|DEFER (flags=0x%x, idx=%d)\n",
            out_live[1].out_status_flags, out_live[1].out_target_player_idx);
        free(nibble_tile);
        return 1;
    }
    /* Check mobs 2,3,4,6 -> DEFER_TO_SERIAL */
    const int defer_idxs[4] = { 2, 3, 4, 6 };
    for (int k = 0; k < 4; k++) {
        const int idx = defer_idxs[k];
        if ((out_live[idx].out_status_flags & GL_MOB_OUT_DEFER_TO_SERIAL) == 0u) {
            fprintf(stderr, "FAIL: mob %d expected DEFER_TO_SERIAL (flags=0x%x)\n", idx, out_live[idx].out_status_flags);
            free(nibble_tile);
            return 1;
        }
    }
    /* Check mob 5 at night (daytime_sun_flag=0) commits, while daytime (daytime_sun_flag=1) defers */
    if ((out_live[5].out_status_flags & GL_MOB_OUT_COMMIT_OK) == 0u) {
        fprintf(stderr, "FAIL: sun-sensitive mob 5 at night should COMMIT_OK\n");
        free(nibble_tile);
        return 1;
    }
    GlParallelMobOut80 out_day[1];
    if (gl_parallel_mob_step_range(&mobs[5], out_day, 0, 1, players, 1, &grid_live, -64, 320, 1) != GL_OK
        || (out_day[0].out_status_flags & GL_MOB_OUT_DEFER_TO_SERIAL) == 0u) {
        fprintf(stderr, "FAIL: sun-sensitive mob 5 during daytime should DEFER_TO_SERIAL\n");
        free(nibble_tile);
        return 1;
    }

    free(nibble_tile);
    return 0;
}

static int test_live_delta_roaring_voxel_parity(void) {
    /* Build a payload containing all 4 DELTA_ROARING container tags:
     * ord 1 (SOLID_FULL|NON_EMPTY_COL): TAG_SINGLETON sub_tag=1 run [0..255] (y=0 floor in YZX!)
     * ord 2 (FLUID): TAG_SINGLETON sub_tag=3 dual run [260..262] and [270..271]
     * ord 3 (HAZARD_SPECIAL): TAG_DELTA_ARRAY with 3 points: 300, 305, 600 (gap > 240 -> 2-byte)
     * ord 4 (NON_EMPTY_COL): TAG_DELTA_RUN sub_mode=0 with 2 runs: [700..704] and [720..740] (len >= 16 -> varint)
     * ord 5 (SOLID_FULL|NON_EMPTY_COL): TAG_BITMAP sparse word-mask (word 16 bit 3 -> idx 1027; word 32 bit 7 -> idx 2055)
     * ord 6 (SOLID_FULL|NON_EMPTY_COL): TAG_SINGLETON sub_tag=0 at 1500 (same flags as ord 1, different from majority 0)
     */
    uint8_t payload[256];
    memset(payload, 0, sizeof(payload));
    int32_t p = 0;

    int16_t offsets[6];

    /* ord 1: TAG_SINGLETON sub_tag=1, idx12=0, run_len=256 -> byte = 254 */
    offsets[0] = (int16_t)p;
    payload[p++] = (uint8_t)(0x10u);
    payload[p++] = 0x00u;
    payload[p++] = 254u;

    /* ord 2: TAG_SINGLETON sub_tag=3, idx12=260 (0x104), run_len0=3 (2<<4), run_len1=2 (1), adj_gap=270-263-1=6 */
    offsets[1] = (int16_t)p;
    payload[p++] = (uint8_t)(0x30u | ((260 >> 8) & 0x0F));
    payload[p++] = (uint8_t)(260 & 0xFF);
    payload[p++] = (uint8_t)((2u << 4) | 1u);
    payload[p++] = 6u;

    /* ord 3: TAG_DELTA_ARRAY count=3: 300 (>240 -> 2B: 0xF1, 0x2C), gap=(305-301-1)=3, gap=(600-306-1)=293 (2B: 0xF1, 0x25) */
    offsets[2] = (int16_t)p;
    payload[p++] = (uint8_t)(0x80u);
    payload[p++] = 3u;
    payload[p++] = (uint8_t)(0xF0u | ((300 >> 8) & 0x0F));
    payload[p++] = (uint8_t)(300 & 0xFF);
    payload[p++] = 3u;
    payload[p++] = (uint8_t)(0xF0u | ((293 >> 8) & 0x0F));
    payload[p++] = (uint8_t)(293 & 0xFF);

    /* ord 4: TAG_DELTA_RUN sub_mode=0 (l_bits=4, g_max=15, l_max=15), run_count=2
     * run 0: start=700 (adj_gap=700 -> g_max=15 + overflow 685 = 0xF2, 0xAD), len=5 (len_m1=4)
     * run 1: start=720 (adj_gap=720-705-1=14), len=21 (len_m1=20 -> l_max=15 + extra=5)
     */
    offsets[3] = (int16_t)p;
    payload[p++] = 0x40u;
    payload[p++] = 2u;
    payload[p++] = (uint8_t)((15u << 4) | 4u);
    payload[p++] = (uint8_t)(0xF0u | ((685 >> 8) & 0x0F));
    payload[p++] = (uint8_t)(685 & 0xFF);
    payload[p++] = (uint8_t)((14u << 4) | 15u);
    payload[p++] = 5u;

    /* ord 5: TAG_BITMAP sparse word-masked: word_mask64 = (1ULL<<16) | (1ULL<<32) */
    offsets[4] = (int16_t)p;
    payload[p++] = 0xC0u;
    payload[p++] = 0x00u;
    const uint64_t wmask = (1ULL << 16u) | (1ULL << 32u);
    for (int b = 7; b >= 0; b--) {
        payload[p++] = (uint8_t)((wmask >> (uint32_t)(b * 8)) & 0xFFu);
    }
    const uint64_t w16 = 1ULL << 3u;
    for (int b = 7; b >= 0; b--) {
        payload[p++] = (uint8_t)((w16 >> (uint32_t)(b * 8)) & 0xFFu);
    }
    const uint64_t w32 = 1ULL << 7u;
    for (int b = 7; b >= 0; b--) {
        payload[p++] = (uint8_t)((w32 >> (uint32_t)(b * 8)) & 0xFFu);
    }

    /* ord 6: TAG_SINGLETON sub_tag=0 at 1500 */
    offsets[5] = (int16_t)p;
    payload[p++] = (uint8_t)((1500 >> 8) & 0x0F);
    payload[p++] = (uint8_t)(1500 & 0xFF);

    const int32_t payload_len = p;

    /* Prepare aux buffer: GlDeltaRoaringAuxHeader (272 B) + 6 * 4 B diff_entries */
    uint8_t aux_buf[sizeof(GlDeltaRoaringAuxHeader) + 6 * sizeof(uint32_t)];
    memset(aux_buf, 0, sizeof(aux_buf));
    GlDeltaRoaringAuxHeader* aux = (GlDeltaRoaringAuxHeader*)(void*)aux_buf;
    aux->palette_flags[0] = 0u; /* air majority */
    aux->palette_flags[1] = (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL);
    aux->palette_flags[2] = (uint8_t)GL_VOXEL_FLUID;
    aux->palette_flags[3] = (uint8_t)GL_VOXEL_HAZARD_SPECIAL;
    aux->palette_flags[4] = (uint8_t)GL_VOXEL_NON_EMPTY_COL;
    aux->palette_flags[5] = (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL);
    aux->palette_flags[6] = (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL);
    aux->octree_mask64 = ~0ULL;
    aux->payload_len = (uint32_t)payload_len;
    aux->diff_container_count = 6u;
    aux->curve_id = 0u; /* CURVE_YZX */
    aux->active_slab_mask4 = 0x0Fu;

    uint32_t* diff_entries = (uint32_t*)(void*)(aux_buf + sizeof(GlDeltaRoaringAuxHeader));
    for (int i = 0; i < 6; i++) {
        diff_entries[i] = ((uint32_t)offsets[i] & 0x7FFFu)
            | ((uint32_t)(i + 1) << 16u)
            | ((uint32_t)(aux->palette_flags[i + 1] & 0x0Fu) << 24u);
    }

    /* Compare all 4,096 voxels against gl_lca_unpack_delta_roaring across YZX (curve 0) and XZY (curve 3) */
    int32_t curve_to_yzx[GOLDLEAF_SECTION_VOXELS];
    int32_t unpacked[GOLDLEAF_SECTION_VOXELS];
    uint8_t sampled[GOLDLEAF_SECTION_VOXELS];

    for (uint8_t cid = 0u; cid < 4u; cid++) {
        if (cid == 1u || cid == 2u) {
            continue; /* Hilbert curves covered exhaustively by Java differential test too; test YZX & XZY here */
        }
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    const int32_t yzx = (y << 8) | (z << 4) | x;
                    const int32_t cpos = (cid == 0u) ? yzx : ((x << 8) | (z << 4) | y);
                    curve_to_yzx[cpos] = yzx;
                }
            }
        }
        aux->curve_id = cid;
        if (gl_lca_unpack_delta_roaring(payload, payload_len, offsets, 6, (int32_t)cid, ~0ULL,
                curve_to_yzx, GOLDLEAF_SECTION_VOXELS, unpacked, GOLDLEAF_SECTION_VOXELS) != GL_OK) {
            fprintf(stderr, "FAIL: gl_lca_unpack_delta_roaring failed for curve %u\n", cid);
            return 1;
        }
        GlLiveSectionDesc desc;
        memset(&desc, 0, sizeof(desc));
        desc.payload_ptr = payload;
        desc.palette_flags = aux_buf;
        desc.pal_len = 7u;
        desc.flat_bits = cid;
        desc.mode = GL_TILE_MODE_LIVE_DELTA_ROARING;
        desc.summary_mask = (uint8_t)(GL_TILE_SUMMARY_HAS_FLUID | GL_TILE_SUMMARY_HAS_SPECIAL);
        if (gl_sample_live_desc_batch(&desc, sampled) != GL_OK) {
            fprintf(stderr, "FAIL: gl_sample_live_desc_batch failed for curve %u\n", cid);
            return 1;
        }
        for (int v = 0; v < GOLDLEAF_SECTION_VOXELS; v++) {
            const uint8_t expected = (uint8_t)(aux->palette_flags[unpacked[v]] & 0x0Fu);
            if (sampled[v] != expected) {
                fprintf(stderr, "FAIL: curve %u mismatch at v=%d: got=%u expected=%u (ord=%d)\n",
                    cid, v, sampled[v], expected, unpacked[v]);
                return 1;
            }
        }
    }

    /* Verify dirty override precedence across both linear mode and Fibonacci hash mode (ABI v2) */
    aux->curve_id = 0u;
    uint64_t dirty_ov[2];
    dirty_ov[0] = pack_dirty64_test(5u, GL_VOXEL_FLUID, 0x00150005u);
    dirty_ov[1] = pack_dirty64_test(260u, 0u, 0x00150260u);
    GlLiveSectionDesc dirty_desc;
    memset(&dirty_desc, 0, sizeof(dirty_desc));
    dirty_desc.payload_ptr = payload;
    dirty_desc.palette_flags = aux_buf;
    dirty_desc.dirty_entries = dirty_ov;
    dirty_desc.dirty_slot_cap = 2u;
    dirty_desc.dirty_is_linear = 1u;
    dirty_desc.pal_len = 7u;
    dirty_desc.mode = GL_TILE_MODE_LIVE_DELTA_ROARING;
    if (gl_sample_live_desc_batch(&dirty_desc, sampled) != GL_OK) {
        fprintf(stderr, "FAIL: dirty DELTA_ROARING sample failed\n");
        return 1;
    }
    if (sampled[5] != GL_VOXEL_FLUID || sampled[260] != 0u) {
        fprintf(stderr, "FAIL: dirty override precedence broken (%u, %u)\n", sampled[5], sampled[260]);
        return 1;
    }

    /* Verify Fibonacci open-addressed hash table (32 slots, >= 12 entries with collisions) */
    uint64_t hash_ov[32];
    memset(hash_ov, 0, sizeof(hash_ov));
    const uint32_t hash_positions[12] = { 0u, 5u, 17u, 260u, 300u, 511u, 700u, 1027u, 1500u, 2055u, 3000u, 4095u };
    const uint8_t hash_flags[12] = {
        GL_VOXEL_FLUID, GL_VOXEL_HAZARD_SPECIAL, GL_VOXEL_SOLID_FULL, 0u,
        GL_VOXEL_FLUID, GL_VOXEL_NON_EMPTY_COL, GL_VOXEL_HAZARD_SPECIAL, 0u,
        GL_VOXEL_FLUID, GL_VOXEL_SOLID_FULL, GL_VOXEL_HAZARD_SPECIAL, GL_VOXEL_FLUID
    };
    for (int i = 0; i < 12; i++) {
        uint32_t slot = ((hash_positions[i] * 0x9E3779B9u) >> 20u) & 31u;
        while (hash_ov[slot] != 0ULL) {
            slot = (slot + 1u) & 31u;
        }
        hash_ov[slot] = pack_dirty64_test(hash_positions[i], hash_flags[i], 0x00100000u + hash_positions[i]);
    }
    dirty_desc.dirty_entries = hash_ov;
    dirty_desc.dirty_slot_cap = 32u;
    dirty_desc.dirty_is_linear = 0u;
    if (gl_sample_live_desc_batch(&dirty_desc, sampled) != GL_OK) {
        fprintf(stderr, "FAIL: hash dirty DELTA_ROARING sample failed\n");
        return 1;
    }
    for (int i = 0; i < 12; i++) {
        if (sampled[hash_positions[i]] != hash_flags[i]) {
            fprintf(stderr, "FAIL: hash dirty override mismatch at pos=%u got=%u expected=%u\n",
                hash_positions[i], sampled[hash_positions[i]], hash_flags[i]);
            return 1;
        }
    }
    /* Non-power-of-two hash capacity must fail closed with GL_ERR_BOUNDS */
    dirty_desc.dirty_slot_cap = 30u;
    if (gl_sample_live_desc_batch(&dirty_desc, sampled) != GL_ERR_BOUNDS) {
        fprintf(stderr, "FAIL: non-power-of-two hash dirty_slot_cap did not fail closed\n");
        return 1;
    }
    dirty_desc.dirty_entries = dirty_ov;
    dirty_desc.dirty_slot_cap = 2u;
    dirty_desc.dirty_is_linear = 1u;

    /* Verify fail-closed GL_ERR_BOUNDS on truncated payload (S-004, ASan clean) */
    aux->payload_len = 4u;
    if (gl_sample_live_desc_batch(&dirty_desc, sampled) != GL_ERR_BOUNDS) {
        fprintf(stderr, "FAIL: truncated DELTA_ROARING payload did not fail closed with GL_ERR_BOUNDS\n");
        return 1;
    }
    aux->payload_len = (uint32_t)payload_len;

    /* Verify gl_voxel_astar_walk and gl_parallel_mob_step_range match NIBBLE_2KIB on DELTA_ROARING floor */
    dirty_desc.dirty_entries = NULL;
    dirty_desc.dirty_slot_cap = 0u;
    dirty_desc.dirty_is_linear = 0u;
    if (gl_sample_live_desc_batch(&dirty_desc, sampled) != GL_OK) return 1;
    uint8_t nib[2048];
    memset(nib, 0, sizeof(nib));
    for (int v = 0; v < GOLDLEAF_SECTION_VOXELS; v++) {
        if ((v & 1) == 0) nib[v >> 1] |= (uint8_t)(sampled[v] & 0x0Fu);
        else nib[v >> 1] |= (uint8_t)((sampled[v] & 0x0Fu) << 4u);
    }

    GlLiveSectionDesc astar_dr_descs[1] = { dirty_desc };
    GlVoxelGridView gv_dr = { 0, 0, 0, 1, 1, 1, NULL, NULL, astar_dr_descs };
    const uint8_t* tile_ptrs[1] = { nib };
    const uint8_t tile_masks[1] = { dirty_desc.summary_mask };
    GlVoxelGridView gv_nib = { 0, 0, 0, 1, 1, 1, tile_ptrs, tile_masks, NULL };
    int32_t path_dr[64 * 3], path_nib[64 * 3];
    int32_t len_dr = 0, len_nib = 0;
    const int32_t rc_dr = gl_voxel_astar_walk(&gv_dr, 1, 1, 1, 10, 1, 10, 0.6f, 1.8f, 3, 256, 0, path_dr, 64, &len_dr);
    const int32_t rc_nib = gl_voxel_astar_walk(&gv_nib, 1, 1, 1, 10, 1, 10, 0.6f, 1.8f, 3, 256, 0, path_nib, 64, &len_nib);
    if (rc_dr != GL_ASTAR_FALLBACK_SPECIAL || rc_dr != rc_nib) {
        fprintf(stderr, "FAIL: gl_voxel_astar_walk hazard DELTA_ROARING vs NIBBLE_2KIB mismatch (rc=%d/%d)\n",
            rc_dr, rc_nib);
        return 1;
    }

    /* Clean walkable y=0 floor (only ord 1 = y=0 stone run) -> must return GL_ASTAR_OK matching NIBBLE_2KIB */
    aux->diff_container_count = 1u;
    dirty_desc.summary_mask = 0u;
    if (gl_sample_live_desc_batch(&dirty_desc, sampled) != GL_OK) return 1;
    memset(nib, 0, sizeof(nib));
    for (int v = 0; v < GOLDLEAF_SECTION_VOXELS; v++) {
        if ((v & 1) == 0) nib[v >> 1] |= (uint8_t)(sampled[v] & 0x0Fu);
        else nib[v >> 1] |= (uint8_t)((sampled[v] & 0x0Fu) << 4u);
    }
    GlLiveSectionDesc clean_dr_descs[1] = { dirty_desc };
    GlVoxelGridView gv_clean_dr = { 0, 0, 0, 1, 1, 1, NULL, NULL, clean_dr_descs };
    const uint8_t clean_masks[1] = { 0u };
    GlVoxelGridView gv_clean_nib = { 0, 0, 0, 1, 1, 1, tile_ptrs, clean_masks, NULL };
    const int32_t rc_cdr = gl_voxel_astar_walk(&gv_clean_dr, 1, 1, 1, 10, 1, 10, 0.6f, 1.8f, 3, 256, 0, path_dr, 64, &len_dr);
    const int32_t rc_cnib = gl_voxel_astar_walk(&gv_clean_nib, 1, 1, 1, 10, 1, 10, 0.6f, 1.8f, 3, 256, 0, path_nib, 64, &len_nib);
    if (rc_cdr != GL_ASTAR_OK || rc_cdr != rc_cnib || len_dr <= 0 || len_dr != len_nib
        || memcmp(path_dr, path_nib, (size_t)len_dr * 3u * sizeof(int32_t)) != 0) {
        fprintf(stderr, "FAIL: gl_voxel_astar_walk clean DELTA_ROARING vs NIBBLE_2KIB mismatch (rc=%d/%d len=%d/%d)\n",
            rc_cdr, rc_cnib, len_dr, len_nib);
        return 1;
    }

    return 0;
}

static int test_parallel_kinematic_step_range(void) {
    /* Build 1-section FLAT_BITPACK grid: y=0 stone (solid full), y=1..15 air except (8,1,8)=fluid, (10,0,10)=special(ice) */
    uint8_t nib[2048];
    memset(nib, 0, sizeof(nib));
    for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) {
            const int v = (0 << 8) | (z << 4) | x;
            uint8_t fl = (uint8_t)(GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL);
            if (x == 10 && z == 10) {
                fl = (uint8_t)(GL_VOXEL_HAZARD_SPECIAL | GL_VOXEL_NON_EMPTY_COL);
            }
            if ((v & 1) == 0) nib[v >> 1] |= (uint8_t)(fl & 0x0Fu);
            else nib[v >> 1] |= (uint8_t)((fl & 0x0Fu) << 4u);
        }
    }
    /* fluid at (8,1,8) */
    {
        const int v = (1 << 8) | (8 << 4) | 8;
        if ((v & 1) == 0) nib[v >> 1] |= (uint8_t)(GL_VOXEL_FLUID & 0x0Fu);
        else nib[v >> 1] |= (uint8_t)((GL_VOXEL_FLUID & 0x0Fu) << 4u);
    }

    int64_t keys[16];
    GlLiveSectionDesc descs[16];
    for (int i = 0; i < 16; i++) {
        keys[i] = GL_SPARSE_KEY_EMPTY;
        memset(&descs[i], 0, sizeof(descs[i]));
    }
    const int64_t k0 = (((int64_t)0 & 0x3FFFFFLL) << 42) | (((int64_t)0 & 0x3FFFFFLL) << 20) | ((int64_t)0 & 0xFFFFFLL);
    uint32_t slot = (uint32_t)(((uint64_t)k0 * 0x9E3779B97F4A7C15ULL) >> 32) & 15u;
    keys[slot] = k0;
    descs[slot].payload_ptr = nib;
    descs[slot].mode = GL_TILE_MODE_NIBBLE_2KIB;

    GlSparseVoxelGrid grid = { keys, descs, 15u, 0u };
    GlParallelPlayer32 players[1] = { { 14.5, 1.0, 14.5, GL_PLAYER_FLAG_TARGETABLE, 0u } };

    GlParallelKinematicIn64 in[7];
    memset(in, 0, sizeof(in));
    /* 0: Falling ItemEntity landing on y=0 stone -> y=1.0, on_ground, drag applied */
    in[0] = (GlParallelKinematicIn64){ 4.5, 1.02, 4.5, 0.1f, -0.05f, 0.0f, 0.25f, 0.25f, 0.04f, 0.98f, GL_KIN_KIND_ITEM, 0u, 0u };
    /* 1: Stationary ItemEntity resting on stone -> stays put, vy -= gravity */
    in[1] = (GlParallelKinematicIn64){ 5.5, 1.0, 5.5, 0.0f, 0.0f, 0.0f, 0.25f, 0.25f, 0.04f, 0.98f, GL_KIN_KIND_ITEM, GL_KIN_FLAG_ON_GROUND | GL_KIN_FLAG_STATIONARY_ITEM, 0u };
    /* 2: ItemEntity near player at (14.5, 1.0, 14.5) -> must DEFER_TO_SERIAL */
    in[2] = (GlParallelKinematicIn64){ 13.5, 1.0, 14.0, 0.0f, 0.0f, 0.0f, 0.25f, 0.25f, 0.04f, 0.98f, GL_KIN_KIND_ITEM, GL_KIN_FLAG_ON_GROUND, 0u };
    /* 3: ItemEntity over special block (ice) at (10,0,10) -> must DEFER_TO_SERIAL */
    in[3] = (GlParallelKinematicIn64){ 10.5, 1.0, 10.5, 0.1f, 0.0f, 0.0f, 0.25f, 0.25f, 0.04f, 0.98f, GL_KIN_KIND_ITEM, GL_KIN_FLAG_ON_GROUND, 0u };
    /* 4: Falling ExperienceOrb far from player -> bounces on y=0 stone */
    in[4] = (GlParallelKinematicIn64){ 2.5, 1.05, 2.5, 0.0f, -0.10f, 0.0f, 0.5f, 0.5f, 0.03f, 0.98f, GL_KIN_KIND_XP_ORB, 0u, 0u };
    /* 5: In-ground AbstractArrow in solid y=0 stone -> COMMIT_OK */
    in[5] = (GlParallelKinematicIn64){ 3.5, 0.5, 3.5, 0.0f, 0.0f, 0.0f, 0.5f, 0.5f, 0.0f, 0.99f, GL_KIN_KIND_ARROW_IN_GROUND, GL_KIN_FLAG_ON_GROUND, 0u };
    /* 6: In-ground AbstractArrow in air (host block broken) -> DEFER_TO_SERIAL */
    in[6] = (GlParallelKinematicIn64){ 3.5, 2.5, 3.5, 0.0f, 0.0f, 0.0f, 0.5f, 0.5f, 0.0f, 0.99f, GL_KIN_KIND_ARROW_IN_GROUND, GL_KIN_FLAG_ON_GROUND, 0u };

    GlParallelKinematicOut48 out[7];
    if (gl_parallel_kinematic_step_range(in, out, 0, 7, players, 1, &grid, 0, 64) != GL_OK) {
        fprintf(stderr, "FAIL: gl_parallel_kinematic_step_range returned error\n");
        return 1;
    }
    if ((out[0].out_status_flags & GL_KIN_OUT_COMMIT_OK) == 0u || (out[0].out_status_flags & GL_KIN_OUT_ON_GROUND) == 0u
        || fabs(out[0].out_y - 1.0) > 1e-6) {
        fprintf(stderr, "FAIL: falling item did not land cleanly on y=1.0 (status=%u y=%f)\n", out[0].out_status_flags, out[0].out_y);
        return 1;
    }
    if ((out[1].out_status_flags & GL_KIN_OUT_COMMIT_OK) == 0u || fabsf(out[1].out_vy + 0.04f) > 1e-6f) {
        fprintf(stderr, "FAIL: stationary item mismatch (status=%u vy=%f)\n", out[1].out_status_flags, out[1].out_vy);
        return 1;
    }
    if ((out[2].out_status_flags & GL_KIN_OUT_DEFER_TO_SERIAL) == 0u) {
        fprintf(stderr, "FAIL: item near player should defer to serial pickup\n");
        return 1;
    }
    if ((out[3].out_status_flags & GL_KIN_OUT_DEFER_TO_SERIAL) == 0u) {
        fprintf(stderr, "FAIL: item on ice/special block should defer to serial\n");
        return 1;
    }
    if ((out[4].out_status_flags & GL_KIN_OUT_COMMIT_OK) == 0u || (out[4].out_status_flags & GL_KIN_OUT_VERTICAL_BELOW) == 0u
        || out[4].out_vy <= 0.0f) {
        fprintf(stderr, "FAIL: falling XP orb should land and bounce (status=%u vy=%f)\n", out[4].out_status_flags, out[4].out_vy);
        return 1;
    }
    if ((out[5].out_status_flags & GL_KIN_OUT_COMMIT_OK) == 0u) {
        fprintf(stderr, "FAIL: in-ground arrow in solid block should COMMIT_OK\n");
        return 1;
    }
    if ((out[6].out_status_flags & GL_KIN_OUT_DEFER_TO_SERIAL) == 0u) {
        fprintf(stderr, "FAIL: in-ground arrow in broken block should DEFER_TO_SERIAL\n");
        return 1;
    }
    return 0;
}

static int test_libdeflate_roundtrip_and_bounds(void) {
    uint32_t out_len = 0u;
    uint8_t dummy[16] = {0};

    /* Null & invalid argument checks must fail closed regardless of libdeflate presence. */
    if (gl_deflate_compress(NULL, 8u, dummy, sizeof(dummy), 4, &out_len) != GL_ERR_NULL) {
        fprintf(stderr, "FAIL: gl_deflate_compress accepted NULL src\n");
        return 1;
    }
    if (gl_deflate_compress(dummy, 8u, NULL, sizeof(dummy), 4, &out_len) != GL_ERR_NULL) {
        fprintf(stderr, "FAIL: gl_deflate_compress accepted NULL dst\n");
        return 1;
    }
    if (gl_deflate_compress(dummy, 8u, dummy, sizeof(dummy), 99, &out_len) != GL_ERR_INVALID_ARG) {
        fprintf(stderr, "FAIL: gl_deflate_compress accepted invalid level\n");
        return 1;
    }
    if (gl_deflate_compress(dummy, 8u, dummy, 0u, 4, &out_len) != GL_ERR_OUTPUT_TOO_SMALL) {
        fprintf(stderr, "FAIL: gl_deflate_compress accepted 0 dst_cap\n");
        return 1;
    }
    if (gl_deflate_decompress(NULL, 8u, dummy, sizeof(dummy), &out_len) != GL_ERR_NULL) {
        fprintf(stderr, "FAIL: gl_deflate_decompress accepted NULL src\n");
        return 1;
    }
    if (gl_deflate_decompress(dummy, 0u, dummy, sizeof(dummy), &out_len) != GL_ERR_CORRUPT) {
        fprintf(stderr, "FAIL: gl_deflate_decompress accepted 0 src_len\n");
        return 1;
    }

    const int32_t avail = gl_deflate_available();
    if (!avail) {
        if (gl_deflate_compress(dummy, sizeof(dummy), dummy, sizeof(dummy), 4, &out_len) != GL_ERR_UNAVAILABLE) {
            fprintf(stderr, "FAIL: expected GL_ERR_UNAVAILABLE when libdeflate absent\n");
            return 1;
        }
        return 0;
    }

    /* Realistic chunk-section-like payload (32 KiB with repeating palette/air patterns). */
    const uint32_t src_len = 32768u;
    uint8_t* src = (uint8_t*)malloc(src_len);
    const uint32_t bound = gl_deflate_compress_bound(src_len, 4);
    uint8_t* comp = (uint8_t*)malloc(bound);
    uint8_t* decomp = (uint8_t*)malloc(src_len);
    if (!src || !comp || !decomp || bound < src_len) {
        fprintf(stderr, "FAIL: libdeflate test allocation failed\n");
        free(src); free(comp); free(decomp);
        return 1;
    }
    for (uint32_t i = 0; i < src_len; i++) {
        src[i] = (uint8_t)((i % 64u < 48u) ? (i & 7u) : ((i * 37u) ^ 0x5Au));
    }

    uint32_t comp_len = 0u;
    if (gl_deflate_compress(src, src_len, comp, bound, 4, &comp_len) != GL_OK || comp_len == 0u || comp_len >= src_len) {
        fprintf(stderr, "FAIL: libdeflate compress failed (comp_len=%u)\n", comp_len);
        free(src); free(comp); free(decomp);
        return 1;
    }

    /* Truncated output buffer must return GL_ERR_OUTPUT_TOO_SMALL without writing out of bounds. */
    uint32_t small_len = 0u;
    if (gl_deflate_compress(src, src_len, comp, 4u, 4, &small_len) != GL_ERR_OUTPUT_TOO_SMALL) {
        fprintf(stderr, "FAIL: libdeflate compress did not detect tiny dst_cap\n");
        free(src); free(comp); free(decomp);
        return 1;
    }
    /* Re-compress cleanly for decompression tests. */
    if (gl_deflate_compress(src, src_len, comp, bound, 6, &comp_len) != GL_OK) {
        fprintf(stderr, "FAIL: libdeflate level-6 compress failed\n");
        free(src); free(comp); free(decomp);
        return 1;
    }

    uint32_t decomp_len = 0u;
    if (gl_deflate_decompress(comp, comp_len, decomp, src_len, &decomp_len) != GL_OK
        || decomp_len != src_len
        || memcmp(src, decomp, src_len) != 0) {
        fprintf(stderr, "FAIL: libdeflate decompress roundtrip mismatch (decomp_len=%u)\n", decomp_len);
        free(src); free(comp); free(decomp);
        return 1;
    }

    /* Undersized decompress output buffer -> GL_ERR_OUTPUT_TOO_SMALL. */
    if (gl_deflate_decompress(comp, comp_len, decomp, 64u, &decomp_len) != GL_ERR_OUTPUT_TOO_SMALL) {
        fprintf(stderr, "FAIL: libdeflate decompress did not detect small dst_cap\n");
        free(src); free(comp); free(decomp);
        return 1;
    }

    /* Corrupted payload -> GL_ERR_CORRUPT. */
    comp[comp_len / 2u] ^= 0xFFu;
    if (gl_deflate_decompress(comp, comp_len, decomp, src_len, &decomp_len) != GL_ERR_CORRUPT) {
        fprintf(stderr, "FAIL: libdeflate decompress did not reject corrupted payload\n");
        free(src); free(comp); free(decomp);
        return 1;
    }

    /* Empty input roundtrip (0 bytes). */
    uint8_t empty_comp[32];
    uint32_t empty_comp_len = 0u;
    uint32_t empty_decomp_len = 99u;
    if (gl_deflate_compress(NULL, 0u, empty_comp, sizeof(empty_comp), 1, &empty_comp_len) != GL_OK
        || empty_comp_len == 0u
        || gl_deflate_decompress(empty_comp, empty_comp_len, NULL, 0u, &empty_decomp_len) != GL_OK
        || empty_decomp_len != 0u) {
        fprintf(stderr, "FAIL: libdeflate empty roundtrip failed\n");
        free(src); free(comp); free(decomp);
        return 1;
    }

    free(src);
    free(comp);
    free(decomp);
    return 0;
}

static uint64_t fnv64_bytes(uint64_t h, const void* data, size_t len) {
    const uint8_t* p = (const uint8_t*)data;
    for (size_t i = 0; i < len; i++) {
        h ^= (uint64_t)p[i];
        h *= 1099511628211ULL;
    }
    return h;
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
} TestTrackerEntity64;

static int test_simd_parity_and_cross_arch_digest(uint64_t* out_digest) {
    const int32_t hw_isa = goldleaf_native_active_isa();
#if defined(__x86_64__) || defined(_M_X64)
    if (goldleaf_native_set_isa_override(GL_ISA_NEON) != GL_ERR_INVALID_ARG) {
        fprintf(stderr, "FAIL: x86_64 accepted GL_ISA_NEON override\n");
        return 1;
    }
    if (goldleaf_native_set_isa_override(GL_ISA_NEON_DOTPROD) != GL_ERR_INVALID_ARG) {
        fprintf(stderr, "FAIL: x86_64 accepted GL_ISA_NEON_DOTPROD override\n");
        return 1;
    }
    if (hw_isa < GL_ISA_AVX512 && goldleaf_native_set_isa_override(GL_ISA_AVX512) != GL_ERR_INVALID_ARG) {
        fprintf(stderr, "FAIL: non-AVX512 x86_64 accepted GL_ISA_AVX512 override\n");
        return 1;
    }
    if (hw_isa < GL_ISA_AVX512_VNNI && goldleaf_native_set_isa_override(GL_ISA_AVX512_VNNI) != GL_ERR_INVALID_ARG) {
        fprintf(stderr, "FAIL: non-VNNI x86_64 accepted GL_ISA_AVX512_VNNI override\n");
        return 1;
    }
#elif defined(__aarch64__) || defined(_M_ARM64)
    if (goldleaf_native_set_isa_override(GL_ISA_AVX2) != GL_ERR_INVALID_ARG
        || goldleaf_native_set_isa_override(GL_ISA_AVX512) != GL_ERR_INVALID_ARG
        || goldleaf_native_set_isa_override(GL_ISA_AVX512_VNNI) != GL_ERR_INVALID_ARG) {
        fprintf(stderr, "FAIL: aarch64 accepted x86_64 ISA override\n");
        return 1;
    }
    if (hw_isa < GL_ISA_NEON) {
        fprintf(stderr, "FAIL: expected at least GL_ISA_NEON on aarch64 (got %d)\n", hw_isa);
        return 1;
    }
#endif

    int32_t isas[5];
    int32_t n_isas = 0;
    isas[n_isas++] = GL_ISA_SCALAR;
    if (hw_isa == GL_ISA_AVX2) {
        isas[n_isas++] = GL_ISA_AVX2;
    } else if (hw_isa == GL_ISA_AVX512) {
        isas[n_isas++] = GL_ISA_AVX2;
        isas[n_isas++] = GL_ISA_AVX512;
    } else if (hw_isa == GL_ISA_AVX512_VNNI) {
        isas[n_isas++] = GL_ISA_AVX2;
        isas[n_isas++] = GL_ISA_AVX512;
        isas[n_isas++] = GL_ISA_AVX512_VNNI;
    } else if (hw_isa == GL_ISA_NEON) {
        isas[n_isas++] = GL_ISA_NEON;
    } else if (hw_isa == GL_ISA_NEON_DOTPROD) {
        isas[n_isas++] = GL_ISA_NEON;
        isas[n_isas++] = GL_ISA_NEON_DOTPROD;
    }

    /* 1. Multi-section Starlight lighting (sky holes, partial opacity 1..14, opaque emitters, has_blk=0/1). */
    const int32_t active_secs = 3;
    const int32_t total_vox = active_secs * GOLDLEAF_SECTION_VOXELS;
    uint8_t* voxel_info = (uint8_t*)calloc((size_t)total_vox, 1u);
    uint8_t* scratch = (uint8_t*)calloc((size_t)total_vox, 1u);
    uint8_t* sky_ref = (uint8_t*)calloc((size_t)active_secs * 2048u, 1u);
    uint8_t* blk_ref = (uint8_t*)calloc((size_t)active_secs * 2048u, 1u);
    uint8_t* sky_cur = (uint8_t*)calloc((size_t)active_secs * 2048u, 1u);
    uint8_t* blk_cur = (uint8_t*)calloc((size_t)active_secs * 2048u, 1u);
    uint8_t flags_ref[3] = {0}, flags_cur[3] = {0};

    /* 2. K4 INT8 MLP (including adversarial -128 * -128 extreme weights). */
    const int32_t k4_n = 7, d_in = 45, h1 = 35, h2 = 33, d_out = 13;
    int8_t* x_in = (int8_t*)malloc((size_t)(k4_n * d_in));
    int8_t* w1 = (int8_t*)malloc((size_t)(h1 * d_in));
    int32_t* b1 = (int32_t*)malloc((size_t)h1 * sizeof(int32_t));
    int8_t* w2 = (int8_t*)malloc((size_t)(h2 * h1));
    int32_t* b2 = (int32_t*)malloc((size_t)h2 * sizeof(int32_t));
    int8_t* w3 = (int8_t*)malloc((size_t)(d_out * h2));
    int32_t* b3 = (int32_t*)malloc((size_t)d_out * sizeof(int32_t));
    int32_t* logits_ref = (int32_t*)calloc((size_t)(k4_n * d_out), sizeof(int32_t));
    int32_t* packed_ref = (int32_t*)calloc((size_t)k4_n, sizeof(int32_t));
    int32_t* logits_cur = (int32_t*)calloc((size_t)(k4_n * d_out), sizeof(int32_t));
    int32_t* packed_cur = (int32_t*)calloc((size_t)k4_n, sizeof(int32_t));

    /* 3. EntityTracker batch (odd count 37 to test vectorized pairs + scalar tail). */
    const int32_t trk_n = 37;
    TestTrackerEntity64* trk_in = (TestTrackerEntity64*)calloc((size_t)trk_n, sizeof(TestTrackerEntity64));
    uint8_t* trk_ref = (uint8_t*)calloc((size_t)trk_n, 1u);
    uint8_t* trk_cur = (uint8_t*)calloc((size_t)trk_n, 1u);

    /* 4. Anti-Xray + LCA flat bitpack encode/unpack cross-arch sample. */
    int32_t* ax_src = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* ax_m1_ref = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* ax_m2_ref = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* ax_m1_cur = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* ax_m2_cur = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* unp_ref = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* unp_cur = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    uint8_t* flat_pay = (uint8_t*)calloc(6144u, 1u);
    int32_t* dr_ref = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* dr_cur = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    int32_t* dr_lut = (int32_t*)calloc(GOLDLEAF_SECTION_VOXELS, sizeof(int32_t));
    uint8_t* dr_pay = (uint8_t*)calloc(600u, 1u);

    int rc = 0;
    if (!voxel_info || !scratch || !sky_ref || !blk_ref || !sky_cur || !blk_cur
        || !x_in || !w1 || !b1 || !w2 || !b2 || !w3 || !b3
        || !logits_ref || !packed_ref || !logits_cur || !packed_cur
        || !trk_in || !trk_ref || !trk_cur
        || !ax_src || !ax_m1_ref || !ax_m2_ref || !ax_m1_cur || !ax_m2_cur
        || !unp_ref || !unp_cur || !flat_pay || !dr_ref || !dr_cur || !dr_lut || !dr_pay) {
        rc = 1;
        goto cleanup;
    }

    uint32_t rng = 0x5A17C0DEu;
    for (int32_t i = 0; i < total_vox; i++) {
        const uint32_t r = next_u32(&rng) % 100u;
        const int32_t y = i >> 8;
        uint8_t op = 0u, em = 0u;
        if (y == 32 && ((i & 15) != 7 || ((i >> 4) & 15) != 7)) {
            op = 15u; /* Roof with skylight shaft at (7, 7) */
        } else if (r < 8u) {
            op = (uint8_t)(1u + (next_u32(&rng) % 14u));
        } else if (r < 14u) {
            op = 15u;
        }
        if ((i == (10 << 8) + (5 << 4) + 3) || (i == (24 << 8) + (11 << 4) + 12)) {
            op = 15u;
            em = 15u; /* Opaque glowstone-like emitter */
        } else if (i == (18 << 8) + (8 << 4) + 1) {
            op = 0u;
            em = 14u; /* Torch-like transparent emitter */
        }
        voxel_info[i] = (uint8_t)((em << 4u) | op);
    }

    for (int32_t i = 0; i < k4_n * d_in; i++) {
        x_in[i] = (i < d_in) ? (int8_t)-128 : (int8_t)((int32_t)(next_u32(&rng) & 255u) - 128);
    }
    for (int32_t i = 0; i < h1 * d_in; i++) {
        w1[i] = (i < d_in) ? (int8_t)-128 : (int8_t)((int32_t)(next_u32(&rng) & 255u) - 128);
    }
    for (int32_t i = 0; i < h1; i++) b1[i] = (int32_t)(next_u32(&rng) % 513u) - 256;
    for (int32_t i = 0; i < h2 * h1; i++) w2[i] = (int8_t)((int32_t)(next_u32(&rng) & 255u) - 128);
    for (int32_t i = 0; i < h2; i++) b2[i] = (int32_t)(next_u32(&rng) % 513u) - 256;
    for (int32_t i = 0; i < d_out * h2; i++) w3[i] = (int8_t)((int32_t)(next_u32(&rng) & 255u) - 128);
    for (int32_t i = 0; i < d_out; i++) b3[i] = (int32_t)(next_u32(&rng) % 513u) - 256;

    for (int32_t i = 0; i < trk_n; i++) {
        const double base = (double)(i - 18) * 1.25;
        const double delta = (i % 3 == 0) ? 0.0 : ((i % 3 == 1) ? 0.002 : 0.01);
        trk_in[i].base_x = base;
        trk_in[i].base_y = 64.0 + (double)i * 0.1;
        trk_in[i].base_z = -base;
        trk_in[i].cur_x = trk_in[i].base_x + delta;
        trk_in[i].cur_y = trk_in[i].base_y;
        trk_in[i].cur_z = trk_in[i].base_z - delta * 0.5;
        trk_in[i].y_rot = (float)((i * 37) - 540) * 0.75f;
        trk_in[i].x_rot = (float)((i * 19) - 180) * 0.5f;
        trk_in[i].y_head_rot = trk_in[i].y_rot + ((i & 1) ? 0.0f : 3.5f);
        const float yr_s = (trk_in[i].y_rot * 256.0f) / 360.0f;
        const int32_t yr_i = (int32_t)yr_s;
        trk_in[i].last_y_rot = (int8_t)(((yr_s < (float)yr_i ? yr_i - 1 : yr_i) + ((i % 5 == 0) ? 1 : 0)) & 0xFF);
        const float xr_s = (trk_in[i].x_rot * 256.0f) / 360.0f;
        const int32_t xr_i = (int32_t)xr_s;
        trk_in[i].last_x_rot = (int8_t)((xr_s < (float)xr_i ? xr_i - 1 : xr_i) & 0xFF);
        const float hr_s = (trk_in[i].y_head_rot * 256.0f) / 360.0f;
        const int32_t hr_i = (int32_t)hr_s;
        trk_in[i].last_y_head_rot = (int8_t)(((hr_s < (float)hr_i ? hr_i - 1 : hr_i) + ((i % 4 == 0) ? -1 : 0)) & 0xFF);
    }

    uint8_t hidden_mask[32];
    uint8_t opaque_mask[32];
    memset(hidden_mask, 0, sizeof(hidden_mask));
    memset(opaque_mask, 0, sizeof(opaque_mask));
    hidden_mask[3] = 1u; hidden_mask[7] = 1u;
    for (int i = 1; i < 20; i++) opaque_mask[i] = 1u;
    const int32_t repl4[4] = { 3, 7, 11, 15 };
    for (int i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        ax_src[i] = (next_u32(&rng) % 9u == 0u) ? 0 : (int32_t)(1u + (next_u32(&rng) % 19u));
    }
    for (int i = 0; i < 6144; i++) {
        flat_pay[i] = (uint8_t)(next_u32(&rng) & 0xFFu);
    }
    /* Synthetic DELTA_ROARING payload: 1 dense 512-byte TAG_BITMAP container (64 words, some zero, some dense) + 1 long run (37 voxels). */
    for (int i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
        dr_lut[i] = (i * 257 + 13) & 4095; /* Deterministic bijective permutation of 0..4095 */
    }
    const int16_t dr_offs[2] = { 0, 514 };
    dr_pay[0] = (uint8_t)(((3 << 6) | (512 >> 8)) & 0xFF);
    dr_pay[1] = (uint8_t)(512 & 0xFF);
    for (int w = 0; w < 64; w++) {
        const uint64_t word = (w >= 8 && w < 16) ? 0ULL : (((uint64_t)next_u32(&rng) << 32) | (uint64_t)next_u32(&rng));
        for (int b = 0; b < 8; b++) {
            dr_pay[2 + w * 8 + b] = (uint8_t)((word >> (uint32_t)(56 - b * 8)) & 0xFFu);
        }
    }
    /* Container 1 at offset 514: TAG_SINGLETON sub_tag=1 (1-byte run_len = 35 -> 37 voxels starting at idx12=100). */
    dr_pay[514] = (uint8_t)((1 << 4) | ((100 >> 8) & 0x0F));
    dr_pay[515] = (uint8_t)(100 & 0xFF);
    dr_pay[516] = 35u;
    const int32_t dr_pay_len = 517;

    uint64_t digest = 1469598103934665603ULL;
    uint64_t oct_ref = 0ULL;
    int32_t st1_ref[3] = {0}, st2_ref[3] = {0};

    for (int32_t idx = 0; idx < n_isas; idx++) {
        const int32_t isa = isas[idx];
        ASSERT_EQ_I32_CLEANUP(isa, goldleaf_native_set_isa_override(isa), "set_isa_override");

        uint64_t oct_cur = 0ULL;
        int32_t st1_cur[3] = {0}, st2_cur[3] = {0};
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_octree_mask64(ax_src, GOLDLEAF_SECTION_VOXELS, 0, &oct_cur), "ax_octree");
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_obfuscate_mode1(ax_src, ax_m1_cur, GOLDLEAF_SECTION_VOXELS, oct_cur, hidden_mask, 32, opaque_mask, 32, 1, 1, st1_cur), "ax_mode1");
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_antixray_obfuscate_mode2(ax_src, ax_m2_cur, GOLDLEAF_SECTION_VOXELS, oct_cur, opaque_mask, 32, repl4, 4, 1, st2_cur), "ax_mode2");
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_light_compute_chunk(voxel_info, active_secs, 1, scratch, total_vox, sky_cur, blk_cur, flags_cur), "light_chunk");
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_entity_k4_mlp_eval_batch(x_in, w1, b1, w2, b2, w3, b3, logits_cur, packed_cur, k4_n, d_in, h1, h2, d_out, 17, 10, 19, 10), "k4_mlp");
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_entity_tracker_eval_batch((const uint8_t*)trk_in, trk_cur, trk_n), "tracker_batch");

        if (idx == 0) {
            oct_ref = oct_cur;
            memcpy(st1_ref, st1_cur, sizeof(st1_ref));
            memcpy(st2_ref, st2_cur, sizeof(st2_ref));
            memcpy(ax_m1_ref, ax_m1_cur, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
            memcpy(ax_m2_ref, ax_m2_cur, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
            memcpy(sky_ref, sky_cur, (size_t)active_secs * 2048u);
            memcpy(blk_ref, blk_cur, (size_t)active_secs * 2048u);
            memcpy(flags_ref, flags_cur, sizeof(flags_ref));
            memcpy(logits_ref, logits_cur, (size_t)(k4_n * d_out) * sizeof(int32_t));
            memcpy(packed_ref, packed_cur, (size_t)k4_n * sizeof(int32_t));
            memcpy(trk_ref, trk_cur, (size_t)trk_n);

            digest = fnv64_bytes(digest, &oct_ref, sizeof(oct_ref));
            digest = fnv64_bytes(digest, st1_ref, sizeof(st1_ref));
            digest = fnv64_bytes(digest, st2_ref, sizeof(st2_ref));
            digest = fnv64_bytes(digest, ax_m1_ref, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
            digest = fnv64_bytes(digest, ax_m2_ref, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
            digest = fnv64_bytes(digest, sky_ref, (size_t)active_secs * 2048u);
            digest = fnv64_bytes(digest, blk_ref, (size_t)active_secs * 2048u);
            digest = fnv64_bytes(digest, flags_ref, sizeof(flags_ref));
            digest = fnv64_bytes(digest, logits_ref, (size_t)(k4_n * d_out) * sizeof(int32_t));
            digest = fnv64_bytes(digest, packed_ref, (size_t)k4_n * sizeof(int32_t));
            digest = fnv64_bytes(digest, trk_ref, (size_t)trk_n);
        } else {
            ASSERT_EQ_U64_CLEANUP(oct_ref, oct_cur, "octree_simd_parity");
            if (memcmp(st1_ref, st1_cur, sizeof(st1_ref)) != 0 || memcmp(ax_m1_ref, ax_m1_cur, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0) {
                fprintf(stderr, "FAIL: mode1 mismatch for isa=%d\n", isa);
                rc = 1; goto cleanup;
            }
            if (memcmp(st2_ref, st2_cur, sizeof(st2_ref)) != 0 || memcmp(ax_m2_ref, ax_m2_cur, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0) {
                fprintf(stderr, "FAIL: mode2 mismatch for isa=%d\n", isa);
                rc = 1; goto cleanup;
            }
            if (memcmp(sky_ref, sky_cur, (size_t)active_secs * 2048u) != 0
                || memcmp(blk_ref, blk_cur, (size_t)active_secs * 2048u) != 0
                || memcmp(flags_ref, flags_cur, sizeof(flags_ref)) != 0) {
                fprintf(stderr, "FAIL: light_compute_chunk mismatch for isa=%d\n", isa);
                rc = 1; goto cleanup;
            }
            if (memcmp(logits_ref, logits_cur, (size_t)(k4_n * d_out) * sizeof(int32_t)) != 0
                || memcmp(packed_ref, packed_cur, (size_t)k4_n * sizeof(int32_t)) != 0) {
                fprintf(stderr, "FAIL: k4_mlp mismatch for isa=%d\n", isa);
                rc = 1; goto cleanup;
            }
            if (memcmp(trk_ref, trk_cur, (size_t)trk_n) != 0) {
                fprintf(stderr, "FAIL: tracker_eval_batch mismatch for isa=%d\n", isa);
                rc = 1; goto cleanup;
            }
        }

        /* Verify flat_bits 1..8 unpack bit-exact parity across all active ISAs (keeps CROSS_ARCH_FNV64 invariant). */
        for (int32_t bits = 1; bits <= 8; bits++) {
            const int32_t req = (GOLDLEAF_SECTION_VOXELS * bits + 7) >> 3;
            const int32_t pal = (bits == 1) ? 2 : ((1 << bits) - 1);
            if (idx == 0) {
                ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_flat_ordinals(flat_pay, req, bits, pal, unp_ref, GOLDLEAF_SECTION_VOXELS), "unp_scalar");
                digest = fnv64_bytes(digest, unp_ref, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
            } else {
                ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_flat_ordinals(flat_pay, req, bits, pal, unp_cur, GOLDLEAF_SECTION_VOXELS), "unp_simd");
                ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_flat_ordinals_scalar(flat_pay, req, bits, pal, unp_ref, GOLDLEAF_SECTION_VOXELS), "unp_ref");
                if (memcmp(unp_ref, unp_cur, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0) {
                    fprintf(stderr, "FAIL: flat_unpack bits=%d mismatch for isa=%d\n", bits, isa);
                    rc = 1; goto cleanup;
                }
            }
        }
        /* Verify flat_bits 9..12 unpack (VBMI2 8-wide VPSHRDV path) and DELTA_ROARING scatter/VPOPCNTDQ parity. */
        for (int32_t bits = 9; bits <= 12; bits++) {
            const int32_t req = (GOLDLEAF_SECTION_VOXELS * bits + 7) >> 3;
            const int32_t pal = (1 << bits) - 7;
            ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_flat_ordinals_scalar(flat_pay, req, bits, pal, unp_ref, GOLDLEAF_SECTION_VOXELS), "unp9_ref");
            ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_flat_ordinals(flat_pay, req, bits, pal, unp_cur, GOLDLEAF_SECTION_VOXELS), "unp9_cur");
            if (memcmp(unp_ref, unp_cur, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0) {
                fprintf(stderr, "FAIL: flat_unpack bits=%d mismatch for isa=%d\n", bits, isa);
                rc = 1; goto cleanup;
            }
        }
        ASSERT_EQ_I32_CLEANUP(GL_OK, gl_lca_unpack_delta_roaring(dr_pay, dr_pay_len, dr_offs, 2, 1, ~0ULL, dr_lut, GOLDLEAF_SECTION_VOXELS, dr_cur, GOLDLEAF_SECTION_VOXELS), "dr_unpack");
        if (idx == 0) {
            memcpy(dr_ref, dr_cur, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t));
        } else if (memcmp(dr_ref, dr_cur, GOLDLEAF_SECTION_VOXELS * sizeof(int32_t)) != 0) {
            fprintf(stderr, "FAIL: delta_roaring mismatch for isa=%d\n", isa);
            rc = 1; goto cleanup;
        }
    }

    const uint32_t int8_caps = gl_int8_accel_probe();
    if ((int8_caps & GL_INT8_CAP_SCALAR) == 0u) {
        fprintf(stderr, "FAIL: gl_int8_accel_probe missing SCALAR bit (caps=0x%x)\n", int8_caps);
        rc = 1;
        goto cleanup;
    }
    *out_digest = digest;

cleanup:
    goldleaf_native_set_isa_override(GL_ISA_AUTO);
    free(voxel_info); free(scratch); free(sky_ref); free(blk_ref); free(sky_cur); free(blk_cur);
    free(x_in); free(w1); free(b1); free(w2); free(b2); free(w3); free(b3);
    free(logits_ref); free(packed_ref); free(logits_cur); free(packed_cur);
    free(trk_in); free(trk_ref); free(trk_cur);
    free(ax_src); free(ax_m1_ref); free(ax_m2_ref); free(ax_m1_cur); free(ax_m2_cur);
    free(unp_ref); free(unp_cur); free(flat_pay);
    free(dr_ref); free(dr_cur); free(dr_lut); free(dr_pay);
    return rc;
}

static int test_sparse_voxel_astar_walk_range(void) {
    /* Verify batched sparse A* over GlSparseVoxelGrid: detour + 1-block step-up + hazard fallback + bounds. */
    uint8_t* tile = (uint8_t*)calloc(2048, 1);
    if (!tile) return 1;
    for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) {
            set_voxel_nibble(tile, x, 1, z, GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL);
        }
    }
    /* Solid wall at x=6, y=2..4, z=2..7 forcing detour around z=8; 1-block step at x=9..12, y=2. */
    for (int z = 2; z <= 7; z++) {
        for (int y = 2; y <= 4; y++) {
            set_voxel_nibble(tile, 6, y, z, GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL);
        }
    }
    for (int x = 9; x <= 12; x++) {
        for (int z = 0; z < 16; z++) {
            set_voxel_nibble(tile, x, 2, z, GL_VOXEL_SOLID_FULL | GL_VOXEL_NON_EMPTY_COL);
        }
    }
    /* Hazard at (3, 2, 12) */
    set_voxel_nibble(tile, 3, 2, 12, GL_VOXEL_HAZARD_SPECIAL);

    int64_t keys[16];
    GlLiveSectionDesc descs[16];
    for (int i = 0; i < 16; i++) keys[i] = GL_SPARSE_KEY_EMPTY;
    memset(descs, 0, sizeof(descs));
    GlLiveSectionDesc d0;
    memset(&d0, 0, sizeof(d0));
    d0.payload_ptr = tile;
    d0.mode = GL_TILE_MODE_NIBBLE_2KIB;
    GlLiveSectionDesc d_air;
    memset(&d_air, 0, sizeof(d_air));
    d_air.mode = GL_TILE_MODE_UNIFORM;
    d_air.summary_mask = 0u;
    test_sparse_insert(keys, descs, 15u, 0, 0, 0, d0);
    test_sparse_insert(keys, descs, 15u, 0, 1, 0, d_air);
    GlSparseVoxelGrid grid = { keys, descs, 15u, 0u };

    GlSparsePathReq48 reqs[3];
    memset(reqs, 0, sizeof(reqs));
    /* Req 0: detour + 1-block step-up from (2,2,4) -> (10,3,4) */
    reqs[0].start_x = 2; reqs[0].start_y = 2; reqs[0].start_z = 4;
    reqs[0].goal_x = 10; reqs[0].goal_y = 3; reqs[0].goal_z = 4;
    reqs[0].mob_width = 0.6f; reqs[0].mob_height = 1.8f;
    reqs[0].max_fall = 3; reqs[0].max_nodes = 512; reqs[0].reach_dist = 0; reqs[0].max_out_nodes = 128;

    /* Req 1: hazard near start (3,2,11) -> (3,2,13) must fail closed SPECIAL */
    reqs[1].start_x = 3; reqs[1].start_y = 2; reqs[1].start_z = 11;
    reqs[1].goal_x = 3; reqs[1].goal_y = 2; reqs[1].goal_z = 13;
    reqs[1].mob_width = 0.6f; reqs[1].mob_height = 1.8f;
    reqs[1].max_fall = 3; reqs[1].max_nodes = 128; reqs[1].reach_dist = 0; reqs[1].max_out_nodes = 128;

    /* Req 2: out-of-world Y must return FALLBACK_BOUNDS */
    reqs[2].start_x = 2; reqs[2].start_y = -100; reqs[2].start_z = 4;
    reqs[2].goal_x = 4; reqs[2].goal_y = -100; reqs[2].goal_z = 4;
    reqs[2].mob_width = 0.6f; reqs[2].mob_height = 1.8f;
    reqs[2].max_fall = 3; reqs[2].max_nodes = 128; reqs[2].reach_dist = 0; reqs[2].max_out_nodes = 128;

    GlSparsePathRes8 res[3];
    memset(res, 0, sizeof(res));
    int32_t out_pool[3 * 128 * 3];
    memset(out_pool, 0, sizeof(out_pool));

    const int32_t rc = gl_sparse_voxel_astar_walk_range(&grid, -64, 320, reqs, res, out_pool, 128, 0, 3);
    if (rc != GL_OK) {
        fprintf(stderr, "FAIL: gl_sparse_voxel_astar_walk_range rc=%d\n", rc);
        free(tile);
        return 1;
    }
    if (res[0].status != GL_ASTAR_OK || res[0].path_len < 9
        || out_pool[0] != 2 || out_pool[1] != 2 || out_pool[2] != 4
        || out_pool[(res[0].path_len - 1) * 3] != 10
        || out_pool[(res[0].path_len - 1) * 3 + 1] != 3
        || out_pool[(res[0].path_len - 1) * 3 + 2] != 4) {
        fprintf(stderr, "FAIL: sparse_astar req0 status=%d len=%d\n", res[0].status, res[0].path_len);
        free(tile);
        return 1;
    }
    if (res[1].status != GL_ASTAR_FALLBACK_SPECIAL) {
        fprintf(stderr, "FAIL: sparse_astar req1 expected SPECIAL got %d\n", res[1].status);
        free(tile);
        return 1;
    }
    if (res[2].status != GL_ASTAR_FALLBACK_BOUNDS) {
        fprintf(stderr, "FAIL: sparse_astar req2 expected BOUNDS got %d\n", res[2].status);
        free(tile);
        return 1;
    }
    free(tile);
    return 0;
}

static int test_wire_encode_direct_and_simd_parity(void) {
    uint8_t biome_uniform[2] = { 0u, 39u }; /* SingleValuePalette biome ID 39 */

    /* Prepare 4-bit FLAT_BITPACK with out-of-range nibbles to test SIMD ordinal clamp (pal_len=5). */
    uint8_t flat4[2048];
    int32_t pal4[5] = { 0, 1, 9, 10, 77 };
    uint32_t seed = 0x51A7BEEFu;
    for (int i = 0; i < 2048; i++) {
        const uint8_t lo = (uint8_t)(next_u32(&seed) & 0x0Fu); /* intentionally includes 5..15 -> clamps to 0 */
        const uint8_t hi = (uint8_t)(next_u32(&seed) & 0x0Fu);
        flat4[i] = (uint8_t)(lo | (hi << 4));
    }

    /* Prepare 8-bit FLAT_BITPACK with pal_len=140 (wireBits=8) including out-of-range bytes >= 140. */
    uint8_t flat8[4096];
    int32_t pal8[140];
    for (int i = 0; i < 140; i++) pal8[i] = 100 + i * 3;
    for (int i = 0; i < 4096; i++) {
        flat8[i] = (uint8_t)(next_u32(&seed) % 180u); /* 140..179 must clamp to 0 */
    }

    /* Prepare 1-bit FLAT_BITPACK (pal_len=2) and 2-bit FLAT_BITPACK (pal_len=3, including 3->0 clamp). */
    uint8_t flat1[512];
    int32_t pal1[2] = { 0, 1 };
    for (int i = 0; i < 512; i++) flat1[i] = (uint8_t)(next_u32(&seed) & 0xFFu);

    uint8_t flat2[1024];
    int32_t pal2[3] = { 0, 4, 12 };
    for (int i = 0; i < 1024; i++) flat2[i] = (uint8_t)(next_u32(&seed) & 0xFFu);

    /* Prepare dirty linear overlay (2 entries) + Anti-Xray Mode 1 with 192B border halo. */
    uint64_t dirty_lin[2];
    dirty_lin[0] = ((uint64_t)(10u + 1u) << GL_DIRTY64_POS_SHIFT) | 500u; /* pos12=10 -> state 500 (ore) */
    dirty_lin[1] = ((uint64_t)(0u + 1u) << GL_DIRTY64_POS_SHIFT) | 500u;  /* pos12=0 (boundary) -> state 500 */

    uint8_t hidden_mask[512];
    uint8_t opaque_mask[512];
    memset(hidden_mask, 0, sizeof(hidden_mask));
    memset(opaque_mask, 0, sizeof(opaque_mask));
    hidden_mask[500] = 1u;
    opaque_mask[1] = 1u;
    opaque_mask[500] = 1u;
    int32_t ax_repl[1] = { 1 };
    uint64_t halo24[24];
    memset(halo24, 0, sizeof(halo24)); /* all 6 external faces non-opaque -> boundary pos12=0 stays 500! */

    /* Build 6-section chunk descriptor array: UNIFORM, flat4, flat8, flat1, flat2, dirty+AX-halo uniform. */
    GlWireSectionDesc secs[6];
    memset(secs, 0, sizeof(secs));

    secs[0].mode = GL_WIRE_SEC_UNIFORM;
    secs[0].uniform_state_id = 0;
    secs[0].non_empty_count = 0;
    secs[0].fluid_count = 0;
    secs[0].biome_bytes_ptr = biome_uniform;
    secs[0].biome_len = 2;

    secs[1].mode = GL_WIRE_SEC_FLAT_BITPACK;
    secs[1].bits_or_curve = 4;
    secs[1].payload_ptr = flat4;
    secs[1].payload_len = sizeof(flat4);
    secs[1].palette_ids = pal4;
    secs[1].pal_len = 5;
    secs[1].non_empty_count = 1234;
    secs[1].fluid_count = 12;
    secs[1].biome_bytes_ptr = biome_uniform;
    secs[1].biome_len = 2;

    secs[2].mode = GL_WIRE_SEC_FLAT_BITPACK;
    secs[2].bits_or_curve = 8;
    secs[2].payload_ptr = flat8;
    secs[2].payload_len = sizeof(flat8);
    secs[2].palette_ids = pal8;
    secs[2].pal_len = 140;
    secs[2].non_empty_count = 4096;
    secs[2].fluid_count = 0;
    secs[2].biome_bytes_ptr = biome_uniform;
    secs[2].biome_len = 2;

    secs[3].mode = GL_WIRE_SEC_FLAT_BITPACK;
    secs[3].bits_or_curve = 1;
    secs[3].payload_ptr = flat1;
    secs[3].payload_len = sizeof(flat1);
    secs[3].palette_ids = pal1;
    secs[3].pal_len = 2;
    secs[3].non_empty_count = 2000;
    secs[3].biome_bytes_ptr = biome_uniform;
    secs[3].biome_len = 2;

    secs[4].mode = GL_WIRE_SEC_FLAT_BITPACK;
    secs[4].bits_or_curve = 2;
    secs[4].payload_ptr = flat2;
    secs[4].payload_len = sizeof(flat2);
    secs[4].palette_ids = pal2;
    secs[4].pal_len = 3;
    secs[4].non_empty_count = 3000;
    secs[4].biome_bytes_ptr = biome_uniform;
    secs[4].biome_len = 2;

    secs[5].mode = GL_WIRE_SEC_UNIFORM;
    secs[5].uniform_state_id = 1; /* all stone (opaque), except pos12=0 & pos12=10 are ore 500 */
    secs[5].dirty_entries = dirty_lin;
    secs[5].dirty_slot_cap = 2;
    secs[5].dirty_is_linear = 1;
    secs[5].antixray_mode = GL_WIRE_AX_MODE1;
    secs[5].ax_flags = GL_WIRE_AX_FLAG_USE_BORDER_HALO_192;
    secs[5].ax_hidden_ore_mask = hidden_mask;
    secs[5].ax_hidden_mask_len = (int32_t)sizeof(hidden_mask);
    secs[5].ax_opaque_mask = opaque_mask;
    secs[5].ax_opaque_mask_len = (int32_t)sizeof(opaque_mask);
    secs[5].ax_repl_ids = ax_repl;
    secs[5].ax_repl_len = 1;
    secs[5].ax_border_halo_ptr = halo24;
    secs[5].global_bits = 15;
    secs[5].non_empty_count = 4096;
    secs[5].biome_bytes_ptr = biome_uniform;
    secs[5].biome_len = 2;

    const uint32_t cap = 65536u;
    uint8_t* out_hw = (uint8_t*)malloc(cap);
    uint8_t* out_scalar = (uint8_t*)malloc(cap);
    if (!out_hw || !out_scalar) {
        free(out_hw); free(out_scalar);
        return 1;
    }

    /* Fail-closed checks: NULL args, invalid section_count, tiny out_cap. */
    uint32_t written = 0u;
    if (gl_lca_encode_chunk_sections_direct(secs, 6, out_hw, cap, NULL) != GL_ERR_NULL) {
        fprintf(stderr, "FAIL: wire encoder accepted NULL out_written\n");
        free(out_hw); free(out_scalar); return 1;
    }
    if (gl_lca_encode_chunk_sections_direct(secs, 129, out_hw, cap, &written) != GL_ERR_INVALID_ARG) {
        fprintf(stderr, "FAIL: wire encoder accepted section_count=129\n");
        free(out_hw); free(out_scalar); return 1;
    }
    if (gl_lca_encode_chunk_sections_direct(secs, 6, out_hw, 32u, &written) != GL_ERR_OUTPUT_TOO_SMALL) {
        fprintf(stderr, "FAIL: wire encoder failed to report GL_ERR_OUTPUT_TOO_SMALL\n");
        free(out_hw); free(out_scalar); return 1;
    }

    /* Encode under active HW ISA, then under GL_ISA_SCALAR, and assert bit-exact equality! */
    uint32_t hw_len = 0u;
    uint32_t sc_len = 0u;
    const int32_t saved_isa = goldleaf_native_active_isa();
    if (gl_lca_encode_chunk_sections_direct(secs, 6, out_hw, cap, &hw_len) != GL_OK || hw_len == 0u) {
        fprintf(stderr, "FAIL: wire encoder HW ISA failed\n");
        free(out_hw); free(out_scalar); return 1;
    }
    if (goldleaf_native_set_isa_override(GL_ISA_SCALAR) != GL_ISA_SCALAR) {
        free(out_hw); free(out_scalar); return 1;
    }
    if (gl_lca_encode_chunk_sections_direct(secs, 6, out_scalar, cap, &sc_len) != GL_OK || sc_len != hw_len) {
        fprintf(stderr, "FAIL: wire encoder scalar len mismatch (%u vs %u)\n", sc_len, hw_len);
        goldleaf_native_set_isa_override(GL_ISA_AUTO);
        free(out_hw); free(out_scalar); return 1;
    }
    if (memcmp(out_hw, out_scalar, hw_len) != 0) {
        fprintf(stderr, "FAIL: wire encoder HW ISA (%d) vs scalar byte mismatch\n", saved_isa);
        goldleaf_native_set_isa_override(GL_ISA_AUTO);
        free(out_hw); free(out_scalar); return 1;
    }
#if defined(__x86_64__) || defined(_M_X64)
    if (saved_isa >= GL_ISA_AVX512) {
        if (goldleaf_native_set_isa_override(GL_ISA_AVX2) == GL_ISA_AVX2) {
            uint32_t avx2_len = 0u;
            if (gl_lca_encode_chunk_sections_direct(secs, 6, out_hw, cap, &avx2_len) != GL_OK
                || avx2_len != sc_len || memcmp(out_hw, out_scalar, sc_len) != 0) {
                fprintf(stderr, "FAIL: wire encoder AVX2 vs scalar byte mismatch\n");
                goldleaf_native_set_isa_override(GL_ISA_AUTO);
                free(out_hw); free(out_scalar); return 1;
            }
        }
    }
#endif
    goldleaf_native_set_isa_override(GL_ISA_AUTO);

    /* Verify halo effect: when all 6 halo faces are opaque (~0ULL), both pos12=0 and pos12=10
     * (wait: pos12=10 is at y=0,z=0,x=10 so its -Y and -Z neighbors are on the boundary!) become
     * obfuscated to stone (1), collapsing section 5 to SingleValuePalette (bits=0, state=1)! */
    for (int i = 0; i < 24; i++) halo24[i] = ~0ULL;
    uint32_t halo_full_len = 0u;
    if (gl_lca_encode_chunk_sections_direct(&secs[5], 1, out_hw, cap, &halo_full_len) != GL_OK) {
        fprintf(stderr, "FAIL: wire encoder full-halo collapse failed\n");
        free(out_hw); free(out_scalar); return 1;
    }
    /* Expected: 4B header + 1B bits(0) + 1B VarInt(1) + 2B biome = 8 bytes! */
    if (halo_full_len != 8u || out_hw[4] != 0u || out_hw[5] != 1u) {
        fprintf(stderr, "FAIL: expected SingleValuePalette collapse (len=8, bits=0, id=1), got len=%u bits=%u id=%u\n",
                halo_full_len, (unsigned)out_hw[4], (unsigned)out_hw[5]);
        free(out_hw); free(out_scalar); return 1;
    }

    /* Hash-mode OffHeapDirtyOverlay grows to 8192 slots at >= 3,072 dirty voxels (75% load). */
    uint64_t* dirty_hash_8192 = (uint64_t*)calloc(8192u, sizeof(uint64_t));
    if (!dirty_hash_8192) {
        free(out_hw); free(out_scalar); return 1;
    }
    for (uint32_t pos = 0u; pos < 3200u; pos++) {
        uint32_t slot = ((pos * 0x9E3779B9u) >> 20u) & 8191u;
        while ((dirty_hash_8192[slot] >> GL_DIRTY64_POS_SHIFT) != 0ULL) {
            slot = (slot + 1u) & 8191u;
        }
        dirty_hash_8192[slot] = ((uint64_t)(pos + 1u) << GL_DIRTY64_POS_SHIFT) | 1ULL;
    }
    GlWireSectionDesc hash8192_sec;
    memset(&hash8192_sec, 0, sizeof(hash8192_sec));
    hash8192_sec.mode = GL_WIRE_SEC_UNIFORM;
    hash8192_sec.uniform_state_id = 0;
    hash8192_sec.dirty_entries = dirty_hash_8192;
    hash8192_sec.dirty_slot_cap = 8192u;
    hash8192_sec.dirty_is_linear = 0u;
    hash8192_sec.global_bits = 15u;
    hash8192_sec.non_empty_count = 3200u;
    hash8192_sec.biome_bytes_ptr = biome_uniform;
    hash8192_sec.biome_len = 2u;
    uint32_t hash8192_len = 0u;
    if (gl_lca_encode_chunk_sections_direct(&hash8192_sec, 1, out_hw, cap, &hash8192_len) != GL_OK || hash8192_len == 0u) {
        fprintf(stderr, "FAIL: wire encoder rejected valid 8192-slot dirty hash overlay\n");
        free(dirty_hash_8192); free(out_hw); free(out_scalar); return 1;
    }
    hash8192_sec.dirty_slot_cap = 16384u;
    if (gl_lca_encode_chunk_sections_direct(&hash8192_sec, 1, out_hw, cap, &hash8192_len) != GL_ERR_INVALID_ARG) {
        fprintf(stderr, "FAIL: wire encoder accepted out-of-bounds 16384-slot dirty hash overlay\n");
        free(dirty_hash_8192); free(out_hw); free(out_scalar); return 1;
    }
    free(dirty_hash_8192);

    free(out_hw);
    free(out_scalar);
    return 0;
}

static int test_compute_ring_submit_and_bounds(void) {
    /* 1. Fail-closed header / ABI / mask / bounds checks (S-004, TICKLESS-07). */
    GlComputeSqe sq[16];
    GlComputeCqe cq[16];
    memset(sq, 0, sizeof(sq));
    memset(cq, 0, sizeof(cq));

    GlComputeRing ring;
    memset(&ring, 0, sizeof(ring));
    ring.sq_entries_ptr = (uint64_t)(uintptr_t)sq;
    ring.cq_entries_ptr = (uint64_t)(uintptr_t)cq;
    ring.sq_mask = 15u;
    ring.cq_mask = 15u;
    ring.abi_version = GOLDLEAF_NATIVE_ABI_VERSION;
    ring.flags = GL_RING_FLAG_SINGLE_PRODUCER;

    ASSERT_EQ_I32(GL_ERR_NULL, gl_compute_ring_submit(NULL, 0u), "ring_null");

    ring.abi_version = GOLDLEAF_NATIVE_ABI_VERSION - 1u;
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_compute_ring_submit(&ring, 0u), "ring_bad_abi");
    ring.abi_version = GOLDLEAF_NATIVE_ABI_VERSION;

    ring.sq_mask = 14u; /* non-power-of-two capacity 15 */
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_compute_ring_submit(&ring, 0u), "ring_bad_sq_mask");
    ring.sq_mask = 15u;

    /* Pending > sq_cap (17 > 16) fails closed with GL_ERR_BOUNDS. */
    ASSERT_EQ_I32(GL_ERR_BOUNDS, gl_compute_ring_submit(&ring, 17u), "ring_sq_overflow");
    ring.sq_tail = 0u;

    /* CQ full fails closed with GL_ERR_OUTPUT_TOO_SMALL. */
    ring.cq_tail = 16u;
    ASSERT_EQ_I32(GL_ERR_OUTPUT_TOO_SMALL, gl_compute_ring_submit(&ring, 1u), "ring_cq_full");
    ring.cq_tail = 0u;
    ring.sq_tail = 0u;

    /* Empty batch is a clean no-op. */
    ASSERT_EQ_I32(GL_OK, gl_compute_ring_submit(&ring, 0u), "ring_empty_ok");

    /* 2. Prepare fixtures for all 5 opcodes + NOP + unknown opcode in ONE doorbell wave. */
    /* 2a. Tracker delta fixture */
    uint8_t tracker_in[2 * 64];
    uint8_t tracker_out_ring[2];
    uint8_t tracker_out_ref[2];
    memset(tracker_in, 0, sizeof(tracker_in));
    memset(tracker_out_ring, 0, sizeof(tracker_out_ring));
    memset(tracker_out_ref, 0, sizeof(tracker_out_ref));
    double pos0 = 10.5;
    double base0 = 10.0;
    memcpy(tracker_in + 0, &pos0, 8);
    memcpy(tracker_in + 24, &base0, 8);
    float rot1 = 45.0f;
    memcpy(tracker_in + 64 + 48, &rot1, 4);
    ASSERT_EQ_I32(GL_OK, gl_entity_tracker_eval_batch(tracker_in, tracker_out_ref, 2), "ring_ref_tracker");

    /* 2b. K4 INT8 MLP fixture */
    const int32_t d_in = 8, h1 = 8, h2 = 8, d_out = 11;
    int8_t k4_x[2 * 8];
    int8_t k4_w1[8 * 8], k4_w2[8 * 8], k4_w3[11 * 8];
    int32_t k4_b1[8], k4_b2[8], k4_b3[11];
    int32_t k4_logits_ring[2 * 11], k4_logits_ref[2 * 11];
    int32_t k4_packed_ring[2], k4_packed_ref[2];
    for (int i = 0; i < 16; i++) k4_x[i] = (int8_t)((i * 7) - 40);
    for (int i = 0; i < 64; i++) { k4_w1[i] = (int8_t)((i % 9) - 4); k4_w2[i] = (int8_t)(((i * 3) % 7) - 3); }
    for (int i = 0; i < 88; i++) k4_w3[i] = (int8_t)(((i * 5) % 11) - 5);
    for (int i = 0; i < 8; i++) { k4_b1[i] = i * 3; k4_b2[i] = -i; }
    for (int i = 0; i < 11; i++) k4_b3[i] = i * 5 - 10;
    memset(k4_logits_ring, 0, sizeof(k4_logits_ring));
    memset(k4_logits_ref, 0, sizeof(k4_logits_ref));
    memset(k4_packed_ring, 0, sizeof(k4_packed_ring));
    memset(k4_packed_ref, 0, sizeof(k4_packed_ref));
    ASSERT_EQ_I32(
        GL_OK,
        gl_entity_k4_mlp_eval_batch(k4_x, k4_w1, k4_b1, k4_w2, k4_b2, k4_w3, k4_b3,
                                    k4_logits_ref, k4_packed_ref, 2, d_in, h1, h2, d_out, 128, 8, 128, 8),
        "ring_ref_k4"
    );
    GlK4ModelDesc80 k4_desc;
    k4_desc.w1_ptr = (uint64_t)(uintptr_t)k4_w1;
    k4_desc.b1_ptr = (uint64_t)(uintptr_t)k4_b1;
    k4_desc.w2_ptr = (uint64_t)(uintptr_t)k4_w2;
    k4_desc.b2_ptr = (uint64_t)(uintptr_t)k4_b2;
    k4_desc.w3_ptr = (uint64_t)(uintptr_t)k4_w3;
    k4_desc.b3_ptr = (uint64_t)(uintptr_t)k4_b3;
    k4_desc.d_in = d_in; k4_desc.h1 = h1; k4_desc.h2 = h2; k4_desc.d_out = d_out;
    k4_desc.m1 = 128; k4_desc.sh1 = 8; k4_desc.m2 = 128; k4_desc.sh2 = 8;

    /* 2c. Shared sparse voxel grid (sec (0,3,0)=solid floor, sec (0,4,0)=air) for MOB_STEP, KINEMATIC_STEP, VOXEL_ASTAR */
    int64_t g_keys[16];
    GlLiveSectionDesc g_descs[16];
    for (int i = 0; i < 16; i++) g_keys[i] = GL_SPARSE_KEY_EMPTY;
    memset(g_descs, 0, sizeof(g_descs));
    const int64_t floor_key = ((int64_t)((uint64_t)(uint32_t)0 & 0x3FFFFFULL) << 42)
                            | ((int64_t)((uint64_t)(uint32_t)0 & 0x3FFFFFULL) << 20)
                            | (int64_t)((uint64_t)(uint32_t)3 & 0xFFFFFULL);
    const int64_t air_key   = ((int64_t)((uint64_t)(uint32_t)0 & 0x3FFFFFULL) << 42)
                            | ((int64_t)((uint64_t)(uint32_t)0 & 0x3FFFFFULL) << 20)
                            | (int64_t)((uint64_t)(uint32_t)4 & 0xFFFFFULL);
    uint32_t s_floor = (uint32_t)(((uint64_t)floor_key * 0x9E3779B97F4A7C15ULL) >> 32) & 15u;
    g_keys[s_floor] = floor_key;
    g_descs[s_floor].mode = GL_TILE_MODE_UNIFORM;
    g_descs[s_floor].summary_mask = GL_VOXEL_SOLID_FULL;
    uint32_t s_air = (uint32_t)(((uint64_t)air_key * 0x9E3779B97F4A7C15ULL) >> 32) & 15u;
    while (g_keys[s_air] != GL_SPARSE_KEY_EMPTY) s_air = (s_air + 1u) & 15u;
    g_keys[s_air] = air_key;
    g_descs[s_air].mode = GL_TILE_MODE_UNIFORM;
    g_descs[s_air].summary_mask = 0u;
    GlSparseVoxelGrid sgrid;
    sgrid.keys = g_keys;
    sgrid.descs = g_descs;
    sgrid.table_mask = 15u;
    sgrid.reserved = 0u;

    GlParallelMobIn96 mob_in[1];
    GlParallelMobOut80 mob_out_ring[1], mob_out_ref[1];
    memset(mob_in, 0, sizeof(mob_in));
    memset(mob_out_ring, 0, sizeof(mob_out_ring));
    memset(mob_out_ref, 0, sizeof(mob_out_ref));
    mob_in[0].x = 4.5; mob_in[0].y = 64.0; mob_in[0].z = 4.5;
    mob_in[0].width = 0.6f; mob_in[0].height = 1.8f;
    mob_in[0].move_speed = 0.25f; mob_in[0].follow_range = 16.0f;
    mob_in[0].entity_id = 42; mob_in[0].flags = GL_MOB_FLAG_ON_GROUND; mob_in[0].rng_seed = 12345u;
    ASSERT_EQ_I32(
        GL_OK,
        gl_parallel_mob_step_range(mob_in, mob_out_ref, 0, 1, NULL, 0, &sgrid, -64, 320, 0),
        "ring_ref_mob"
    );

    GlParallelKinematicIn64 kin_in[1];
    GlParallelKinematicOut48 kin_out_ring[1], kin_out_ref[1];
    memset(kin_in, 0, sizeof(kin_in));
    memset(kin_out_ring, 0, sizeof(kin_out_ring));
    memset(kin_out_ref, 0, sizeof(kin_out_ref));
    kin_in[0].x = 5.5; kin_in[0].y = 64.5; kin_in[0].z = 5.5;
    kin_in[0].width = 0.25f; kin_in[0].height = 0.25f;
    kin_in[0].gravity = 0.04f; kin_in[0].air_drag = 0.98f;
    kin_in[0].kind = GL_KIN_KIND_ITEM;
    ASSERT_EQ_I32(
        GL_OK,
        gl_parallel_kinematic_step_range(kin_in, kin_out_ref, 0, 1, NULL, 0, &sgrid, -64, 320),
        "ring_ref_kin"
    );

    GlSparsePathReq48 path_req[1];
    GlSparsePathRes8 path_res_ring[1], path_res_ref[1];
    int32_t path_xyz_ring[64 * 3], path_xyz_ref[64 * 3];
    memset(path_req, 0, sizeof(path_req));
    memset(path_res_ring, 0, sizeof(path_res_ring));
    memset(path_res_ref, 0, sizeof(path_res_ref));
    memset(path_xyz_ring, 0, sizeof(path_xyz_ring));
    memset(path_xyz_ref, 0, sizeof(path_xyz_ref));
    path_req[0].start_x = 2; path_req[0].start_y = 64; path_req[0].start_z = 2;
    path_req[0].goal_x = 6; path_req[0].goal_y = 64; path_req[0].goal_z = 2;
    path_req[0].mob_width = 0.6f; path_req[0].mob_height = 1.8f;
    path_req[0].max_fall = 3; path_req[0].max_nodes = 128; path_req[0].reach_dist = 1; path_req[0].max_out_nodes = 64;
    ASSERT_EQ_I32(
        GL_OK,
        gl_sparse_voxel_astar_walk_range(&sgrid, -64, 320, path_req, path_res_ref, path_xyz_ref, 64, 0, 1),
        "ring_ref_astar"
    );

    /* Pack 7 SQEs into ONE doorbell wave (NOP + all 5 opcodes + invalid opcode 0x99). */
    const uint64_t p_minmax = (uint64_t)(uint16_t)(int16_t)(-64) | ((uint64_t)(uint16_t)(int16_t)(320) << 16);

    sq[0].opcode = GL_OP_NOP;
    sq[0].item_count = 7u;
    sq[0].user_data = 0x1001ULL;

    sq[1].opcode = GL_OP_TRACKER_DELTA;
    sq[1].item_count = 2u;
    sq[1].user_data = 0x1002ULL;
    sq[1].input_ptr = (uint64_t)(uintptr_t)tracker_in;
    sq[1].output_ptr = (uint64_t)(uintptr_t)tracker_out_ring;

    sq[2].opcode = GL_OP_K4_INT8_INFER;
    sq[2].item_count = 2u;
    sq[2].user_data = 0x1003ULL;
    sq[2].input_ptr = (uint64_t)(uintptr_t)k4_x;
    sq[2].output_ptr = (uint64_t)(uintptr_t)k4_logits_ring;
    sq[2].aux_ptr = (uint64_t)(uintptr_t)k4_packed_ring;
    sq[2].desc_table_ptr = (uint64_t)(uintptr_t)&k4_desc;

    sq[3].opcode = GL_OP_MOB_STEP;
    sq[3].item_count = 1u;
    sq[3].user_data = 0x1004ULL;
    sq[3].input_ptr = (uint64_t)(uintptr_t)mob_in;
    sq[3].output_ptr = (uint64_t)(uintptr_t)mob_out_ring;
    sq[3].desc_table_ptr = (uint64_t)(uintptr_t)&sgrid;
    sq[3].param0 = (uint64_t)0u | ((uint64_t)1u << 32);
    sq[3].param1 = p_minmax;

    sq[4].opcode = GL_OP_KINEMATIC_STEP;
    sq[4].item_count = 1u;
    sq[4].user_data = 0x1005ULL;
    sq[4].input_ptr = (uint64_t)(uintptr_t)kin_in;
    sq[4].output_ptr = (uint64_t)(uintptr_t)kin_out_ring;
    sq[4].desc_table_ptr = (uint64_t)(uintptr_t)&sgrid;
    sq[4].param0 = (uint64_t)0u | ((uint64_t)1u << 32);
    sq[4].param1 = p_minmax;

    sq[5].opcode = GL_OP_VOXEL_ASTAR;
    sq[5].item_count = 1u;
    sq[5].user_data = 0x1006ULL;
    sq[5].input_ptr = (uint64_t)(uintptr_t)path_req;
    sq[5].output_ptr = (uint64_t)(uintptr_t)path_res_ring;
    sq[5].aux_ptr = (uint64_t)(uintptr_t)path_xyz_ring;
    sq[5].desc_table_ptr = (uint64_t)(uintptr_t)&sgrid;
    sq[5].param0 = (uint64_t)0u | ((uint64_t)1u << 32);
    sq[5].param1 = p_minmax | ((uint64_t)64u << 32);

    sq[6].opcode = 0x99u; /* unknown opcode must fail closed per-CQE without aborting wave */
    sq[6].user_data = 0x1007ULL;

    ASSERT_EQ_I32(GL_OK, gl_compute_ring_submit(&ring, 7u), "ring_wave_submit");
    ASSERT_EQ_I32(7, (int32_t)ring.sq_head, "ring_sq_head_7");
    ASSERT_EQ_I32(7, (int32_t)ring.cq_tail, "ring_cq_tail_7");
    ASSERT_EQ_I32(7, (int32_t)ring.submitted_total, "ring_submitted_7");
    ASSERT_EQ_I32(1, (int32_t)ring.failed_total, "ring_failed_1");

    for (int i = 0; i < 6; i++) {
        ASSERT_EQ_I32(GL_OK, cq[i].status, "ring_cqe_ok");
        ASSERT_EQ_I32((int32_t)(0x1001 + i), (int32_t)cq[i].user_data, "ring_cqe_userdata");
    }
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, cq[6].status, "ring_cqe_unknown_op");
    ASSERT_EQ_I32(0x1007, (int32_t)cq[6].user_data, "ring_cqe_unknown_userdata");

    if (memcmp(tracker_out_ring, tracker_out_ref, sizeof(tracker_out_ref)) != 0) {
        fprintf(stderr, "FAIL: ring GL_OP_TRACKER_DELTA mismatch\n");
        return 1;
    }
    if (memcmp(k4_logits_ring, k4_logits_ref, sizeof(k4_logits_ref)) != 0
        || memcmp(k4_packed_ring, k4_packed_ref, sizeof(k4_packed_ref)) != 0) {
        fprintf(stderr, "FAIL: ring GL_OP_K4_INT8_INFER mismatch\n");
        return 1;
    }
    if (memcmp(mob_out_ring, mob_out_ref, sizeof(mob_out_ref)) != 0) {
        fprintf(stderr, "FAIL: ring GL_OP_MOB_STEP mismatch\n");
        return 1;
    }
    if (memcmp(kin_out_ring, kin_out_ref, sizeof(kin_out_ref)) != 0) {
        fprintf(stderr, "FAIL: ring GL_OP_KINEMATIC_STEP mismatch\n");
        return 1;
    }
    if (memcmp(path_res_ring, path_res_ref, sizeof(path_res_ref)) != 0
        || memcmp(path_xyz_ring, path_xyz_ref, (size_t)path_res_ref[0].path_len * 3u * sizeof(int32_t)) != 0) {
        fprintf(stderr, "FAIL: ring GL_OP_VOXEL_ASTAR mismatch\n");
        return 1;
    }

    /* Consume CQ and verify multi-epoch ring wraparound (40 waves x 5 SQEs = 200 SQEs across 16-slot ring). */
    ring.cq_head = ring.cq_tail;
    uint32_t tail = ring.sq_tail;
    for (int wave = 0; wave < 40; wave++) {
        for (int j = 0; j < 5; j++) {
            GlComputeSqe* e = &sq[tail & ring.sq_mask];
            memset(e, 0, sizeof(*e));
            e->opcode = GL_OP_NOP;
            e->item_count = (uint32_t)(wave * 5 + j);
            e->user_data = (uint64_t)(wave * 100 + j);
            tail++;
        }
        ASSERT_EQ_I32(GL_OK, gl_compute_ring_submit(&ring, tail), "ring_wrap_submit");
        for (int j = 0; j < 5; j++) {
            const GlComputeCqe* c = &cq[ring.cq_head & ring.cq_mask];
            ASSERT_EQ_I32(GL_OK, c->status, "ring_wrap_cqe_ok");
            ASSERT_EQ_I32((int32_t)(wave * 100 + j), (int32_t)c->user_data, "ring_wrap_userdata");
            ring.cq_head++;
        }
    }
    ASSERT_EQ_I32(207, (int32_t)ring.submitted_total, "ring_wrap_submitted_total");

    /* Verify GL_RING_FLAG_STOP_ON_ERROR aborts remaining SQEs after first failure. */
    ring.flags |= GL_RING_FLAG_STOP_ON_ERROR;
    GlComputeSqe* e0 = &sq[tail & ring.sq_mask];
    memset(e0, 0, sizeof(*e0));
    e0->opcode = 0xFEu;
    e0->user_data = 0x2001ULL;
    tail++;
    GlComputeSqe* e1 = &sq[tail & ring.sq_mask];
    memset(e1, 0, sizeof(*e1));
    e1->opcode = GL_OP_NOP;
    e1->user_data = 0x2002ULL;
    tail++;
    ASSERT_EQ_I32(GL_OK, gl_compute_ring_submit(&ring, tail), "ring_stop_on_err");
    ASSERT_EQ_I32((int32_t)(tail - 1u), (int32_t)ring.sq_head, "ring_stop_on_err_halted_early");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, cq[ring.cq_head & ring.cq_mask].status, "ring_stop_on_err_cqe");
    return 0;
}

static int test_pitr_audit_codecs_and_secded_bounds(void) {
    /* 1. SEC-DED (72, 64) exhaustive 72/72 1-bit repair + 2-bit DED across ISA tiers. */
    const int64_t words[4] = {
        0LL,
        0x0123456789ABCDEFLL,
        -1LL,
        (int64_t)0xDEADBEEFCAFEBABEULL
    };
    uint8_t enc_scalar[36];
    uint8_t enc_active[36];
    int64_t dec[4];
    int32_t corrected = 0;

    ASSERT_EQ_I32(GL_ERR_NULL, gl_lcp_secded_encode_batch(NULL, 4, enc_scalar, 36), "secded_null_words");
    ASSERT_EQ_I32(GL_ERR_OUTPUT_TOO_SMALL, gl_lcp_secded_encode_batch(words, 4, enc_scalar, 35), "secded_small_out");
    ASSERT_EQ_I32(GL_ERR_BOUNDS, gl_lcp_secded_decode_batch(enc_scalar, 35, 4, dec, 4, &corrected), "secded_short_in");
    ASSERT_EQ_I32(GL_ERR_NULL, gl_lcp_secded_decode_batch(enc_scalar, 36, 4, dec, 4, NULL), "secded_null_corr");

    const int32_t hw_isa = goldleaf_native_active_isa();
    goldleaf_native_set_isa_override(GL_ISA_SCALAR);
    ASSERT_EQ_I32(GL_OK, gl_lcp_secded_encode_batch(words, 4, enc_scalar, 36), "secded_enc_scalar");
    goldleaf_native_set_isa_override(GL_ISA_AUTO);
    ASSERT_EQ_I32(GL_OK, gl_lcp_secded_encode_batch(words, 4, enc_active, 36), "secded_enc_active");
    if (memcmp(enc_scalar, enc_active, 36) != 0) {
        fprintf(stderr, "FAIL: SEC-DED encode scalar vs active ISA mismatch\n");
        return 1;
    }

    /* Flip every single one of 72 bits in word 1 and verify exact repair. */
    for (int32_t bit = 0; bit < 72; bit++) {
        uint8_t corrupt[36];
        memcpy(corrupt, enc_active, 36);
        corrupt[9 + (bit >> 3)] ^= (uint8_t)(1u << (uint32_t)(bit & 7));
        ASSERT_EQ_I32(GL_OK, gl_lcp_secded_decode_batch(corrupt, 36, 4, dec, 4, &corrected), "secded_1bit_heal");
        ASSERT_EQ_I32(1, corrected, "secded_1bit_count");
        if (memcmp(dec, words, sizeof(words)) != 0) {
            fprintf(stderr, "FAIL: SEC-DED failed to heal bit %d\n", bit);
            return 1;
        }
    }
    /* Flip 2 bits -> must fail closed with GL_ERR_CORRUPT. */
    uint8_t ded[36];
    memcpy(ded, enc_active, 36);
    ded[0] ^= 0x03u;
    ASSERT_EQ_I32(GL_ERR_CORRUPT, gl_lcp_secded_decode_batch(ded, 36, 4, dec, 4, &corrected), "secded_2bit_ded");

    /* 2. LCP 4x4x4 octant pack/unpack (both RLE and RAW_BITPACK) + cross-ISA parity. */
    int32_t oct_rle[64], oct_raw[64], oct_out[64];
    uint32_t rng = 0x9E3779B9u;
    for (int32_t i = 0; i < 64; i++) {
        oct_rle[i] = (i < 32) ? 10 : 20;
        oct_raw[i] = (int32_t)(next_u32(&rng) % 19u) * 3;
    }
    uint8_t oct_buf_s[512], oct_buf_a[512];
    int32_t len_s = 0, len_a = 0;
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_lcp_pack_octant64(oct_rle, 63, oct_buf_s, 512, &len_s), "oct_bad_len");
    ASSERT_EQ_I32(GL_ERR_OUTPUT_TOO_SMALL, gl_lcp_pack_octant64(oct_raw, 64, oct_buf_s, 4, &len_s), "oct_small_out");

    for (int32_t k = 0; k < 2; k++) {
        const int32_t* src = (k == 0) ? oct_rle : oct_raw;
        goldleaf_native_set_isa_override(GL_ISA_SCALAR);
        ASSERT_EQ_I32(GL_OK, gl_lcp_pack_octant64(src, 64, oct_buf_s, 512, &len_s), "oct_pack_scalar");
        goldleaf_native_set_isa_override(GL_ISA_AUTO);
        ASSERT_EQ_I32(GL_OK, gl_lcp_pack_octant64(src, 64, oct_buf_a, 512, &len_a), "oct_pack_active");
        ASSERT_EQ_I32(len_s, len_a, "oct_pack_len_parity");
        if (memcmp(oct_buf_s, oct_buf_a, (size_t)len_s) != 0) {
            fprintf(stderr, "FAIL: octant pack scalar vs active mismatch\n");
            return 1;
        }
        ASSERT_EQ_I32(GL_OK, gl_lcp_unpack_octant64(oct_buf_a, len_a, oct_out, 64), "oct_unpack");
        if (memcmp(src, oct_out, sizeof(oct_out)) != 0) {
            fprintf(stderr, "FAIL: octant roundtrip mismatch\n");
            return 1;
        }
    }
    ASSERT_EQ_I32(GL_ERR_CORRUPT, gl_lcp_unpack_octant64(oct_buf_a, 2, oct_out, 64), "oct_trunc_corrupt");

    /* 3. LCP FLAT_PALETTE (1..8 bits) & RAW_PACKED 4096-voxel section parity. */
    int32_t* sec_flat = (int32_t*)calloc(4096, sizeof(int32_t));
    int32_t* sec_raw  = (int32_t*)calloc(4096, sizeof(int32_t));
    uint8_t* s_out_s  = (uint8_t*)calloc(18432, 1);
    uint8_t* s_out_a  = (uint8_t*)calloc(18432, 1);
    if (!sec_flat || !sec_raw || !s_out_s || !s_out_a) {
        free(sec_flat); free(sec_raw); free(s_out_s); free(s_out_a);
        return 1;
    }
    for (int32_t i = 0; i < 4096; i++) {
        sec_flat[i] = (int32_t)(next_u32(&rng) % 24u) * 100;
        sec_raw[i]  = (int32_t)(next_u32(&rng) % 2000u) - 500;
    }
    goldleaf_native_set_isa_override(GL_ISA_SCALAR);
    ASSERT_EQ_I32(GL_OK, gl_lcp_pack_flat_section(sec_flat, 4096, 0x1122334455667788LL, s_out_s, 18432, &len_s), "flat_s");
    goldleaf_native_set_isa_override(GL_ISA_AUTO);
    ASSERT_EQ_I32(GL_OK, gl_lcp_pack_flat_section(sec_flat, 4096, 0x1122334455667788LL, s_out_a, 18432, &len_a), "flat_a");
    ASSERT_EQ_I32(len_s, len_a, "flat_len_parity");
    if (len_s <= 0 || memcmp(s_out_s, s_out_a, (size_t)len_s) != 0) {
        fprintf(stderr, "FAIL: flat section scalar vs active mismatch\n");
        free(sec_flat); free(sec_raw); free(s_out_s); free(s_out_a);
        return 1;
    }
    /* > 256 unique states returns GL_OK with len = 0. */
    ASSERT_EQ_I32(GL_OK, gl_lcp_pack_flat_section(sec_raw, 4096, 0x1122334455667788LL, s_out_a, 18432, &len_a), "flat_inelig");
    ASSERT_EQ_I32(0, len_a, "flat_inelig_zero_len");

    goldleaf_native_set_isa_override(GL_ISA_SCALAR);
    ASSERT_EQ_I32(GL_OK, gl_lcp_pack_raw_section(sec_raw, 4096, 0xCAFEBABE12345678LL, s_out_s, 18432, &len_s), "raw_s");
    goldleaf_native_set_isa_override(GL_ISA_AUTO);
    ASSERT_EQ_I32(GL_OK, gl_lcp_pack_raw_section(sec_raw, 4096, 0xCAFEBABE12345678LL, s_out_a, 18432, &len_a), "raw_a");
    ASSERT_EQ_I32(len_s, len_a, "raw_len_parity");
    if (len_s <= 0 || memcmp(s_out_s, s_out_a, (size_t)len_s) != 0) {
        fprintf(stderr, "FAIL: raw section scalar vs active mismatch\n");
        free(sec_flat); free(sec_raw); free(s_out_s); free(s_out_a);
        return 1;
    }
    free(sec_flat); free(sec_raw); free(s_out_s); free(s_out_a);

    /* 4. LCAU SoA chunk encoder across all AST modes + adversarial bounds + cross-ISA parity. */
    const int32_t ev_n = 128;
    int64_t ticks[128], cause_ids[128];
    int32_t xs[128], ys[128], zs[128], actors[128], old_st[128], new_st[128], amounts[128], meta_ids[128];
    uint8_t actions[128], eo[128], en[128];
    memset(eo, 0, sizeof(eo));
    memset(en, 0, sizeof(en));
    for (int32_t i = 0; i < ev_n; i++) {
        ticks[i] = 10000LL + i;
        xs[i] = (i < 64) ? (i & 3) : ((i * 5) & 15);
        ys[i] = (i < 64) ? (64 + ((i >> 4) & 3)) : (64 + (i % 7));
        zs[i] = (i < 64) ? ((i >> 2) & 3) : ((i * 3) & 15);
        actors[i] = (i < 64) ? 1 : (1 + (i % 5));
        actions[i] = (uint8_t)(i < 64 ? 1u : (i % 6));
        old_st[i] = (i < 64) ? 0 : (i % 9);
        new_st[i] = (i < 64) ? 4 : ((i + 3) % 11);
        amounts[i] = (i >= 96) ? (i % 16) : 0;
        meta_ids[i] = (i % 11 == 0) ? (1 + (i % 3)) : 0;
        cause_ids[i] = (i < 64) ? 777LL : 0LL;
    }
    uint8_t* lcau_sc = (uint8_t*)calloc(131072, 1);
    uint8_t* lcau_out_s = (uint8_t*)calloc(16384, 1);
    uint8_t* lcau_out_a = (uint8_t*)calloc(16384, 1);
    int32_t meta_s[2] = {0, 0}, meta_a[2] = {0, 0};
    if (!lcau_sc || !lcau_out_s || !lcau_out_a) {
        free(lcau_sc); free(lcau_out_s); free(lcau_out_a);
        return 1;
    }
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_lcau_encode_chunk_soa(
        0, 0, 0, ticks, xs, ys, zs, actors, actions, old_st, new_st, amounts, meta_ids, cause_ids,
        eo, en, 0, 0, 0, -4, lcau_sc, 131072, lcau_out_s, 16384, meta_s), "lcau_zero_events");
    ASSERT_EQ_I32(GL_ERR_OUTPUT_TOO_SMALL, gl_lcau_encode_chunk_soa(
        0, 0, ev_n, ticks, xs, ys, zs, actors, actions, old_st, new_st, amounts, meta_ids, cause_ids,
        eo, en, 0, 0, 0, -4, lcau_sc, 256, lcau_out_s, 16384, meta_s), "lcau_tiny_scratch");
    ASSERT_EQ_I32(GL_ERR_OUTPUT_TOO_SMALL, gl_lcau_encode_chunk_soa(
        0, 0, ev_n, ticks, xs, ys, zs, actors, actions, old_st, new_st, amounts, meta_ids, cause_ids,
        eo, en, 0, 0, 0, -4, lcau_sc, 131072, lcau_out_s, 16, meta_s), "lcau_tiny_out");

    goldleaf_native_set_isa_override(GL_ISA_SCALAR);
    ASSERT_EQ_I32(GL_OK, gl_lcau_encode_chunk_soa(
        -3, 5, ev_n, ticks, xs, ys, zs, actors, actions, old_st, new_st, amounts, meta_ids, cause_ids,
        eo, en, 0, 0, 0, -4, lcau_sc, 131072, lcau_out_s, 16384, meta_s), "lcau_enc_scalar");
    goldleaf_native_set_isa_override(GL_ISA_AUTO);
    ASSERT_EQ_I32(GL_OK, gl_lcau_encode_chunk_soa(
        -3, 5, ev_n, ticks, xs, ys, zs, actors, actions, old_st, new_st, amounts, meta_ids, cause_ids,
        eo, en, 0, 0, 0, -4, lcau_sc, 131072, lcau_out_a, 16384, meta_a), "lcau_enc_active");
    ASSERT_EQ_I32(meta_s[0], meta_a[0], "lcau_len_parity");
    ASSERT_EQ_I32(meta_s[1], meta_a[1], "lcau_lifted_parity");
    if (meta_s[0] < 16 || memcmp(lcau_out_s, lcau_out_a, (size_t)meta_s[0]) != 0) {
        fprintf(stderr, "FAIL: lcau encode scalar vs active mismatch\n");
        free(lcau_sc); free(lcau_out_s); free(lcau_out_a);
        return 1;
    }
    free(lcau_sc); free(lcau_out_s); free(lcau_out_a);
    (void)hw_isa;
    return 0;
}

static int test_aes128_cfb8(void) {
    ASSERT_EQ_I32(GL_ERR_NULL, gl_aes128_cfb8_init(NULL, NULL, NULL), "aes_init_null");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_aes128_cfb8_encrypt_1way((uint8_t*)1, (uint8_t*)1, -1), "aes_enc_neg");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_aes128_cfb8_decrypt_1way((uint8_t*)1, (uint8_t*)1, -1), "aes_dec_neg");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_aes128_cfb8_encrypt_batch(NULL, NULL, NULL, -1), "aes_batch_neg");
    ASSERT_EQ_I32(GL_ERR_INVALID_ARG, gl_aes128_cfb8_encrypt_shared_batch(NULL, NULL, NULL, -1, 1), "aes_shared_neg");
    gl_aes128_cfb8_wipe(NULL);

    if ((gl_aes128_cfb8_caps() & GL_AES_CAP_AESNI) == 0u) {
        return 0;
    }

    /* NIST SP 800-38A F.3.13 CFB8-AES128.Encrypt known-answer test vector (18 bytes). */
    const uint8_t nist_key[16] = {
        0x2b, 0x7e, 0x15, 0x16, 0x28, 0xae, 0xd2, 0xa6,
        0xab, 0xf7, 0x15, 0x88, 0x09, 0xcf, 0x4f, 0x3c
    };
    const uint8_t nist_iv[16] = {
        0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
        0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f
    };
    const uint8_t nist_pt[18] = {
        0x6b, 0xc1, 0xbe, 0xe2, 0x2e, 0x40, 0x9f, 0x96,
        0xe9, 0x3d, 0x7e, 0x11, 0x73, 0x93, 0x17, 0x2a,
        0xae, 0x2d
    };
    const uint8_t nist_ct[18] = {
        0x3b, 0x79, 0x42, 0x4c, 0x9c, 0x0d, 0xd4, 0x36,
        0xba, 0xce, 0x9e, 0x0e, 0xd4, 0x58, 0x6a, 0x4f,
        0x32, 0xb9
    };

    uint8_t ctx[GL_AES128_CFB8_CTX_BYTES];
    uint8_t dctx[GL_AES128_CFB8_CTX_BYTES];
    uint8_t buf[18];
    memcpy(buf, nist_pt, sizeof(buf));
    ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_init(ctx, nist_key, nist_iv), "aes_nist_init");
    ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_encrypt_1way(ctx, buf, 18), "aes_nist_enc");
    if (memcmp(buf, nist_ct, sizeof(buf)) != 0) {
        fprintf(stderr, "FAIL: NIST SP 800-38A CFB8-AES128 encrypt mismatch\n");
        return 1;
    }
    ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_init(dctx, nist_key, nist_iv), "aes_nist_dinit");
    ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_decrypt_1way(dctx, buf, 18), "aes_nist_dec");
    if (memcmp(buf, nist_pt, sizeof(buf)) != 0) {
        fprintf(stderr, "FAIL: NIST SP 800-38A CFB8-AES128 decrypt mismatch\n");
        return 1;
    }

    /* Unequal-length 13-stream batch parity vs 1-way + shared-batch parity. */
    const int32_t lens[13] = {17, 1024, 3, 256, 1, 127, 512, 512, 64, 19, 300, 128, 777};
    uint8_t ctx_1way[13][GL_AES128_CFB8_CTX_BYTES];
    uint8_t ctx_batch[13][GL_AES128_CFB8_CTX_BYTES];
    uint8_t* ref[13];
    uint8_t* got[13];
    uint64_t c_ptrs[13];
    uint64_t b_ptrs[13];
    for (int i = 0; i < 13; i++) {
        uint8_t k[16], iv[16];
        for (int j = 0; j < 16; j++) {
            k[j] = (uint8_t)(i * 31 + j * 17 + 3);
            iv[j] = (uint8_t)((i * 53) ^ (j * 23 + 7));
        }
        ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_init(ctx_1way[i], k, iv), "aes_1w_init");
        ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_init(ctx_batch[i], k, iv), "aes_b_init");
        ref[i] = (uint8_t*)malloc((size_t)lens[i]);
        got[i] = (uint8_t*)malloc((size_t)lens[i]);
        for (int j = 0; j < lens[i]; j++) {
            ref[i][j] = got[i][j] = (uint8_t)((j * 41 + i * 7) ^ 0x5C);
        }
        ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_encrypt_1way(ctx_1way[i], ref[i], lens[i]), "aes_1w_enc");
        c_ptrs[i] = (uint64_t)(uintptr_t)ctx_batch[i];
        b_ptrs[i] = (uint64_t)(uintptr_t)got[i];
    }
    ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_encrypt_batch(c_ptrs, b_ptrs, lens, 13), "aes_batch_enc");
    int rc = 0;
    for (int i = 0; i < 13; i++) {
        if (memcmp(ref[i], got[i], (size_t)lens[i]) != 0) {
            fprintf(stderr, "FAIL: aes batch mismatch on stream %d\n", i);
            rc = 1;
        }
        free(ref[i]);
        free(got[i]);
    }

    uint8_t shared_src[257];
    uint8_t shared_ref[13][257];
    uint8_t shared_got[13][257];
    for (int j = 0; j < 257; j++) {
        shared_src[j] = (uint8_t)((j * 73) ^ 0xA5);
    }
    for (int i = 0; i < 13; i++) {
        memcpy(shared_ref[i], shared_src, 257u);
        ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_encrypt_1way(ctx_1way[i], shared_ref[i], 257), "aes_1w_shared");
        b_ptrs[i] = (uint64_t)(uintptr_t)shared_got[i];
    }
    ASSERT_EQ_I32(GL_OK, gl_aes128_cfb8_encrypt_shared_batch(c_ptrs, shared_src, b_ptrs, 257, 13), "aes_shared_enc");
    for (int i = 0; i < 13; i++) {
        if (memcmp(shared_ref[i], shared_got[i], 257u) != 0) {
            fprintf(stderr, "FAIL: aes shared batch mismatch on stream %d\n", i);
            rc = 1;
        }
        gl_aes128_cfb8_wipe(ctx_1way[i]);
        gl_aes128_cfb8_wipe(ctx_batch[i]);
    }
    gl_aes128_cfb8_wipe(ctx);
    gl_aes128_cfb8_wipe(dctx);
    for (int j = 0; j < GL_AES128_CFB8_CTX_BYTES; j++) {
        if (ctx[j] != 0u) {
            fprintf(stderr, "FAIL: aes wipe left non-zero byte at %d\n", j);
            rc = 1;
            break;
        }
    }
    return rc;
}

int main(void) {
    if (test_abi_and_bounds() != 0) return 1;
    if (test_octree_and_unpack_parity() != 0) return 1;
    if (test_lca_encode_roundtrip() != 0) return 1;
    if (test_lca_pack_ordinals_flat_bitpack() != 0) return 1;
    if (test_live_flat_bitpack_voxel_parity() != 0) return 1;
    if (test_live_delta_roaring_voxel_parity() != 0) return 1;
    if (test_ore_rasterize_batch() != 0) return 1;
    if (test_light_compute_chunk() != 0) return 1;
    if (test_lca_unpack_delta_roaring() != 0) return 1;
    if (test_antixray_and_encode_avx2_parity() != 0) return 1;
    if (test_entity_k2_hash_collision_dedup() != 0) return 1;
    if (test_voxel_astar_and_k5_prepass() != 0) return 1;
    if (test_sparse_voxel_grid_and_parallel_mob_step() != 0) return 1;
    if (test_parallel_kinematic_step_range() != 0) return 1;
    if (test_sparse_voxel_astar_walk_range() != 0) return 1;
    if (test_libdeflate_roundtrip_and_bounds() != 0) return 1;
    if (test_wire_encode_direct_and_simd_parity() != 0) return 1;
    if (test_compute_ring_submit_and_bounds() != 0) return 1;
    if (test_pitr_audit_codecs_and_secded_bounds() != 0) return 1;
    if (test_aes128_cfb8() != 0) return 1;
    uint64_t cross_arch_digest = 0ULL;
    if (test_simd_parity_and_cross_arch_digest(&cross_arch_digest) != 0) return 1;

    /* Verify ISA override switching between scalar and active HW ISA. */
    const int32_t initial_isa = goldleaf_native_active_isa();
    if (goldleaf_native_set_isa_override(GL_ISA_SCALAR) != GL_ISA_SCALAR) return 1;
    if (goldleaf_native_active_isa() != GL_ISA_SCALAR) return 1;
    if (goldleaf_native_set_isa_override(GL_ISA_AUTO) != initial_isa) return 1;

    printf("goldleaf_native_test PASS (active_isa=%d, abi=%u, CROSS_ARCH_FNV64=%016llx)\n",
           initial_isa, goldleaf_native_abi_version(), (unsigned long long)cross_arch_digest);
    return 0;
}
