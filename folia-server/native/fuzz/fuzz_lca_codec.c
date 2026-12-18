/*
 * OSS-Fuzz / libFuzzer C11 harness for GoldLeaf native .lca codecs:
 *   - gl_lca_unpack_flat_ordinals
 *   - gl_lca_pack_ordinals_flat_bitpack
 *   - gl_lca_encode_flat_bitpack
 *   - gl_lca_unpack_delta_roaring
 *
 * Verifies memory safety (ASan + UBSan), fail-closed bounds checking on hostile payloads,
 * and scalar-vs-active-ISA parity on successful decodes.
 */

#include "../goldleaf_native.h"

#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

static uint32_t read_u32_le(const uint8_t* p) {
    return (uint32_t)p[0]
        | ((uint32_t)p[1] << 8)
        | ((uint32_t)p[2] << 16)
        | ((uint32_t)p[3] << 24);
}

static void init_luts_once(int32_t* yzx_to_oct6, int32_t* curve_to_yzx) {
    static int initialized = 0;
    static int32_t cached_oct6[GOLDLEAF_SECTION_VOXELS];
    static int32_t cached_curve[GOLDLEAF_SECTION_VOXELS];
    if (!initialized) {
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const int32_t x = i & 15;
            const int32_t z = (i >> 4) & 15;
            const int32_t y = (i >> 8) & 15;
            cached_oct6[i] = ((y >> 2) << 4) | ((z >> 2) << 2) | (x >> 2);
            cached_curve[i] = i;
        }
        initialized = 1;
    }
    memcpy(yzx_to_oct6, cached_oct6, sizeof(cached_oct6));
    memcpy(curve_to_yzx, cached_curve, sizeof(cached_curve));
}

int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size) {
    if (data == NULL || size < 16u) {
        return 0;
    }

    int32_t yzx_to_oct6[GOLDLEAF_SECTION_VOXELS];
    int32_t curve_to_yzx[GOLDLEAF_SECTION_VOXELS];
    init_luts_once(yzx_to_oct6, curve_to_yzx);

    const uint8_t op = data[0] & 3u;
    const int32_t flat_bits = (int32_t)(data[1] & 15u);
    const int32_t pal_len = (int32_t)(read_u32_le(data + 2) % 300u);
    const uint64_t octree_mask64 = ((uint64_t)read_u32_le(data + 6))
        | (((uint64_t)read_u32_le(data + 10)) << 32);
    const uint8_t extra = data[14];
    const uint8_t flags = data[15];

    const uint8_t* payload = data + 16u;
    const size_t payload_size = size - 16u;
    const int32_t payload_len = payload_size > 16384u ? 16384 : (int32_t)payload_size;

    int32_t out_yzx_active[GOLDLEAF_SECTION_VOXELS];
    int32_t out_yzx_scalar[GOLDLEAF_SECTION_VOXELS];

    if (op == 0u) {
        /* Target 1: Flat bitpack unpack + scalar-vs-active ISA parity */
        const int32_t out_len = (flags & 1u) ? GOLDLEAF_SECTION_VOXELS : (int32_t)(extra * 16);
        const int32_t rc_active = gl_lca_unpack_flat_ordinals(
            payload, payload_len, flat_bits, pal_len, out_yzx_active, out_len
        );
        const int32_t rc_scalar = gl_lca_unpack_flat_ordinals_scalar(
            payload, payload_len, flat_bits, pal_len, out_yzx_scalar, out_len
        );
        if (rc_active != rc_scalar) {
            abort();
        }
        if (rc_active == GL_OK && out_len >= GOLDLEAF_SECTION_VOXELS) {
            if (memcmp(out_yzx_active, out_yzx_scalar, sizeof(out_yzx_active)) != 0) {
                abort();
            }
            /* Round-trip pack of decoded ordinals */
            uint8_t repacked[8192];
            uint64_t out_mask = 0ULL;
            const int32_t pack_bits = (flat_bits == 1 || flat_bits == 2 || flat_bits == 4 || flat_bits == 8)
                ? flat_bits : 4;
            const int32_t pack_pal = pal_len > 0 ? pal_len : 16;
            (void)gl_lca_pack_ordinals_flat_bitpack(
                out_yzx_active,
                GOLDLEAF_SECTION_VOXELS,
                pack_bits,
                pack_pal,
                yzx_to_oct6,
                GOLDLEAF_SECTION_VOXELS,
                repacked,
                0,
                (int32_t)sizeof(repacked),
                &out_mask
            );
        }
    } else if (op == 1u) {
        /* Target 2: Delta-Roaring unpack on arbitrary untrusted byte streams */
        int16_t container_offsets[256];
        const int32_t container_count = (int32_t)(extra % 64u);
        memset(container_offsets, 0, sizeof(container_offsets));
        for (int32_t i = 0; i < container_count && (size_t)(i * 2 + 1) < payload_size; i++) {
            const uint16_t raw16 = (uint16_t)payload[i * 2] | ((uint16_t)payload[i * 2 + 1] << 8);
            container_offsets[i] = (int16_t)raw16;
        }
        const int32_t curve_id = (int32_t)(flags & 7u);
        const int32_t out_len = (flags & 8u) ? GOLDLEAF_SECTION_VOXELS : (int32_t)(extra * 16);
        (void)gl_lca_unpack_delta_roaring(
            payload,
            payload_len,
            container_count > 0 ? container_offsets : NULL,
            container_count,
            curve_id,
            octree_mask64,
            curve_to_yzx,
            GOLDLEAF_SECTION_VOXELS,
            out_yzx_active,
            out_len
        );
    } else if (op == 2u) {
        /* Target 3: Flat bitpack encode from arbitrary SimpleBitStorage long words */
        int64_t storage_raw[1024];
        memset(storage_raw, 0, sizeof(storage_raw));
        const size_t copy_bytes = payload_size < sizeof(storage_raw) ? payload_size : sizeof(storage_raw);
        if (copy_bytes > 0u) {
            memcpy(storage_raw, payload, copy_bytes);
        }
        const int32_t storage_bits = (int32_t)(extra & 15u);
        const int32_t raw_len = (int32_t)((flags & 1u) ? 1024u : (copy_bytes / sizeof(int64_t)));
        uint8_t out_active[8192];
        uint8_t out_scalar[8192];
        uint64_t mask_active = 0ULL;
        uint64_t mask_scalar = 0ULL;
        const int32_t out_offset = (int32_t)(flags & 31u);
        const int32_t out_buf_len = (flags & 64u) ? (int32_t)sizeof(out_active) : 64;

        const int32_t rc_a = gl_lca_encode_flat_bitpack(
            storage_raw, raw_len, storage_bits, flat_bits, pal_len,
            yzx_to_oct6, GOLDLEAF_SECTION_VOXELS,
            out_active, out_offset, out_buf_len, &mask_active
        );
        const int32_t rc_s = gl_lca_encode_flat_bitpack_scalar(
            storage_raw, raw_len, storage_bits, flat_bits, pal_len,
            yzx_to_oct6, GOLDLEAF_SECTION_VOXELS,
            out_scalar, out_offset, out_buf_len, &mask_scalar
        );
        if (rc_a != rc_s) {
            abort();
        }
        if (rc_a >= 0) {
            if (mask_active != mask_scalar) {
                abort();
            }
            if (out_offset + rc_a <= out_buf_len
                && memcmp(out_active + out_offset, out_scalar + out_offset, (size_t)rc_a) != 0) {
                abort();
            }
        }
    } else {
        /* Target 4: Pack arbitrary ordinal arrays into flat bitpack */
        int32_t ordinals[GOLDLEAF_SECTION_VOXELS];
        for (int32_t i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            const uint8_t b = payload_size > 0u ? payload[(size_t)i % payload_size] : 0u;
            ordinals[i] = (int32_t)b;
        }
        uint8_t out_buf[8192];
        uint64_t out_mask = 0ULL;
        const int32_t out_cap = (flags & 1u) ? (int32_t)sizeof(out_buf) : 128;
        (void)gl_lca_pack_ordinals_flat_bitpack(
            ordinals,
            GOLDLEAF_SECTION_VOXELS,
            flat_bits,
            pal_len,
            yzx_to_oct6,
            GOLDLEAF_SECTION_VOXELS,
            out_buf,
            0,
            out_cap,
            &out_mask
        );
    }

    return 0;
}
