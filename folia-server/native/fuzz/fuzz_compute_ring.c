/*
 * OSS-Fuzz / libFuzzer C11 harness for GoldLeaf native compute ring & worldgen/light kernels:
 *   - gl_compute_ring_submit (malformed masks, ABI versions, opcodes, bounds, null pointers)
 *   - gl_light_compute_chunk (arbitrary voxel opacity/emission grids & section counts)
 *   - gl_ore_rasterize_veins_batch (hostile vein coordinates, radii, and output capacities)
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

    const uint8_t op = data[0] % 3u;
    const uint8_t p1 = data[1];
    const uint8_t p2 = data[2];
    const uint8_t p3 = data[3];
    const uint32_t w0 = read_u32_le(data + 4);
    const uint32_t w1 = read_u32_le(data + 8);
    const uint32_t w2 = read_u32_le(data + 12);
    const uint8_t* payload = data + 16u;
    const size_t payload_size = size - 16u;

    if (op == 0u) {
        /* Target 1: GlComputeRing validation & dispatch (safe pointers, hostile fields/opcodes) */
        GlComputeSqe sqes[16];
        GlComputeCqe cqes[16];
        memset(sqes, 0, sizeof(sqes));
        memset(cqes, 0, sizeof(cqes));

        const uint32_t valid_masks[4] = {1u, 3u, 7u, 15u};
        const uint32_t sq_mask = (p1 & 1u) ? valid_masks[p1 & 3u] : (w0 & 0xFFFFu);
        const uint32_t cq_mask = (p1 & 2u) ? valid_masks[(p1 >> 2) & 3u] : (w1 & 0xFFFFu);

        GlComputeRing ring;
        memset(&ring, 0, sizeof(ring));
        ring.sq_entries_ptr = (p2 & 1u) ? (uint64_t)(uintptr_t)sqes : 0ULL;
        ring.cq_entries_ptr = (p2 & 2u) ? (uint64_t)(uintptr_t)cqes : 0ULL;
        ring.sq_mask = (sq_mask <= 15u) ? sq_mask : (sq_mask | 1u); /* Exercise invalid non-pow2 masks safely */
        ring.cq_mask = (cq_mask <= 15u) ? cq_mask : (cq_mask | 1u);
        ring.sq_head = w0 & 31u;
        ring.cq_head = w1 & 31u;
        ring.cq_tail = ring.cq_head + (p3 & 7u);
        ring.abi_version = (p2 & 4u) ? GOLDLEAF_NATIVE_ABI_VERSION : (w2 & 7u);
        ring.flags = (uint32_t)(p2 >> 4);

        /* Populate SQEs with valid/invalid opcodes and null pointers so bounds/null guards run safely */
        const uint32_t batch = (uint32_t)(p3 & 7u);
        for (uint32_t i = 0; i < 16u; i++) {
            const uint8_t b = payload_size > 0u ? payload[i % payload_size] : 0u;
            sqes[i].opcode = (uint16_t)(b & 0x0Fu);
            sqes[i].flags = (uint16_t)(b >> 4);
            sqes[i].item_count = (uint32_t)b;
            sqes[i].user_data = (uint64_t)(0x1000u + i);
            /* Keep off-heap pointers NULL so non-NOP opcodes test fail-closed null/invalid-arg checks */
            sqes[i].input_ptr = 0ULL;
            sqes[i].output_ptr = 0ULL;
            sqes[i].aux_ptr = 0ULL;
            sqes[i].desc_table_ptr = 0ULL;
            sqes[i].param0 = (uint64_t)w0 | ((uint64_t)w1 << 32);
            sqes[i].param1 = (uint64_t)w2;
        }

        /* Prevent ring from indexing past sqes[16]/cqes[16] if mask is power-of-two > 15 */
        if (ring.sq_mask > 15u && ((ring.sq_mask + 1u) & ring.sq_mask) == 0u) {
            ring.sq_mask = 15u;
        }
        if (ring.cq_mask > 15u && ((ring.cq_mask + 1u) & ring.cq_mask) == 0u) {
            ring.cq_mask = 15u;
        }
        (void)gl_compute_ring_submit(&ring, ring.sq_head + batch);
    } else if (op == 1u) {
        /* Target 2: Chunk sky/block light propagation */
        const int32_t active_secs = (p1 & 128u) ? ((int32_t)(p1 & 3u) + 1) : (int32_t)(int8_t)p1;
        const int32_t alloc_secs = (active_secs > 0 && active_secs <= 4) ? active_secs : 4;
        const int32_t voxels = alloc_secs * GOLDLEAF_SECTION_VOXELS;

        uint8_t* voxel_info = (uint8_t*)calloc((size_t)voxels, 1u);
        uint8_t* scratch = (uint8_t*)calloc((size_t)voxels, 1u);
        uint8_t* sky_nib = (uint8_t*)calloc((size_t)(alloc_secs * 2048), 1u);
        uint8_t* blk_nib = (uint8_t*)calloc((size_t)(alloc_secs * 2048), 1u);
        uint8_t sec_flags[64];
        memset(sec_flags, 0, sizeof(sec_flags));

        if (voxel_info && scratch && sky_nib && blk_nib) {
            for (int32_t i = 0; i < voxels && payload_size > 0u; i++) {
                voxel_info[i] = payload[(size_t)i % payload_size];
            }
            const int32_t has_blk = (p2 & 1u) ? 1 : 0;
            const int32_t scratch_len = (p2 & 2u) ? voxels : (voxels / 2);
            (void)gl_light_compute_chunk(
                voxel_info,
                active_secs > 4 ? 4 : active_secs,
                has_blk,
                scratch,
                scratch_len,
                sky_nib,
                (p2 & 4u) ? blk_nib : NULL,
                sec_flags
            );
        }
        free(voxel_info);
        free(scratch);
        free(sky_nib);
        free(blk_nib);
    } else {
        /* Target 3: Ore vein batch rasterizer */
        const int32_t vein_count = (int32_t)(p1 % 8u);
        int32_t vein_meta4[8 * 4];
        float vein_rel6[8 * 6];
        uint64_t vein_seeds2[8 * 2];
        int32_t out_slices2[8 * 2];
        uint32_t out_voxels[1024];
        int32_t out_total = 0;

        memset(vein_meta4, 0, sizeof(vein_meta4));
        memset(vein_rel6, 0, sizeof(vein_rel6));
        memset(vein_seeds2, 0, sizeof(vein_seeds2));
        memset(out_slices2, 0, sizeof(out_slices2));
        memset(out_voxels, 0, sizeof(out_voxels));

        for (int32_t v = 0; v < vein_count; v++) {
            const uint8_t b = payload_size > 0u ? payload[(size_t)v % payload_size] : 1u;
            vein_meta4[v * 4 + 0] = (int32_t)(b & 31u);
            vein_meta4[v * 4 + 1] = (int32_t)((b >> 2) & 31u);
            vein_meta4[v * 4 + 2] = (int32_t)(int8_t)p2;
            vein_meta4[v * 4 + 3] = (int32_t)((b & 15u) + 1u);
            for (int k = 0; k < 6; k++) {
                const uint8_t bk = payload_size > 0u ? payload[(size_t)(v * 6 + k) % payload_size] : 0u;
                vein_rel6[v * 6 + k] = (float)((int32_t)bk - 128) * 0.25f;
            }
            vein_seeds2[v * 2 + 0] = (uint64_t)w0 ^ ((uint64_t)v * 0x9E3779B97F4A7C15ULL);
            vein_seeds2[v * 2 + 1] = (uint64_t)w1 ^ ((uint64_t)w2 << 32);
        }

        const int32_t out_max = (p3 & 1u) ? 1024 : (int32_t)(p3 & 63u);
        (void)gl_ore_rasterize_veins_batch(
            vein_meta4,
            vein_rel6,
            vein_seeds2,
            vein_count,
            0,
            0,
            -64,
            320,
            out_slices2,
            out_voxels,
            out_max,
            &out_total
        );
    }

    return 0;
}
