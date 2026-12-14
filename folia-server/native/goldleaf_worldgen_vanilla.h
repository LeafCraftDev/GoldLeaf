#ifndef GOLDLEAF_WORLDGEN_VANILLA_H
#define GOLDLEAF_WORLDGEN_VANILLA_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define GOLDLEAF_WORLDGEN_ABI_VERSION 1

#define GL_WG_OK 0
#define GL_WG_ERR_NULL (-1)
#define GL_WG_ERR_INVALID_ARG (-2)
#define GL_WG_ERR_BOUNDS (-3)
#define GL_WG_ERR_OUTPUT_TOO_SMALL (-4)

#define GL_WG_ISA_AUTO (-1)
#define GL_WG_ISA_SCALAR 0
#define GL_WG_ISA_AVX2 1
#define GL_WG_ISA_NEON 2
#define GL_WG_ISA_AVX512 4

#define GL_WG_DIM_OVERWORLD 0
#define GL_WG_DIM_NETHER 1
#define GL_WG_DIM_END 2

#define GL_WG_STAGE_BIOME 0
#define GL_WG_STAGE_TERRAIN 1
#define GL_WG_STAGE_SURFACE 2
#define GL_WG_STAGE_AQUIFER 3

#if defined(_WIN32)
#define GL_WG_EXPORT __declspec(dllexport)
#else
#define GL_WG_EXPORT __attribute__((visibility("default")))
#endif

#if defined(_MSC_VER)
#define GL_WG_RESTRICT __restrict
#else
#define GL_WG_RESTRICT __restrict__
#endif

GL_WG_EXPORT int32_t goldleaf_worldgen_abi_version(void);
GL_WG_EXPORT int32_t goldleaf_worldgen_active_isa(void);
GL_WG_EXPORT int32_t goldleaf_worldgen_set_isa_override(int32_t isa);

/**
 * Evaluates a Vanilla dimension (OVERWORLD=0, NETHER=1, END=2) 3D corner density grid using
 * INT64_Q32_FP32 coordinate arithmetic into caller-owned off-heap {@code out_density}.
 * Layout: {@code ((gy * dim_z + gz) * dim_x + gx)}.
 */
GL_WG_EXPORT int32_t gl_wg_vanilla_eval_density_grid(
    int32_t dimension_id,
    int64_t world_seed,
    int32_t origin_x,
    int32_t origin_y,
    int32_t origin_z,
    int32_t step_xz,
    int32_t step_y,
    int32_t dim_x,
    int32_t dim_y,
    int32_t dim_z,
    float* __restrict__ out_density,
    int32_t out_len
);

/**
 * Trilinearly interpolates a 5x5x5 cell-corner density grid (cell_w=4, cell_h=4) across a
 * 16x16x16 (4096-voxel) section into {@code out_ordinals} (0=air, 1=solid, 2=fluid) in YZX order.
 */
GL_WG_EXPORT int32_t gl_wg_vanilla_trilinear_section_fill(
    const float* __restrict__ corner_density_5x5x5,
    int32_t corner_len,
    int32_t section_min_y,
    int32_t sea_level,
    uint16_t* __restrict__ out_ordinals_4096,
    int32_t out_len,
    int32_t* __restrict__ out_non_air_count
);

/**
 * Packs 4096 section ordinals into flat bitpacked Mode A payload words (LSB-first) directly into
 * caller-owned off-heap {@code out_bytes}. Returns written byte count via {@code out_written_bytes}.
 */
GL_WG_EXPORT int32_t gl_wg_vanilla_pack_section_flat_bitpack(
    const uint16_t* GL_WG_RESTRICT ordinals_4096,
    int32_t ordinals_len,
    int32_t bits_per_entry,
    uint8_t* GL_WG_RESTRICT out_bytes,
    int32_t out_capacity,
    int32_t* GL_WG_RESTRICT out_written_bytes
);

/**
 * Returns the 64-bit structural fingerprint of the compiled Vanilla 26.3 kernel for
 * {@code (dimension_id, stage_id)}, or {@code 0} if unsupported.
 */
GL_WG_EXPORT uint64_t gl_wg_vanilla_structural_hash(
    int32_t dimension_id,
    int32_t stage_id
);

/**
 * Evaluates a seed-independent Vanilla 26.3 biome R-Tree chunk (4 x quart_size_y x 4 quarts)
 * using explicit per-world noise permutation and origin tables.
 */
GL_WG_EXPORT int32_t gl_wg_vanilla_biome_rtree_chunk(
    int32_t dimension_id,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t quart_size_y,
    uint8_t* GL_WG_RESTRICT out_biomes,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins
);

/**
 * Evaluates a seed-independent Vanilla 26.3 chunk u8 terrain voxel grid using explicit
 * per-world noise permutation and origin tables.
 */
GL_WG_EXPORT int32_t gl_wg_vanilla_terrain_u8_chunk(
    int32_t dimension_id,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint8_t* GL_WG_RESTRICT out_voxels,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins
);

/**
 * Evaluates a seed-independent Vanilla 26.3 chunk u8 terrain voxel grid with exact Mojang
 * {@code Beardifier} structure contributions ({@code beard_items8} = {@code beard_count * 8} ints:
 * {@code [minX, minY, minZ, maxX, maxY, maxZ, groundY, mode]} where mode 1=BURY, 2=BEARD_THIN,
 * 3=BEARD_BOX, 4=ENCAPSULATE, 5=JUNCTION).
 */
GL_WG_EXPORT int32_t gl_wg_vanilla_terrain_u8_chunk_beard(
    int32_t dimension_id,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint8_t* GL_WG_RESTRICT out_voxels,
    const int32_t* GL_WG_RESTRICT beard_items8,
    int32_t beard_count,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins
);

#define GL_CARVER_KIND_CAVE   0
#define GL_CARVER_KIND_CANYON 1

#define GL_INT_PROV_CONST       0
#define GL_INT_PROV_UNIFORM     1
#define GL_INT_PROV_VERY_BIASED 2

#define GL_FLT_PROV_CONST          0
#define GL_FLT_PROV_UNIFORM        1
#define GL_FLT_PROV_TRAPEZOID      2
#define GL_FLT_PROV_CLAMPED_NORMAL 3

#define GL_CARVER_FLAG_WEIRD_THICKNESS_BIAS 1

typedef struct GlFloatProv {
    int32_t kind;
    float p0;
    float p1;
    float p2;
    float p3;
} GlFloatProv;

typedef struct GlCarverSpec {
    int64_t base_seed;
    int64_t x_scale;
    int64_t z_scale;
    int32_t kind;
    int32_t max_dist;
    float probability;
    int32_t y_min;
    int32_t y_max;
    int32_t flags;
    int32_t count_kind;
    int32_t count_p0;
    int32_t count_p1;
    int32_t width_smoothness;
    float vrad_default_factor;
    float vrad_center_factor;
    GlFloatProv fp[6];
} GlCarverSpec;

/**
 * Evaluates Mojang vanilla-exact {@code CaveWorldCarver} and {@code CanyonWorldCarver} masks across
 * the 17x17 source-chunk neighborhood using 48-bit Java LCG {@code LegacyRandomSource} math into a
 * column-major {@code uint32_t} bitset ({@code 256 * words_per_col} words; column {@code (z<<4)|x},
 * bit {@code wy - min_gen_y}).
 */
GL_WG_EXPORT int32_t gl_wg_carver_mask_chunk(
    const GlCarverSpec* GL_WG_RESTRICT specs,
    int32_t spec_count,
    int32_t chunk_x,
    int32_t chunk_z,
    int32_t min_gen_y,
    int32_t gen_depth,
    int32_t min_carve_y,
    int32_t max_carve_y,
    int32_t words_per_col,
    uint32_t* GL_WG_RESTRICT out_col_masks,
    int32_t* GL_WG_RESTRICT out_any_carved
);

/**
 * Applies seed-independent Vanilla 26.3 MaterialRules + heightmaps to a chunk voxel buffer
 * using explicit per-world noise, clay-band, RNG seed, and flat-bedrock parameters.
 */
GL_WG_EXPORT int32_t gl_wg_vanilla_apply_surface_chunk(
    int32_t dimension_id,
    uint8_t* GL_WG_RESTRICT out_voxels,
    uint16_t* GL_WG_RESTRICT out_meta,
    uint8_t* GL_WG_RESTRICT out_chunk_flag,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    const uint8_t* GL_WG_RESTRICT chunk_biomes,
    const float* GL_WG_RESTRICT prelim_corners4,
    int32_t section_count,
    int32_t min_block_y,
    int64_t biome_zoom_seed,
    uint16_t* GL_WG_RESTRICT out_heightmaps,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins,
    const uint8_t* GL_WG_RESTRICT gl_clay_bands,
    const uint64_t* GL_WG_RESTRICT gl_rng_seeds,
    int32_t generate_flat_bedrock
);

/**
 * Applies seed-independent Vanilla 26.3 NoiseBasedAquifer resolution in-place over quantized
 * negative-density voxels ({@code 128..255}) before surface rules run, recording fluid
 * post-processing coordinates into {@code out_fluid_events}.
 */
GL_WG_EXPORT int32_t gl_wg_vanilla_apply_aquifer_chunk(
    int32_t dimension_id,
    uint8_t* GL_WG_RESTRICT out_voxels,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint64_t aq_seed_lo,
    uint64_t aq_seed_hi,
    uint32_t* GL_WG_RESTRICT out_fluid_events,
    int32_t max_fluid_events,
    int32_t* GL_WG_RESTRICT out_fluid_event_count,
    const int32_t* GL_WG_RESTRICT gl_perlin_padj_all,
    const double* GL_WG_RESTRICT gl_perlin_origins
);

#ifdef __cplusplus
}
#endif

#endif /* GOLDLEAF_WORLDGEN_VANILLA_H */
