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

    /* Dirty override at (6, 2, 8) extending the wall by 1 block (only in dirty_entries + ref_tile) */
    const uint32_t dirty_pos = (uint32_t)((2 << 8) | (8 << 4) | 6);
    const uint32_t dirty_entries[1] = { dirty_pos | ((uint32_t)pal_flags[1] << 12u) | 0x10000u };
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
        descs[0].dirty_count = 1u;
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
    const uint32_t dirty_water[1] = { (uint32_t)(((1 << 8) | (2 << 4) | 14) | ((uint32_t)GL_VOXEL_FLUID << 12u)) };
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
    d_live.dirty_count = 1u;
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

int main(void) {
    if (test_abi_and_bounds() != 0) return 1;
    if (test_octree_and_unpack_parity() != 0) return 1;
    if (test_lca_encode_roundtrip() != 0) return 1;
    if (test_lca_pack_ordinals_flat_bitpack() != 0) return 1;
    if (test_live_flat_bitpack_voxel_parity() != 0) return 1;
    if (test_ore_rasterize_batch() != 0) return 1;
    if (test_light_compute_chunk() != 0) return 1;
    if (test_lca_unpack_delta_roaring() != 0) return 1;
    if (test_antixray_and_encode_avx2_parity() != 0) return 1;
    if (test_entity_k2_hash_collision_dedup() != 0) return 1;
    if (test_voxel_astar_and_k5_prepass() != 0) return 1;
    if (test_sparse_voxel_grid_and_parallel_mob_step() != 0) return 1;

    /* Verify ISA override switching between scalar and active HW ISA. */
    const int32_t initial_isa = goldleaf_native_active_isa();
    if (goldleaf_native_set_isa_override(GL_ISA_SCALAR) != GL_ISA_SCALAR) return 1;
    if (goldleaf_native_active_isa() != GL_ISA_SCALAR) return 1;
    if (goldleaf_native_set_isa_override(GL_ISA_AUTO) != initial_isa) return 1;

    printf("goldleaf_native_test PASS (active_isa=%d, abi=%u)\n", initial_isa, goldleaf_native_abi_version());
    return 0;
}
