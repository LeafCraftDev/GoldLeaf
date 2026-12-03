#ifndef GOLDLEAF_NATIVE_H
#define GOLDLEAF_NATIVE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define GOLDLEAF_NATIVE_ABI_VERSION 1u
#define GOLDLEAF_SECTION_VOXELS 4096

/* Structured error codes (goldleaf-ADR-028 §3.2, S-004). */
#define GL_OK 0
#define GL_ERR_NULL (-1)
#define GL_ERR_INVALID_ARG (-2)
#define GL_ERR_BOUNDS (-3)
#define GL_ERR_OUTPUT_TOO_SMALL (-4)

/* ISA tiers for runtime dispatch and diagnostic override (-Dgoldleaf.native.isa). */
#define GL_ISA_AUTO (-1)
#define GL_ISA_SCALAR 0
#define GL_ISA_AVX2 1

#if defined(_WIN32)
#define GL_EXPORT __declspec(dllexport)
#elif defined(__GNUC__) || defined(__clang__)
#define GL_EXPORT __attribute__((visibility("default")))
#else
#define GL_EXPORT
#endif

#if defined(_MSC_VER)
#include <intrin.h>
#define GL_UNLIKELY(x) (x)
static inline int32_t gl_popcount32(uint32_t v) { return (int32_t)__popcnt(v); }
static inline int32_t gl_popcount64(uint64_t v) { return (int32_t)__popcnt64(v); }
static inline int32_t gl_ctz32(uint32_t v) { unsigned long idx = 0; return _BitScanForward(&idx, v) ? (int32_t)idx : 32; }
static inline int32_t gl_ctz64(uint64_t v) { unsigned long idx = 0; return _BitScanForward64(&idx, v) ? (int32_t)idx : 64; }
#else
#define GL_UNLIKELY(x) __builtin_expect((x), 0)
static inline int32_t gl_popcount32(uint32_t v) { return (int32_t)__builtin_popcount(v); }
static inline int32_t gl_popcount64(uint64_t v) { return (int32_t)__builtin_popcountll((unsigned long long)v); }
static inline int32_t gl_ctz32(uint32_t v) { return v == 0u ? 32 : (int32_t)__builtin_ctz(v); }
static inline int32_t gl_ctz64(uint64_t v) { return v == 0ULL ? 64 : (int32_t)__builtin_ctzll((unsigned long long)v); }
#endif

GL_EXPORT uint32_t goldleaf_native_abi_version(void);
GL_EXPORT int32_t goldleaf_native_active_isa(void);
GL_EXPORT int32_t goldleaf_native_set_isa_override(int32_t isa);

GL_EXPORT int32_t gl_antixray_octree_mask64(
    const int32_t* block_ids,
    int32_t len,
    int32_t air_id,
    uint64_t* out_mask
);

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
);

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
);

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
);

GL_EXPORT int32_t gl_lca_unpack_flat_ordinals(
    const uint8_t* flat_payload,
    int32_t payload_len,
    int32_t flat_bits,
    int32_t pal_len,
    int32_t* out_yzx,
    int32_t out_len
);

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
);

GL_EXPORT int32_t gl_light_compute_chunk(
    const uint8_t* voxel_info,
    int32_t active_secs,
    int32_t has_blk,
    uint8_t* scratch_light_grid,
    int32_t scratch_len,
    uint8_t* out_sky_nibbles,
    uint8_t* out_blk_nibbles,
    uint8_t* out_sec_flags
);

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
);

/* Persistent 4096B/64B DMA EntityComputeSlab fused K1+K2+K3 kernel (goldleaf-ADR-027/028). */
#define GL_ENTITY_SLAB_CELL_BUCKETS 4096
#define GL_ENTITY_SLAB_MAX_ARCHETYPES 64
#define GL_ENTITY_SLAB_MAX_BEHAVIORS 64
#define GL_ENTITY_SLAB_MAX_PLAYERS 128

#define GL_ENTITY_FLAG_PUSHABLE        1u
#define GL_ENTITY_FLAG_SIMPLE_PUSHABLE 2u
#define GL_ENTITY_FLAG_OVERSIZED       4u
#define GL_ENTITY_FLAG_HAS_BRAIN       8u

#define GL_ENTITY_MODE_K1 1
#define GL_ENTITY_MODE_K2 2
#define GL_ENTITY_MODE_K3 4
#define GL_ENTITY_MODE_REGION_HAS_OVERSIZED 8

GL_EXPORT int32_t gl_entity_slab_eval_k1k2k3(
    const uint8_t* in_buf,
    uint8_t* out_buf,
    int32_t cap,
    int32_t n_entities,
    int32_t n_players,
    int32_t n_archetypes,
    int32_t mode_flags
);

/* Tier-2 Hybrid K4 INT8 MLP batch/single evaluator (goldleaf-ADR-035 §2.4).
 * Matches Python QuantizedMLP.forward_int8 and OpenCL k4_int8_mlp bit-for-bit.
 * out_logits (n * d_out int32) and/or out_packed (n int32) may be NULL if unused. */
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
);

/* Batched exact vanilla ServerEntity position/rotation delta evaluation (goldleaf-ADR-028/035).
 * Input: count * 64-byte GlTrackerEntity64 records; output: count bytes of bitmask flags
 * (bit 0 = posChanged >= 7.62939453125E-6, bit 1 = rotChanged >= 1, bit 2 = headRotChanged >= 1). */
GL_EXPORT int32_t gl_entity_tracker_eval_batch(
    const uint8_t* in_records64,
    uint8_t* out_flags,
    int32_t count
);

/* Internal scalar / AVX2 implementations wired by goldleaf_native_core.c. */
int32_t gl_antixray_octree_mask64_scalar(const int32_t* block_ids, int32_t len, int32_t air_id, uint64_t* out_mask);
int32_t gl_antixray_obfuscate_mode1_scalar(
    const int32_t* src_ids, int32_t* dst_ids, int32_t len, uint64_t octree_mask64,
    const uint8_t* hidden_ore_mask, int32_t hidden_ore_mask_len,
    const uint8_t* opaque_mask, int32_t opaque_mask_len,
    int32_t replacement_id, int32_t assume_boundary_opaque, int32_t* out_stats3);
int32_t gl_antixray_obfuscate_mode2_scalar(
    const int32_t* src_ids, int32_t* dst_ids, int32_t len, uint64_t octree_mask64,
    const uint8_t* opaque_mask, int32_t opaque_mask_len,
    const int32_t* replacement_ids, int32_t replacement_len,
    int32_t assume_boundary_opaque, int32_t* out_stats3);
int32_t gl_lca_encode_flat_bitpack_scalar(
    const int64_t* storage_raw, int32_t storage_raw_len, int32_t storage_bits, int32_t flat_bits,
    int32_t pal_len, const int32_t* yzx_to_octant6, int32_t yzx_lut_len,
    uint8_t* out_buf, int32_t out_offset, int32_t out_buf_len, uint64_t* out_octree_mask64);
int32_t gl_lca_unpack_flat_ordinals_scalar(
    const uint8_t* flat_payload, int32_t payload_len, int32_t flat_bits, int32_t pal_len,
    int32_t* out_yzx, int32_t out_len);

#if defined(__x86_64__) || defined(_M_X64)
int32_t gl_antixray_octree_mask64_avx2(const int32_t* block_ids, int32_t len, int32_t air_id, uint64_t* out_mask);
int32_t gl_antixray_obfuscate_mode1_avx2(
    const int32_t* src_ids, int32_t* dst_ids, int32_t len, uint64_t octree_mask64,
    const uint8_t* hidden_ore_mask, int32_t hidden_ore_mask_len,
    const uint8_t* opaque_mask, int32_t opaque_mask_len,
    int32_t replacement_id, int32_t assume_boundary_opaque, int32_t* out_stats3);
int32_t gl_antixray_obfuscate_mode2_avx2(
    const int32_t* src_ids, int32_t* dst_ids, int32_t len, uint64_t octree_mask64,
    const uint8_t* opaque_mask, int32_t opaque_mask_len,
    const int32_t* replacement_ids, int32_t replacement_len,
    int32_t assume_boundary_opaque, int32_t* out_stats3);
int32_t gl_lca_encode_flat_bitpack_avx2(
    const int64_t* storage_raw, int32_t storage_raw_len, int32_t storage_bits, int32_t flat_bits,
    int32_t pal_len, const int32_t* yzx_to_octant6, int32_t yzx_lut_len,
    uint8_t* out_buf, int32_t out_offset, int32_t out_buf_len, uint64_t* out_octree_mask64);
int32_t gl_lca_unpack_flat_ordinals_avx2(
    const uint8_t* flat_payload, int32_t payload_len, int32_t flat_bits, int32_t pal_len,
    int32_t* out_yzx, int32_t out_len);
#endif

#ifdef __cplusplus
}
#endif

#endif /* GOLDLEAF_NATIVE_H */
