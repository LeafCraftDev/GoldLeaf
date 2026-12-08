/*
 * Standalone C11 ASan + UBSan parity and adversarial bounds test harness for
 * libgoldleaf_native (goldleaf-ADR-028 §5 Gate 2).
 */

#include "goldleaf_native.h"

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

int main(void) {
    if (test_abi_and_bounds() != 0) return 1;
    if (test_octree_and_unpack_parity() != 0) return 1;
    if (test_lca_encode_roundtrip() != 0) return 1;
    if (test_ore_rasterize_batch() != 0) return 1;
    if (test_light_compute_chunk() != 0) return 1;
    if (test_lca_unpack_delta_roaring() != 0) return 1;
    if (test_antixray_and_encode_avx2_parity() != 0) return 1;
    if (test_entity_k2_hash_collision_dedup() != 0) return 1;

    /* Verify ISA override switching between scalar and active HW ISA. */
    const int32_t initial_isa = goldleaf_native_active_isa();
    if (goldleaf_native_set_isa_override(GL_ISA_SCALAR) != GL_ISA_SCALAR) return 1;
    if (goldleaf_native_active_isa() != GL_ISA_SCALAR) return 1;
    if (goldleaf_native_set_isa_override(GL_ISA_AUTO) != initial_isa) return 1;

    printf("goldleaf_native_test PASS (active_isa=%d, abi=%u)\n", initial_isa, goldleaf_native_abi_version());
    return 0;
}
