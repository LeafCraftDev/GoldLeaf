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

GL_EXPORT int32_t gl_lca_pack_ordinals_flat_bitpack(
    const int32_t* yzx_ordinals,
    int32_t len,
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
#define GL_ENTITY_SLAB_MAX_CELL_BUCKETS 32768
#define GL_ENTITY_SLAB_MAX_ARCHETYPES 64
#define GL_ENTITY_SLAB_MAX_BEHAVIORS 64
#define GL_ENTITY_SLAB_MAX_PLAYERS 128

#define GL_ENTITY_FLAG_PUSHABLE         1u
#define GL_ENTITY_FLAG_SIMPLE_PUSHABLE  2u
#define GL_ENTITY_FLAG_OVERSIZED        4u
#define GL_ENTITY_FLAG_HAS_BRAIN        8u
#define GL_ENTITY_FLAG_DESPAWN_ELIGIBLE 16u

#define GL_ENTITY_MODE_K1 1
#define GL_ENTITY_MODE_K2 2
#define GL_ENTITY_MODE_K3 4
#define GL_ENTITY_MODE_REGION_HAS_OVERSIZED 8
#define GL_ENTITY_MODE_K3_FILTER_MOBS 16
#define GL_ENTITY_MODE_K5_VOXEL 32

/* Persistent off-heap 2 KiB per-section voxel tile flags (goldleaf-ADR-039 Pillar 4). */
#define GL_VOXEL_SOLID_FULL      0x1u
#define GL_VOXEL_FLUID           0x2u
#define GL_VOXEL_HAZARD_SPECIAL  0x4u
#define GL_VOXEL_NON_EMPTY_COL   0x8u

#define GL_TILE_SUMMARY_ALL_AIR     0x1u
#define GL_TILE_SUMMARY_HAS_FLUID   0x2u
#define GL_TILE_SUMMARY_HAS_SPECIAL 0x4u

#define GL_K5_OUT_FLUID_FREE     0x1u
#define GL_K5_OUT_COLLISION_FREE 0x2u
#define GL_K5_OUT_SPECIAL_FREE   0x4u

#define GL_ASTAR_OK               0
#define GL_ASTAR_NO_PATH          1
#define GL_ASTAR_FALLBACK_SPECIAL 2
#define GL_ASTAR_FALLBACK_BOUNDS  3

#define GL_TILE_MODE_EMPTY             0u
#define GL_TILE_MODE_NIBBLE_2KIB       1u
#define GL_TILE_MODE_LIVE_FLAT_BITPACK 2u
#define GL_TILE_MODE_UNIFORM           3u

typedef struct {
    const uint8_t*  payload_ptr;      /* ActiveSlab FLAT_BITPACK slice (pinned via tryPinForGatherWrite) */
    const uint8_t*  palette_flags;    /* 256 B LUT: palette ordinal -> 4-bit GL_VOXEL_* flags */
    const uint32_t* dirty_entries;    /* Optional off-heap dirty overrides: pos12 | (flags4 << 12) */
    uint16_t        dirty_count;      /* 0 when clean */
    uint16_t        pal_len;          /* palette length (<= 256) */
    uint8_t         flat_bits;        /* 1, 2, 4, or 8 */
    uint8_t         mode;             /* GL_TILE_MODE_* */
    uint8_t         summary_mask;     /* GL_TILE_SUMMARY_* (or uniform 4-bit flag in UNIFORM mode) */
    uint8_t         reserved;
} GlLiveSectionDesc;

typedef struct {
    int32_t origin_sec_x;
    int32_t origin_sec_y;
    int32_t origin_sec_z;
    int32_t dim_x;
    int32_t dim_y;
    int32_t dim_z;
    const uint8_t* const* tile_ptrs;
    const uint8_t* tile_summary_masks;
    const GlLiveSectionDesc* live_descs; /* Optional per-section live descriptors (NULL when unused) */
} GlVoxelGridView;

GL_EXPORT int32_t gl_voxel_astar_walk(
    const GlVoxelGridView* grid,
    int32_t start_x, int32_t start_y, int32_t start_z,
    int32_t goal_x, int32_t goal_y, int32_t goal_z,
    float mob_width, float mob_height, int32_t max_fall,
    int32_t max_nodes, int32_t reach_dist,
    int32_t* out_xyz, int32_t max_out_nodes, int32_t* out_len
);

GL_EXPORT int32_t gl_entity_slab_build_cells(
    const uint8_t* in_buf,
    int32_t cap,
    int32_t n_entities,
    int32_t mode_flags,
    int32_t* out_cell_head,
    int32_t* out_cell_next,
    int32_t* out_bucket_mask
);

GL_EXPORT int32_t gl_entity_slab_eval_k1k2k3_range(
    const uint8_t* in_buf,
    uint8_t* out_buf,
    int32_t cap,
    int32_t n_entities,
    int32_t start_idx,
    int32_t end_idx,
    int32_t n_players,
    int32_t n_archetypes,
    int32_t mode_flags,
    const int32_t* ext_cell_head,
    const int32_t* ext_cell_next,
    uint32_t ext_bucket_mask,
    const GlVoxelGridView* opt_voxel_grid
);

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

/* Track 3: Region-wide open-addressed GlSparseVoxelGrid & Parallel Mob Engine ABI (goldleaf-ADR-041). */
#define GL_SPARSE_KEY_EMPTY         INT64_MIN

#define GL_MOB_FLAG_HOSTILE         (1u << 0)
#define GL_MOB_FLAG_ON_GROUND       (1u << 1)
#define GL_MOB_FLAG_SUN_SENSITIVE   (1u << 2)
#define GL_MOB_FLAG_HAS_GOAL_POS    (1u << 3)

#define GL_MOB_OUT_COMMIT_OK        (1u << 0)
#define GL_MOB_OUT_DEFER_TO_SERIAL  (1u << 1)
#define GL_MOB_OUT_ON_GROUND        (1u << 2)
#define GL_MOB_OUT_ACQUIRED_TARGET  (1u << 3)
#define GL_MOB_OUT_CROSSED_CHUNK    (1u << 4)
#define GL_MOB_OUT_GOAL_UPDATED     (1u << 5)

#define GL_PLAYER_FLAG_TARGETABLE   (1u << 0)

typedef struct {
    const int64_t*           keys;        /* packed (secX, secY, secZ), GL_SPARSE_KEY_EMPTY = empty */
    const GlLiveSectionDesc* descs;       /* parallel descriptors (LIVE_FLAT_BITPACK / UNIFORM / NIBBLE_2KIB) */
    uint32_t                 table_mask;  /* power-of-2 table size - 1 */
    uint32_t                 reserved;
} GlSparseVoxelGrid;

typedef struct {
    double   x, y, z;                     /* 24 B */
    float    vx, vy, vz;                  /* 12 B */
    float    y_rot, x_rot, width, height; /* 16 B */
    float    move_speed, follow_range;    /*  8 B */
    float    goal_x, goal_y, goal_z;      /* 12 B */
    int32_t  entity_id;                   /*  4 B */
    int32_t  no_action_time;              /*  4 B */
    int32_t  wander_cooldown;             /*  4 B */
    uint32_t flags;                       /*  4 B */
    uint32_t rng_seed;                    /*  4 B */
    uint32_t reserved;                    /*  4 B -> total 96 B */
} GlParallelMobIn96;

typedef struct {
    double   out_x, out_y, out_z;                 /* 24 B */
    float    out_vx, out_vy, out_vz;              /* 12 B */
    float    out_y_rot, out_x_rot;                /*  8 B */
    float    out_goal_x, out_goal_y, out_goal_z;  /* 12 B */
    int32_t  out_wander_cooldown;                 /*  4 B */
    int32_t  out_target_player_idx;               /*  4 B */
    uint32_t out_status_flags;                    /*  4 B */
    uint32_t out_rng_seed;                        /*  4 B */
    uint64_t reserved;                            /*  8 B -> total 80 B */
} GlParallelMobOut80;

typedef struct {
    double   x, y, z;                     /* 24 B */
    uint32_t flags;                       /*  4 B (bit 0 = targetable survival/adventure) */
    uint32_t reserved;                    /*  4 B -> total 32 B */
} GlParallelPlayer32;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(GlParallelMobIn96) == 96, "GlParallelMobIn96 must be 96 bytes");
_Static_assert(sizeof(GlParallelMobOut80) == 80, "GlParallelMobOut80 must be 80 bytes");
_Static_assert(sizeof(GlParallelPlayer32) == 32, "GlParallelPlayer32 must be 32 bytes");
#endif

GL_EXPORT int32_t gl_parallel_mob_step_range(
    const GlParallelMobIn96* in_mobs,
    GlParallelMobOut80* out_mobs,
    int32_t start_idx,
    int32_t end_idx,
    const GlParallelPlayer32* players,
    int32_t n_players,
    const GlSparseVoxelGrid* sparse_grid,
    int32_t world_min_y,
    int32_t world_max_y,
    int32_t daytime_sun_flag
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
