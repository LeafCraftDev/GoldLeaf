#ifndef GOLDLEAF_NATIVE_H
#define GOLDLEAF_NATIVE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define GOLDLEAF_NATIVE_ABI_VERSION 5u
#define GOLDLEAF_SECTION_VOXELS 4096

/* Structured error codes (goldleaf-ADR-028 §3.2, S-004). */
#define GL_OK 0
#define GL_ERR_NULL (-1)
#define GL_ERR_INVALID_ARG (-2)
#define GL_ERR_BOUNDS (-3)
#define GL_ERR_OUTPUT_TOO_SMALL (-4)
#define GL_ERR_UNAVAILABLE (-5)
#define GL_ERR_CORRUPT (-6)

/* ISA tiers for runtime dispatch and diagnostic override (-Dgoldleaf.native.isa). */
#define GL_ISA_AUTO (-1)
#define GL_ISA_SCALAR 0
#define GL_ISA_AVX2 1
#define GL_ISA_NEON 2
#define GL_ISA_NEON_DOTPROD 3
#define GL_ISA_AVX512 4
#define GL_ISA_AVX512_VNNI 5

/* Targeted dense INT8 accelerator capabilities (goldleaf-ADR-035 §2.4). */
#define GL_INT8_CAP_SCALAR      (1u << 0)
#define GL_INT8_CAP_AVX2        (1u << 1)
#define GL_INT8_CAP_AVX512      (1u << 2)
#define GL_INT8_CAP_AVX512_VNNI (1u << 3)
#define GL_INT8_CAP_NEON        (1u << 4)
#define GL_INT8_CAP_NEON_SDOT   (1u << 5)
#define GL_INT8_CAP_XDNA_XRT    (1u << 6)
#define GL_INT8_CAP_INTEL_NPU   (1u << 7)
#define GL_INT8_CAP_COREML      (1u << 8)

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
GL_EXPORT uint32_t gl_int8_accel_probe(void);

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

#define GL_TILE_MODE_EMPTY                0u
#define GL_TILE_MODE_NIBBLE_2KIB          1u
#define GL_TILE_MODE_LIVE_FLAT_BITPACK    2u
#define GL_TILE_MODE_UNIFORM              3u
#define GL_TILE_MODE_LIVE_DELTA_ROARING   4u

/* Unified 8-byte OffHeapDirtyOverlay slot layout (goldleaf-ADR-045 §3.1). */
#define GL_DIRTY64_POS_SHIFT         48u
#define GL_DIRTY64_FLAGS_SHIFT       44u
#define GL_DIRTY64_LIGHT_SHIFT       36u
#define GL_DIRTY64_COND_OPAQUE_BIT   (1ULL << 35)
#define GL_DIRTY64_STATE_MASK        0xFFFFFFFFULL

typedef struct {
    const uint8_t*  payload_ptr;      /* ActiveSlab FLAT_BITPACK or DELTA_ROARING slice (RAII pinned) */
    const uint8_t*  palette_flags;    /* 256 B LUT (FLAT_BITPACK) or GlDeltaRoaringAuxHeader* (DELTA_ROARING) */
    const uint64_t* dirty_entries;    /* Optional 8-byte pooled OffHeapDirtyOverlay entries (GL_DIRTY64_*) */
    uint16_t        dirty_slot_cap;   /* 0 when clean; active count when linear; power-of-two cap when hash */
    uint16_t        pal_len;          /* palette length (<= 256) */
    uint8_t         flat_bits;        /* 1, 2, 4, or 8 (FLAT_BITPACK); curve_id 0..3 (DELTA_ROARING) */
    uint8_t         mode;             /* GL_TILE_MODE_* */
    uint8_t         summary_mask;     /* GL_TILE_SUMMARY_* (or uniform 4-bit flag in UNIFORM mode) */
    uint8_t         dirty_is_linear;  /* 1 = linear [0..dirty_slot_cap); 0 = Fibonacci open-addressed hash */
} GlLiveSectionDesc;

/* Off-heap auxiliary header for GL_TILE_MODE_LIVE_DELTA_ROARING (pointed to by
 * GlLiveSectionDesc.palette_flags). palette_flags[256] starts at byte offset 0, followed
 * immediately at offset 256 by octree/curve metadata and at offset 272 by
 * uint32_t diff_entries[diff_container_count]:
 *   bits [0..14]  = container byte offset in payload (& 0x7FFF)
 *   bits [16..23] = palette ordinal (1..255)
 *   bits [24..27] = pre-resolved 4-bit GL_VOXEL_* flags (guaranteed != palette_flags[0] & 0x0F). */
typedef struct {
    uint8_t  palette_flags[256];      /* offset 0:   palette ordinal -> 4-bit GL_VOXEL_* flags */
    uint64_t octree_mask64;           /* offset 256: H3 64-octant occupancy mask */
    uint32_t payload_len;             /* offset 264: byte length of DELTA_ROARING payload */
    uint16_t diff_container_count;    /* offset 268: count of minority containers differing from majority (<= 255) */
    uint8_t  curve_id;                /* offset 270: 0=YZX, 1=H3, 2=Y_H2, 3=XZY */
    uint8_t  active_slab_mask4;       /* offset 271: 4-bit active Y-slab mask for YZX/Y_H2 */
} GlDeltaRoaringAuxHeader;

GL_EXPORT int32_t gl_sample_live_desc_batch(
    const GlLiveSectionDesc* desc,
    uint8_t* out_flags4096
);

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

/* Batched parallel kinematic entity stepping (ItemEntity, ExperienceOrb, in-ground AbstractArrow)
 * sharing the RAII-pinned GlSparseVoxelGrid (goldleaf-ADR-041). */
#define GL_KIN_KIND_ITEM            1u
#define GL_KIN_KIND_XP_ORB          2u
#define GL_KIN_KIND_ARROW_IN_GROUND 3u

#define GL_KIN_FLAG_ON_GROUND       (1u << 0)
#define GL_KIN_FLAG_STATIONARY_ITEM (1u << 1)

#define GL_KIN_OUT_COMMIT_OK        (1u << 0)
#define GL_KIN_OUT_DEFER_TO_SERIAL  (1u << 1)
#define GL_KIN_OUT_ON_GROUND        (1u << 2)
#define GL_KIN_OUT_VERTICAL_BELOW   (1u << 3)
#define GL_KIN_OUT_CROSSED_CHUNK    (1u << 4)

typedef struct {
    double   x, y, z;          /* 24 B */
    float    vx, vy, vz;       /* 12 B */
    float    width, height;    /*  8 B */
    float    gravity;          /*  4 B (0.04 item, 0.03 xp orb, 0.0 in-ground arrow) */
    float    air_drag;         /*  4 B (0.98f) */
    uint32_t kind;             /*  4 B (GL_KIN_KIND_*) */
    uint32_t flags;            /*  4 B (GL_KIN_FLAG_*) */
    uint32_t reserved;         /*  4 B -> total 64 B */
} GlParallelKinematicIn64;

typedef struct {
    double   out_x, out_y, out_z;    /* 24 B */
    float    out_vx, out_vy, out_vz; /* 12 B */
    uint32_t out_status_flags;       /*  4 B */
    uint32_t reserved0;              /*  4 B */
    uint32_t reserved1;              /*  4 B -> total 48 B */
} GlParallelKinematicOut48;

typedef struct {
    int32_t start_x, start_y, start_z;  /* 12 B */
    int32_t goal_x, goal_y, goal_z;     /* 12 B */
    float   mob_width, mob_height;      /*  8 B */
    int32_t max_fall;                   /*  4 B */
    int32_t max_nodes;                  /*  4 B */
    int32_t reach_dist;                 /*  4 B */
    int32_t max_out_nodes;              /*  4 B -> total 48 B */
} GlSparsePathReq48;

typedef struct {
    int32_t status;                     /*  4 B (GL_ASTAR_*) */
    int32_t path_len;                   /*  4 B -> total 8 B */
} GlSparsePathRes8;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(GlLiveSectionDesc) == 32, "GlLiveSectionDesc must be 32 bytes");
_Static_assert(sizeof(GlDeltaRoaringAuxHeader) == 272, "GlDeltaRoaringAuxHeader must be 272 bytes");
_Static_assert(sizeof(GlParallelMobIn96) == 96, "GlParallelMobIn96 must be 96 bytes");
_Static_assert(sizeof(GlParallelMobOut80) == 80, "GlParallelMobOut80 must be 80 bytes");
_Static_assert(sizeof(GlParallelPlayer32) == 32, "GlParallelPlayer32 must be 32 bytes");
_Static_assert(sizeof(GlParallelKinematicIn64) == 64, "GlParallelKinematicIn64 must be 64 bytes");
_Static_assert(sizeof(GlParallelKinematicOut48) == 48, "GlParallelKinematicOut48 must be 48 bytes");
_Static_assert(sizeof(GlSparsePathReq48) == 48, "GlSparsePathReq48 must be 48 bytes");
_Static_assert(sizeof(GlSparsePathRes8) == 8, "GlSparsePathRes8 must be 8 bytes");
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

GL_EXPORT int32_t gl_parallel_kinematic_step_range(
    const GlParallelKinematicIn64* in_entities,
    GlParallelKinematicOut48* out_entities,
    int32_t start_idx,
    int32_t end_idx,
    const GlParallelPlayer32* players,
    int32_t n_players,
    const GlSparseVoxelGrid* sparse_grid,
    int32_t world_min_y,
    int32_t world_max_y
);

GL_EXPORT int32_t gl_sparse_voxel_astar_walk_range(
    const GlSparseVoxelGrid* sparse_grid,
    int32_t world_min_y,
    int32_t world_max_y,
    const GlSparsePathReq48* reqs,
    GlSparsePathRes8* results,
    int32_t* out_xyz_pool,
    int32_t stride_nodes,
    int32_t start_idx,
    int32_t end_idx
);

/* Native libdeflate zlib acceleration (goldleaf-ADR-031, S-002, S-004). */
GL_EXPORT int32_t gl_deflate_available(void);
GL_EXPORT uint32_t gl_deflate_compress_bound(uint32_t src_len, int32_t level);
GL_EXPORT int32_t gl_deflate_compress(
    const uint8_t* src,
    uint32_t src_len,
    uint8_t* dst,
    uint32_t dst_cap,
    int32_t level,
    uint32_t* out_len
);
GL_EXPORT int32_t gl_deflate_decompress(
    const uint8_t* src,
    uint32_t src_len,
    uint8_t* dst,
    uint32_t dst_cap,
    uint32_t* out_len
);

/* Single-pass direct off-heap chunk section MC 26.3 wire encoder (goldleaf-ADR-045 ZCR-05). */
#define GL_WIRE_SEC_UNIFORM          0u
#define GL_WIRE_SEC_FLAT_BITPACK     1u
#define GL_WIRE_SEC_DELTA_ROARING    2u
#define GL_WIRE_SEC_HOT_LONGS        3u  /* Off-heap staged SimpleBitStorage longs; never a Java heap pointer */

#define GL_WIRE_AX_NONE              0u
#define GL_WIRE_AX_MODE1             1u
#define GL_WIRE_AX_MODE2             2u

#define GL_WIRE_AX_FLAG_ASSUME_BOUNDARY_OPAQUE  (1u << 0)
#define GL_WIRE_AX_FLAG_USE_BORDER_HALO_192     (1u << 1)

/* Naturally aligned descending-size layout (0 implicit padding, 2 x 64 B cache lines). */
typedef struct {
    const uint8_t*  payload_ptr;        /* [0]   ActiveSlab slice (FLAT/DR) or off-heap staged longs (HOT_LONGS); NULL if UNIFORM */
    const int32_t*  palette_ids;        /* [8]   Native runtime state IDs (len == pal_len); NULL if UNIFORM/GLOBAL */
    const void*     dr_aux_ptr;         /* [16]  int16_t container_offsets[pal_len - 1] (DELTA_ROARING only) */
    const uint64_t* dirty_entries;      /* [24]  OffHeapDirtyOverlay* (NULL if clean) */
    const uint8_t*  biome_bytes_ptr;    /* [32]  Per-worker off-heap staged MC 26.3 biome container bytes */
    const uint8_t*  ax_hidden_ore_mask; /* [40]  Optional Anti-Xray hidden-ore bitmask */
    const uint8_t*  ax_opaque_mask;     /* [48]  Optional Anti-Xray opaque bitmask */
    const int32_t*  ax_repl_ids;        /* [56]  Replacement state ID(s) for Mode 1 (len 1) or Mode 2 (len ax_repl_len) */
    uint64_t        octree_mask64;      /* [64]  H3 64-octant occupancy mask (Anti-Xray Mode 1/2 & DELTA_ROARING) */
    const uint64_t* ax_border_halo_ptr; /* [72]  Optional 6-face neighbor opacity halo (192 B = 24 x uint64_t; NULL if unused) */
    uint32_t        payload_len;        /* [80]  Byte length of payload_ptr */
    uint32_t        dirty_slot_cap;     /* [84]  Active count (linear) or power-of-2 capacity (hash) */
    int32_t         uniform_state_id;   /* [88]  Global BlockState ID when mode == GL_WIRE_SEC_UNIFORM */
    int32_t         ax_hidden_mask_len; /* [92]  Length of ax_hidden_ore_mask */
    int32_t         ax_opaque_mask_len; /* [96]  Length of ax_opaque_mask */
    int32_t         ax_repl_len;        /* [100] Length of ax_repl_ids */
    uint32_t        global_bits;        /* [104] Global palette bits-per-entry (e.g., 15) */
    uint32_t        ax_flags;           /* [108] GL_WIRE_AX_FLAG_* */
    uint16_t        non_empty_count;    /* [112] Vanilla section nonEmptyBlockCount */
    uint16_t        fluid_count;        /* [114] Vanilla section fluidCount */
    uint16_t        pal_len;            /* [116] Palette entry count (<= 256 for indirect; 0 for global) */
    uint16_t        biome_len;          /* [118] Byte length of biome_bytes_ptr */
    uint8_t         mode;               /* [120] GL_WIRE_SEC_* */
    uint8_t         bits_or_curve;      /* [121] FLAT/HOT: bits-per-entry (1..12,globalBits); DR: curve_id (0..3) */
    uint8_t         dirty_is_linear;    /* [122] 1 = linear scan [0..dirty_slot_cap), 0 = hash scan [0..dirty_slot_cap) */
    uint8_t         antixray_mode;      /* [123] GL_WIRE_AX_* */
    uint8_t         reserved[4];        /* [124] Explicit zero padding to 128 B */
} GlWireSectionDesc;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L && defined(UINTPTR_MAX) && UINTPTR_MAX == UINT64_MAX
_Static_assert(sizeof(GlWireSectionDesc) == 128, "GlWireSectionDesc must be 128 bytes on 64-bit targets (goldleaf-ADR-028)");
#endif

/* Bound as a STANDARD (non-critical) FFM downcall in GoldLeafNativeBridge to prevent JVM GC safepoint stalls. */
GL_EXPORT int32_t gl_lca_encode_chunk_sections_direct(
    const GlWireSectionDesc* sections,
    int32_t                  section_count,
    uint8_t*                 out_buf,
    uint32_t                 out_cap,
    uint32_t*                out_written
);

/* Unified io_uring-style off-heap SQ/CQ Native Compute Ring ABI (goldleaf-ADR-049 TICKLESS-05..07). */
#define GL_OP_NOP                     0x00u
#define GL_OP_MOB_STEP                0x01u
#define GL_OP_KINEMATIC_STEP          0x02u
#define GL_OP_VOXEL_ASTAR             0x03u
#define GL_OP_TRACKER_DELTA           0x04u
#define GL_OP_K4_INT8_INFER           0x05u

#define GL_SQE_FLAG_NONE              0x0000u
#define GL_SQE_FLAG_SLAB_K1K2K3       (1u << 0)  /* GL_OP_KINEMATIC_STEP: dispatch gl_entity_slab_eval_k1k2k3_range */
#define GL_SQE_FLAG_SLAB_BUILD_CELLS  (1u << 1)  /* GL_OP_KINEMATIC_STEP: dispatch gl_entity_slab_build_cells */
#define GL_SQE_FLAG_SINGLE_GRID_ASTAR (1u << 2)  /* GL_OP_VOXEL_ASTAR: dispatch single-query gl_voxel_astar_walk */

#define GL_RING_FLAG_NONE             0x00000000u
#define GL_RING_FLAG_SINGLE_PRODUCER  (1u << 0)  /* Strictly thread-confined producer (F-001, DSN-1) */
#define GL_RING_FLAG_STOP_ON_ERROR    (1u << 1)  /* Abort remaining SQEs in batch on first negative status */

/* 64-byte cache-line-aligned Submission Queue Entry (TICKLESS-05). */
typedef struct {
    uint16_t opcode;          /* [0]  GL_OP_* */
    uint16_t flags;           /* [2]  GL_SQE_FLAG_* */
    uint32_t item_count;      /* [4]  Logical item count for telemetry / batch ops */
    uint64_t user_data;       /* [8]  Caller correlation tag echoed in GlComputeCqe */
    uint64_t input_ptr;       /* [16] Off-heap input buffer pointer */
    uint64_t output_ptr;      /* [24] Off-heap output buffer pointer */
    uint64_t aux_ptr;         /* [32] Auxiliary buffer / GlSlabEvalAux48* / players* / out_xyz* */
    uint64_t desc_table_ptr;  /* [40] GlSparseVoxelGrid* / GlVoxelGridView* / GlK4ModelDesc80* */
    uint64_t param0;          /* [48] Packed opcode-specific parameters */
    uint64_t param1;          /* [56] Packed opcode-specific parameters */
} GlComputeSqe;

/* 16-byte Completion Queue Entry (TICKLESS-05). */
typedef struct {
    uint64_t user_data;       /* [0]  Echoed from GlComputeSqe.user_data */
    int32_t  status;          /* [8]  GL_OK (0), opcode status (>0), or negative GL_ERR_* */
    uint32_t result_count;    /* [12] Processed item count or path length */
} GlComputeCqe;

/* 64-byte cache-line-aligned Ring Control Header (TICKLESS-05, DSN-1). */
typedef struct {
    uint64_t sq_entries_ptr;  /* [0]  GlComputeSqe* (capacity = sq_mask + 1) */
    uint64_t cq_entries_ptr;  /* [8]  GlComputeCqe* (capacity = cq_mask + 1) */
    uint32_t sq_mask;         /* [16] Power-of-two SQ capacity - 1 */
    uint32_t cq_mask;         /* [20] Power-of-two CQ capacity - 1 */
    uint32_t sq_head;         /* [24] Native consumer cursor (monotonic uint32_t, release/acquire) */
    uint32_t sq_tail;         /* [28] Java producer cursor (monotonic uint32_t, release/acquire) */
    uint32_t cq_head;         /* [32] Java consumer cursor (monotonic uint32_t, release/acquire) */
    uint32_t cq_tail;         /* [36] Native producer cursor (monotonic uint32_t, release/acquire) */
    uint32_t abi_version;     /* [40] Must equal GOLDLEAF_NATIVE_ABI_VERSION (3u) */
    uint32_t flags;           /* [44] GL_RING_FLAG_* */
    uint64_t submitted_total; /* [48] Cumulative SQEs executed */
    uint64_t failed_total;    /* [56] Cumulative SQEs returning status < 0 */
} GlComputeRing;

/* 48-byte auxiliary descriptor for GL_OP_KINEMATIC_STEP slab K1/K2/K3/K5 & build_cells modes. */
typedef struct {
    uint64_t ext_cell_head_ptr;   /* [0]  int32_t* (nullable for single-slice eval) */
    uint64_t ext_cell_next_ptr;   /* [8]  int32_t* (nullable for single-slice eval) */
    uint64_t out_bucket_mask_ptr; /* [16] int32_t* (used by GL_SQE_FLAG_SLAB_BUILD_CELLS) */
    int32_t  cap;                 /* [24] Slab entity capacity */
    int32_t  n_entities;          /* [28] Active entity count */
    int32_t  n_players;           /* [32] Active player count */
    int32_t  n_archetypes;        /* [36] Behavior archetype count */
    int32_t  mode_flags;          /* [40] Packed EntityComputeSlab mode flags */
    uint32_t ext_bucket_mask;     /* [44] External cell hash bucket mask */
} GlSlabEvalAux48;

/* 80-byte persistent off-heap model descriptor for GL_OP_K4_INT8_INFER. */
typedef struct {
    uint64_t w1_ptr;              /* [0]  const int8_t* */
    uint64_t b1_ptr;              /* [8]  const int32_t* */
    uint64_t w2_ptr;              /* [16] const int8_t* */
    uint64_t b2_ptr;              /* [24] const int32_t* */
    uint64_t w3_ptr;              /* [32] const int8_t* */
    uint64_t b3_ptr;              /* [40] const int32_t* */
    int32_t  d_in;                /* [48] Input feature width */
    int32_t  h1;                  /* [52] Hidden layer 1 width */
    int32_t  h2;                  /* [56] Hidden layer 2 width */
    int32_t  d_out;               /* [60] Output logit count */
    int32_t  m1;                  /* [64] Layer 1 requantization multiplier */
    int32_t  sh1;                 /* [68] Layer 1 requantization shift */
    int32_t  m2;                  /* [72] Layer 2 requantization multiplier */
    int32_t  sh2;                 /* [76] Layer 2 requantization shift */
} GlK4ModelDesc80;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(GlComputeSqe) == 64, "GlComputeSqe must be 64 bytes (goldleaf-ADR-049 TICKLESS-05)");
_Static_assert(sizeof(GlComputeCqe) == 16, "GlComputeCqe must be 16 bytes (goldleaf-ADR-049 TICKLESS-05)");
_Static_assert(sizeof(GlComputeRing) == 64, "GlComputeRing must be 64 bytes (goldleaf-ADR-049 TICKLESS-05)");
_Static_assert(sizeof(GlSlabEvalAux48) == 48, "GlSlabEvalAux48 must be 48 bytes (goldleaf-ADR-049 TICKLESS-05)");
_Static_assert(sizeof(GlK4ModelDesc80) == 80, "GlK4ModelDesc80 must be 80 bytes (goldleaf-ADR-049 TICKLESS-05)");
#endif

/* Single non-critical FFM doorbell submitting [ring->sq_head, sq_tail) (goldleaf-ADR-049 TICKLESS-05). */
GL_EXPORT int32_t gl_compute_ring_submit(
    GlComputeRing* ring,
    uint32_t       sq_tail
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
int32_t gl_entity_k4_mlp_eval_batch_avx2(
    const int8_t* x_in, const int8_t* w1, const int32_t* b1,
    const int8_t* w2, const int32_t* b2, const int8_t* w3, const int32_t* b3,
    int32_t* out_logits, int32_t* out_packed,
    int32_t n, int32_t d_in, int32_t h1, int32_t h2, int32_t d_out,
    int32_t m1, int32_t sh1, int32_t m2, int32_t sh2);
void gl_wire_bswap_clamp_flat4_avx2(const uint8_t* src2048, uint8_t* dst2048, int32_t pal_len);
void gl_wire_bswap_clamp_flat8_avx2(const uint8_t* src4096, uint8_t* dst4096, int32_t pal_len);
void gl_wire_spread_flat1to4_avx2(const uint8_t* src512, uint8_t* dst2048);
void gl_wire_spread_flat2to4_avx2(const uint8_t* src1024, uint8_t* dst2048, int32_t pal_len);
uint32_t gl_crc32c_avx2(const uint8_t* data, int32_t len);
int32_t gl_lcp_pack_flat_octant_avx2(const uint8_t* indices64, int32_t bits, uint8_t* out_packed);
int32_t gl_lcp_unpack_flat_octant_avx2(const uint8_t* slice, int32_t bits, const int32_t* palette, int32_t pal_len, int32_t* out_morton64);
int32_t gl_lcp_secded_encode_batch_avx2(const int64_t* words, int32_t count, uint8_t* out_bytes);
int32_t gl_lcp_secded_decode_batch_avx2(const uint8_t* in_bytes, int32_t count, int64_t* out_words, int32_t* out_corrected1);

int32_t gl_antixray_octree_mask64_avx512(const int32_t* block_ids, int32_t len, int32_t air_id, uint64_t* out_mask);
int32_t gl_antixray_obfuscate_mode1_avx512(
    const int32_t* src_ids, int32_t* dst_ids, int32_t len, uint64_t octree_mask64,
    const uint8_t* hidden_ore_mask, int32_t hidden_ore_mask_len,
    const uint8_t* opaque_mask, int32_t opaque_mask_len,
    int32_t replacement_id, int32_t assume_boundary_opaque, int32_t* out_stats3);
int32_t gl_antixray_obfuscate_mode2_avx512(
    const int32_t* src_ids, int32_t* dst_ids, int32_t len, uint64_t octree_mask64,
    const uint8_t* opaque_mask, int32_t opaque_mask_len,
    const int32_t* replacement_ids, int32_t replacement_len,
    int32_t assume_boundary_opaque, int32_t* out_stats3);
int32_t gl_lca_encode_flat_bitpack_avx512(
    const int64_t* storage_raw, int32_t storage_raw_len, int32_t storage_bits, int32_t flat_bits,
    int32_t pal_len, const int32_t* yzx_to_octant6, int32_t yzx_lut_len,
    uint8_t* out_buf, int32_t out_offset, int32_t out_buf_len, uint64_t* out_octree_mask64);
int32_t gl_lca_unpack_flat_ordinals_avx512(
    const uint8_t* flat_payload, int32_t payload_len, int32_t flat_bits, int32_t pal_len,
    int32_t* out_yzx, int32_t out_len, int32_t use_vbmi2);
int32_t gl_lca_unpack_delta_roaring_avx512(
    const uint8_t* payload, int32_t payload_len, const int16_t* container_offsets, int32_t container_count,
    int32_t curve_id, uint64_t octree_mask64, const int32_t* curve_to_yzx, int32_t curve_lut_len,
    int32_t* out_yzx, int32_t out_len, int32_t use_vpopcntdq);
int32_t gl_light_compute_chunk_avx512(
    const uint8_t* voxel_info, int32_t active_secs, int32_t has_blk,
    uint8_t* scratch_light_grid, int32_t scratch_len,
    uint8_t* out_sky_nibbles, uint8_t* out_blk_nibbles, uint8_t* out_sec_flags);
int32_t gl_entity_k4_mlp_eval_batch_avx512(
    const int8_t* x_in, const int8_t* w1, const int32_t* b1,
    const int8_t* w2, const int32_t* b2, const int8_t* w3, const int32_t* b3,
    int32_t* out_logits, int32_t* out_packed,
    int32_t n, int32_t d_in, int32_t h1, int32_t h2, int32_t d_out,
    int32_t m1, int32_t sh1, int32_t m2, int32_t sh2, int32_t use_vnni);
int32_t gl_entity_tracker_eval_batch_avx512(
    const uint8_t* in_records64, uint8_t* out_flags, int32_t count);
void gl_wire_bswap_clamp_flat4_avx512(const uint8_t* src2048, uint8_t* dst2048, int32_t pal_len);
void gl_wire_bswap_clamp_flat8_avx512(const uint8_t* src4096, uint8_t* dst4096, int32_t pal_len);
void gl_wire_spread_flat1to4_avx512(const uint8_t* src512, uint8_t* dst2048);
void gl_wire_spread_flat2to4_avx512(const uint8_t* src1024, uint8_t* dst2048, int32_t pal_len);
uint32_t gl_crc32c_avx512(const uint8_t* data, int32_t len);
int32_t gl_lcp_pack_flat_octant_avx512(const uint8_t* indices64, int32_t bits, uint8_t* out_packed);
int32_t gl_lcp_unpack_flat_octant_avx512(const uint8_t* slice, int32_t bits, const int32_t* palette, int32_t pal_len, int32_t* out_morton64);
int32_t gl_lcp_secded_encode_batch_avx512(const int64_t* words, int32_t count, uint8_t* out_bytes);
int32_t gl_lcp_secded_decode_batch_avx512(const uint8_t* in_bytes, int32_t count, int64_t* out_words, int32_t* out_corrected1);
#endif

#if defined(__aarch64__) || defined(_M_ARM64)
int32_t gl_antixray_octree_mask64_neon(const int32_t* block_ids, int32_t len, int32_t air_id, uint64_t* out_mask);
int32_t gl_antixray_obfuscate_mode1_neon(
    const int32_t* src_ids, int32_t* dst_ids, int32_t len, uint64_t octree_mask64,
    const uint8_t* hidden_ore_mask, int32_t hidden_ore_mask_len,
    const uint8_t* opaque_mask, int32_t opaque_mask_len,
    int32_t replacement_id, int32_t assume_boundary_opaque, int32_t* out_stats3);
int32_t gl_antixray_obfuscate_mode2_neon(
    const int32_t* src_ids, int32_t* dst_ids, int32_t len, uint64_t octree_mask64,
    const uint8_t* opaque_mask, int32_t opaque_mask_len,
    const int32_t* replacement_ids, int32_t replacement_len,
    int32_t assume_boundary_opaque, int32_t* out_stats3);
int32_t gl_lca_encode_flat_bitpack_neon(
    const int64_t* storage_raw, int32_t storage_raw_len, int32_t storage_bits, int32_t flat_bits,
    int32_t pal_len, const int32_t* yzx_to_octant6, int32_t yzx_lut_len,
    uint8_t* out_buf, int32_t out_offset, int32_t out_buf_len, uint64_t* out_octree_mask64);
int32_t gl_lca_unpack_flat_ordinals_neon(
    const uint8_t* flat_payload, int32_t payload_len, int32_t flat_bits, int32_t pal_len,
    int32_t* out_yzx, int32_t out_len);
int32_t gl_light_compute_chunk_neon(
    const uint8_t* voxel_info, int32_t active_secs, int32_t has_blk,
    uint8_t* scratch_light_grid, int32_t scratch_len,
    uint8_t* out_sky_nibbles, uint8_t* out_blk_nibbles, uint8_t* out_sec_flags);
int32_t gl_entity_k4_mlp_eval_batch_neon(
    const int8_t* x_in, const int8_t* w1, const int32_t* b1,
    const int8_t* w2, const int32_t* b2, const int8_t* w3, const int32_t* b3,
    int32_t* out_logits, int32_t* out_packed,
    int32_t n, int32_t d_in, int32_t h1, int32_t h2, int32_t d_out,
    int32_t m1, int32_t sh1, int32_t m2, int32_t sh2, int32_t use_dotprod);
int32_t gl_entity_tracker_eval_batch_neon(
    const uint8_t* in_records64, uint8_t* out_flags, int32_t count);
void gl_wire_bswap_clamp_flat4_neon(const uint8_t* src2048, uint8_t* dst2048, int32_t pal_len);
void gl_wire_bswap_clamp_flat8_neon(const uint8_t* src4096, uint8_t* dst4096, int32_t pal_len);
void gl_wire_spread_flat1to4_neon(const uint8_t* src512, uint8_t* dst2048);
void gl_wire_spread_flat2to4_neon(const uint8_t* src1024, uint8_t* dst2048, int32_t pal_len);
int32_t gl_lcp_pack_flat_octant_neon(const uint8_t* indices64, int32_t bits, uint8_t* out_packed);
int32_t gl_lcp_unpack_flat_octant_neon(const uint8_t* slice, int32_t bits, const int32_t* palette, int32_t pal_len, int32_t* out_morton64);
int32_t gl_lcp_secded_encode_batch_neon(const int64_t* words, int32_t count, uint8_t* out_bytes);
int32_t gl_lcp_secded_decode_batch_neon(const uint8_t* in_bytes, int32_t count, int64_t* out_words, int32_t* out_corrected1);
#endif

/* =========================================================================
 * ABI 4u: Stateless zero-LZ LCAU-1.0 & LCP-ICD-1.0 codec kernels
 * (goldleaf-ADR-028, goldleaf-ADR-054, goldleaf-ADR-055).
 * ========================================================================= */

/* Non-critical FFM: caller supplies scratch_buf (zero malloc inside C11). */
GL_EXPORT int32_t gl_lcau_encode_chunk_soa(
    int32_t chunk_x, int32_t chunk_z, int32_t event_count,
    const int64_t* ticks, const int32_t* xs, const int32_t* ys, const int32_t* zs,
    const int32_t* actors, const uint8_t* actions,
    const int32_t* old_states, const int32_t* new_states,
    const int32_t* amounts, const int32_t* meta_ids, const int64_t* cause_ids,
    const uint8_t* elide_old, const uint8_t* elide_new,
    int32_t state_linked, int64_t start_root_id, int64_t end_root_id, int32_t min_sec_y,
    uint8_t* scratch_buf, int32_t scratch_cap,
    uint8_t* out_buf, int32_t out_cap,
    int32_t* out_meta2 /* [0]=written_bytes, [1]=lifted_count */
);

/* Critical(true) FFM leaves (<= 50 us p99, strictly stack/caller buffers). */
GL_EXPORT int32_t gl_lcp_pack_octant64(
    const int32_t* morton64, int32_t len,
    uint8_t* out_buf, int32_t out_cap, int32_t* out_len1);
GL_EXPORT int32_t gl_lcp_unpack_octant64(
    const uint8_t* payload, int32_t payload_len,
    int32_t* out_morton64, int32_t out_len);
GL_EXPORT int32_t gl_lcp_pack_flat_section(
    const int32_t* morton4096, int32_t len, int64_t merkle_hash,
    uint8_t* out_buf, int32_t out_cap, int32_t* out_len1);
GL_EXPORT int32_t gl_lcp_unpack_flat_octant(
    const uint8_t* slice, int32_t slice_len, int32_t bits,
    const int32_t* palette, int32_t pal_len,
    int32_t* out_morton64, int32_t out_len);
GL_EXPORT int32_t gl_lcp_pack_raw_section(
    const int32_t* morton4096, int32_t len, int64_t merkle_hash,
    uint8_t* out_buf, int32_t out_cap, int32_t* out_len1);
GL_EXPORT int32_t gl_lcp_secded_encode_batch(
    const int64_t* words, int32_t count, uint8_t* out_bytes, int32_t out_cap);
GL_EXPORT int32_t gl_lcp_secded_decode_batch(
    const uint8_t* in_bytes, int32_t in_len, int32_t count,
    int64_t* out_words, int32_t out_cap, int32_t* out_corrected1);

/* =========================================================================
 * ABI 5u: Hardware AES-NI single-stream & interleaved 8-way AES-128-CFB8
 * cipher kernels (goldleaf-ADR-028, goldleaf-ADR-051, S-001, S-002, S-004).
 * Bound as standard (non-critical) FFM downcalls in GoldLeafNativeBridge.
 * ========================================================================= */
#define GL_AES128_CFB8_CTX_BYTES 192
#define GL_AES_CAP_AESNI         (1u << 0)

GL_EXPORT uint32_t gl_aes128_cfb8_caps(void);
GL_EXPORT int32_t gl_aes128_cfb8_init(uint8_t* ctx192, const uint8_t* key16, const uint8_t* iv16);
GL_EXPORT int32_t gl_aes128_cfb8_encrypt_1way(uint8_t* ctx192, uint8_t* buf, int32_t len);
GL_EXPORT int32_t gl_aes128_cfb8_decrypt_1way(uint8_t* ctx192, uint8_t* buf, int32_t len);
GL_EXPORT int32_t gl_aes128_cfb8_encrypt_batch(
    const uint64_t* ctx_ptrs,
    const uint64_t* buf_ptrs,
    const int32_t* lens,
    int32_t count);
GL_EXPORT int32_t gl_aes128_cfb8_encrypt_shared_batch(
    const uint64_t* ctx_ptrs,
    const uint8_t* src,
    const uint64_t* dst_ptrs,
    int32_t len,
    int32_t count);
GL_EXPORT void gl_aes128_cfb8_wipe(uint8_t* ctx192);

#ifdef __cplusplus
}
#endif

#endif /* GOLDLEAF_NATIVE_H */
