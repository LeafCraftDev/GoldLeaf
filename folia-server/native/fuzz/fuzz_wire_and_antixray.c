/*
 * OSS-Fuzz / libFuzzer C11 harness for GoldLeaf direct chunk wire encoder,
 * Anti-Xray Mode 1/2 kernels, and native libdeflate compression/decompression:
 *   - gl_lca_encode_chunk_sections_direct
 *   - gl_antixray_octree_mask64
 *   - gl_antixray_obfuscate_mode1 / gl_antixray_obfuscate_mode2
 *   - gl_deflate_compress / gl_deflate_decompress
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

int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size) {
    if (data == NULL || size < 16u) {
        return 0;
    }

    const uint8_t op = data[0] & 3u;
    const uint8_t mode_sel = data[1];
    const uint8_t bits_sel = data[2];
    const uint8_t ax_mode = data[3] & 3u;
    const uint32_t pal_raw = read_u32_le(data + 4);
    const uint64_t oct_mask = ((uint64_t)read_u32_le(data + 8))
        | (((uint64_t)read_u32_le(data + 12)) << 32);

    const uint8_t* payload = data + 16u;
    const size_t payload_size = size - 16u;

    if (op == 0u) {
        /* Target 1: Direct MC 26.3 chunk section wire encoder */
        int32_t palette_ids[256];
        int16_t dr_offsets[256];
        uint8_t hidden_mask[64];
        uint8_t opaque_mask[64];
        int32_t repl_ids[8] = {1, 2, 3, 4, 5, 6, 7, 8};
        uint8_t biome_bytes[16];
        uint64_t border_halo[24];
        uint64_t dirty_entries[32];

        for (int i = 0; i < 256; i++) {
            palette_ids[i] = (i * 3) & 0x3FF;
            dr_offsets[i] = (int16_t)(i < (int)payload_size ? payload[i] : 0);
        }
        memset(hidden_mask, 0, sizeof(hidden_mask));
        memset(opaque_mask, 0, sizeof(opaque_mask));
        memset(biome_bytes, 0, sizeof(biome_bytes));
        memset(border_halo, 0, sizeof(border_halo));
        memset(dirty_entries, 0, sizeof(dirty_entries));

        for (size_t i = 0; i < sizeof(hidden_mask) && i < payload_size; i++) {
            hidden_mask[i] = payload[i];
            opaque_mask[i] = (uint8_t)~payload[i];
        }
        biome_bytes[0] = 0u; /* Single-valued biome container (bits=0, id=0) */
        biome_bytes[1] = 0u;

        uint8_t staged_payload[8192];
        memset(staged_payload, 0, sizeof(staged_payload));
        const size_t copy_len = payload_size < sizeof(staged_payload) ? payload_size : sizeof(staged_payload);
        if (copy_len > 0u) {
            memcpy(staged_payload, payload, copy_len);
        }

        GlWireSectionDesc desc;
        memset(&desc, 0, sizeof(desc));
        desc.mode = (uint8_t)(mode_sel & 3u);
        desc.bits_or_curve = (uint8_t)(bits_sel & 15u);
        desc.pal_len = (uint16_t)(pal_raw % 260u);
        desc.global_bits = 15u;
        desc.non_empty_count = (uint16_t)(pal_raw & 0x0FFFu);
        desc.fluid_count = (uint16_t)((pal_raw >> 12) & 0x0FFFu);
        desc.uniform_state_id = (int32_t)(pal_raw & 0x3FFu);
        desc.payload_ptr = (desc.mode == GL_WIRE_SEC_UNIFORM) ? NULL : staged_payload;
        desc.payload_len = (uint32_t)copy_len;
        desc.palette_ids = (desc.pal_len > 0u && desc.pal_len <= 256u) ? palette_ids : NULL;
        desc.dr_aux_ptr = dr_offsets;
        desc.biome_bytes_ptr = biome_bytes;
        desc.biome_len = 2u;
        desc.octree_mask64 = oct_mask;
        desc.antixray_mode = ax_mode;
        desc.ax_hidden_ore_mask = hidden_mask;
        desc.ax_hidden_mask_len = (int32_t)sizeof(hidden_mask);
        desc.ax_opaque_mask = opaque_mask;
        desc.ax_opaque_mask_len = (int32_t)sizeof(opaque_mask);
        desc.ax_repl_ids = repl_ids;
        desc.ax_repl_len = 8;
        desc.ax_flags = (mode_sel & 16u) ? GL_WIRE_AX_FLAG_ASSUME_BOUNDARY_OPAQUE : 0u;
        if (mode_sel & 32u) {
            desc.ax_flags |= GL_WIRE_AX_FLAG_USE_BORDER_HALO_192;
            desc.ax_border_halo_ptr = border_halo;
        }
        if (mode_sel & 64u) {
            desc.dirty_entries = dirty_entries;
            desc.dirty_slot_cap = 16u;
            desc.dirty_is_linear = (uint8_t)((mode_sel >> 7) & 1u);
        }

        uint8_t out_wire[16384];
        uint32_t out_written = 0u;
        const uint32_t out_cap = (bits_sel & 128u) ? (uint32_t)sizeof(out_wire) : 64u;
        (void)gl_lca_encode_chunk_sections_direct(&desc, 1, out_wire, out_cap, &out_written);
    } else if (op == 1u) {
        /* Target 2: Anti-Xray octree mask + Mode 1 parity (active ISA vs scalar) */
        int32_t src_ids[GOLDLEAF_SECTION_VOXELS];
        int32_t dst_active[GOLDLEAF_SECTION_VOXELS];
        int32_t dst_scalar[GOLDLEAF_SECTION_VOXELS];
        uint8_t hidden_mask[64];
        uint8_t opaque_mask[64];

        for (int i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            src_ids[i] = payload_size > 0u ? (int32_t)(payload[(size_t)i % payload_size] & 63u) : 0;
        }
        for (int i = 0; i < 64; i++) {
            hidden_mask[i] = (payload_size > 0u) ? (uint8_t)(payload[(size_t)i % payload_size] & 1u) : 0u;
            opaque_mask[i] = (payload_size > 0u) ? (uint8_t)((payload[(size_t)i % payload_size] >> 1) & 1u) : 0u;
        }

        uint64_t mask_a = 0ULL;
        uint64_t mask_s = 0ULL;
        const int32_t rc_ma = gl_antixray_octree_mask64(src_ids, GOLDLEAF_SECTION_VOXELS, 0, &mask_a);
        const int32_t rc_ms = gl_antixray_octree_mask64_scalar(src_ids, GOLDLEAF_SECTION_VOXELS, 0, &mask_s);
        if (rc_ma != rc_ms || mask_a != mask_s) {
            abort();
        }

        int32_t stats_a[3] = {0, 0, 0};
        int32_t stats_s[3] = {0, 0, 0};
        const int32_t assume_opaque = (mode_sel & 1u) ? 1 : 0;
        const int32_t rc_a = gl_antixray_obfuscate_mode1(
            src_ids, dst_active, GOLDLEAF_SECTION_VOXELS, mask_a,
            hidden_mask, 64, opaque_mask, 64, 1, assume_opaque, stats_a
        );
        const int32_t rc_s = gl_antixray_obfuscate_mode1_scalar(
            src_ids, dst_scalar, GOLDLEAF_SECTION_VOXELS, mask_s,
            hidden_mask, 64, opaque_mask, 64, 1, assume_opaque, stats_s
        );
        if (rc_a != rc_s) {
            abort();
        }
        if (rc_a == GL_OK && memcmp(dst_active, dst_scalar, sizeof(dst_active)) != 0) {
            abort();
        }
    } else if (op == 2u) {
        /* Target 3: Anti-Xray Mode 2 parity (active ISA vs scalar) */
        int32_t src_ids[GOLDLEAF_SECTION_VOXELS];
        int32_t dst_active[GOLDLEAF_SECTION_VOXELS];
        int32_t dst_scalar[GOLDLEAF_SECTION_VOXELS];
        uint8_t opaque_mask[64];
        const int32_t repl_ids[4] = {10, 20, 30, 40};

        for (int i = 0; i < GOLDLEAF_SECTION_VOXELS; i++) {
            src_ids[i] = payload_size > 0u ? (int32_t)(payload[(size_t)i % payload_size] & 63u) : 0;
        }
        for (int i = 0; i < 64; i++) {
            opaque_mask[i] = (payload_size > 0u) ? (uint8_t)(payload[(size_t)i % payload_size] & 1u) : 0u;
        }

        uint64_t mask = 0ULL;
        (void)gl_antixray_octree_mask64(src_ids, GOLDLEAF_SECTION_VOXELS, 0, &mask);
        int32_t stats_a[3] = {0, 0, 0};
        int32_t stats_s[3] = {0, 0, 0};
        const int32_t assume_opaque = (mode_sel & 1u) ? 1 : 0;
        const int32_t rc_a = gl_antixray_obfuscate_mode2(
            src_ids, dst_active, GOLDLEAF_SECTION_VOXELS, mask,
            opaque_mask, 64, repl_ids, 4, assume_opaque, stats_a
        );
        const int32_t rc_s = gl_antixray_obfuscate_mode2_scalar(
            src_ids, dst_scalar, GOLDLEAF_SECTION_VOXELS, mask,
            opaque_mask, 64, repl_ids, 4, assume_opaque, stats_s
        );
        if (rc_a != rc_s) {
            abort();
        }
        if (rc_a == GL_OK && memcmp(dst_active, dst_scalar, sizeof(dst_active)) != 0) {
            abort();
        }
    } else {
        /* Target 4: Native libdeflate decompress (hostile bytes) + compress round-trip */
        if (gl_deflate_available() != 0 && payload_size <= 8192u) {
            uint8_t decomp_buf[8192];
            uint32_t decomp_len = 0u;
            (void)gl_deflate_decompress(
                payload, (uint32_t)payload_size, decomp_buf, (uint32_t)sizeof(decomp_buf), &decomp_len
            );

            uint8_t comp_buf[16384];
            uint32_t comp_len = 0u;
            const int32_t level = (int32_t)((mode_sel % 9u) + 1u);
            if (gl_deflate_compress(
                    payload, (uint32_t)payload_size, comp_buf, (uint32_t)sizeof(comp_buf), level, &comp_len
                ) == GL_OK) {
                uint32_t round_len = 0u;
                const int32_t rc_rt = gl_deflate_decompress(
                    comp_buf, comp_len, decomp_buf, (uint32_t)sizeof(decomp_buf), &round_len
                );
                if (rc_rt != GL_OK || round_len != (uint32_t)payload_size) {
                    abort();
                }
                if (payload_size > 0u && memcmp(payload, decomp_buf, payload_size) != 0) {
                    abort();
                }
            }
        }
    }

    return 0;
}
