#include "goldleaf_native.h"
#include <stddef.h>
#include <stdint.h>

/* Portable acquire/release helpers for 32-bit ring cursors (goldleaf-ADR-049 DSN-1). */
#if defined(__GNUC__) || defined(__clang__)
static inline uint32_t gl_ring_load_acq_u32(const uint32_t* ptr) {
    return __atomic_load_n(ptr, __ATOMIC_ACQUIRE);
}
static inline void gl_ring_store_rel_u32(uint32_t* ptr, uint32_t val) {
    __atomic_store_n(ptr, val, __ATOMIC_RELEASE);
}
#elif defined(_MSC_VER)
static inline uint32_t gl_ring_load_acq_u32(const uint32_t* ptr) {
    return (uint32_t)_InterlockedCompareExchange((volatile long*)ptr, 0L, 0L);
}
static inline void gl_ring_store_rel_u32(uint32_t* ptr, uint32_t val) {
    (void)_InterlockedExchange((volatile long*)ptr, (long)val);
}
#else
#include <stdatomic.h>
static inline uint32_t gl_ring_load_acq_u32(const uint32_t* ptr) {
    atomic_thread_fence(memory_order_acquire);
    return *ptr;
}
static inline void gl_ring_store_rel_u32(uint32_t* ptr, uint32_t val) {
    *ptr = val;
    atomic_thread_fence(memory_order_release);
}
#endif

static inline int gl_is_valid_ring_mask(uint32_t mask) {
    /* Capacity = mask + 1 must be a power of two in [1, 65536]. */
    if (mask > 65535u) {
        return 0;
    }
    return ((mask + 1u) & mask) == 0u;
}

static inline int32_t gl_dispatch_single_sqe(const GlComputeSqe* sqe, uint32_t* out_result_count) {
    *out_result_count = 0u;

    switch (sqe->opcode) {
        case GL_OP_NOP: {
            *out_result_count = sqe->item_count;
            return GL_OK;
        }

        case GL_OP_MOB_STEP: {
            const int32_t start_idx = (int32_t)(uint32_t)(sqe->param0 & 0xFFFFFFFFULL);
            const int32_t end_idx   = (int32_t)(uint32_t)(sqe->param0 >> 32);
            const int32_t world_min_y = (int32_t)(int16_t)(uint16_t)(sqe->param1 & 0xFFFFULL);
            const int32_t world_max_y = (int32_t)(int16_t)(uint16_t)((sqe->param1 >> 16) & 0xFFFFULL);
            const int32_t n_players   = (int32_t)(uint32_t)((sqe->param1 >> 32) & 0xFFFFFFULL);
            const int32_t sun_flag    = (int32_t)(uint32_t)((sqe->param1 >> 56) & 0xFFULL);

            if (start_idx < 0 || end_idx < start_idx || n_players < 0) {
                return GL_ERR_INVALID_ARG;
            }
            if (sqe->input_ptr == 0ULL || sqe->output_ptr == 0ULL || sqe->desc_table_ptr == 0ULL) {
                return GL_ERR_NULL;
            }
            if (n_players > 0 && sqe->aux_ptr == 0ULL) {
                return GL_ERR_NULL;
            }

            const int32_t rc = gl_parallel_mob_step_range(
                (const GlParallelMobIn96*)(uintptr_t)sqe->input_ptr,
                (GlParallelMobOut80*)(uintptr_t)sqe->output_ptr,
                start_idx,
                end_idx,
                (const GlParallelPlayer32*)(uintptr_t)sqe->aux_ptr,
                n_players,
                (const GlSparseVoxelGrid*)(uintptr_t)sqe->desc_table_ptr,
                world_min_y,
                world_max_y,
                sun_flag
            );
            if (rc == GL_OK) {
                *out_result_count = (uint32_t)(end_idx - start_idx);
            }
            return rc;
        }

        case GL_OP_KINEMATIC_STEP: {
            if ((sqe->flags & GL_SQE_FLAG_SLAB_BUILD_CELLS) != 0u) {
                if (sqe->input_ptr == 0ULL || sqe->aux_ptr == 0ULL) {
                    return GL_ERR_NULL;
                }
                const GlSlabEvalAux48* aux = (const GlSlabEvalAux48*)(uintptr_t)sqe->aux_ptr;
                if (aux->ext_cell_head_ptr == 0ULL || aux->ext_cell_next_ptr == 0ULL || aux->out_bucket_mask_ptr == 0ULL) {
                    return GL_ERR_NULL;
                }
                const int32_t rc = gl_entity_slab_build_cells(
                    (const uint8_t*)(uintptr_t)sqe->input_ptr,
                    aux->cap,
                    aux->n_entities,
                    aux->mode_flags,
                    (int32_t*)(uintptr_t)aux->ext_cell_head_ptr,
                    (int32_t*)(uintptr_t)aux->ext_cell_next_ptr,
                    (int32_t*)(uintptr_t)aux->out_bucket_mask_ptr
                );
                if (rc == GL_OK && aux->n_entities >= 0) {
                    *out_result_count = (uint32_t)aux->n_entities;
                }
                return rc;
            }

            if ((sqe->flags & GL_SQE_FLAG_SLAB_K1K2K3) != 0u) {
                const int32_t start_idx = (int32_t)(uint32_t)(sqe->param0 & 0xFFFFFFFFULL);
                const int32_t end_idx   = (int32_t)(uint32_t)(sqe->param0 >> 32);
                if (start_idx < 0 || end_idx < start_idx) {
                    return GL_ERR_INVALID_ARG;
                }
                if (sqe->input_ptr == 0ULL || sqe->output_ptr == 0ULL || sqe->aux_ptr == 0ULL) {
                    return GL_ERR_NULL;
                }
                const GlSlabEvalAux48* aux = (const GlSlabEvalAux48*)(uintptr_t)sqe->aux_ptr;
                const int32_t rc = gl_entity_slab_eval_k1k2k3_range(
                    (const uint8_t*)(uintptr_t)sqe->input_ptr,
                    (uint8_t*)(uintptr_t)sqe->output_ptr,
                    aux->cap,
                    aux->n_entities,
                    start_idx,
                    end_idx,
                    aux->n_players,
                    aux->n_archetypes,
                    aux->mode_flags,
                    (const int32_t*)(uintptr_t)aux->ext_cell_head_ptr,
                    (const int32_t*)(uintptr_t)aux->ext_cell_next_ptr,
                    aux->ext_bucket_mask,
                    (const GlVoxelGridView*)(uintptr_t)sqe->desc_table_ptr
                );
                if (rc == GL_OK) {
                    *out_result_count = (uint32_t)(end_idx - start_idx);
                }
                return rc;
            }

            const int32_t start_idx   = (int32_t)(uint32_t)(sqe->param0 & 0xFFFFFFFFULL);
            const int32_t end_idx     = (int32_t)(uint32_t)(sqe->param0 >> 32);
            const int32_t world_min_y = (int32_t)(int16_t)(uint16_t)(sqe->param1 & 0xFFFFULL);
            const int32_t world_max_y = (int32_t)(int16_t)(uint16_t)((sqe->param1 >> 16) & 0xFFFFULL);
            const int32_t n_players   = (int32_t)(uint32_t)((sqe->param1 >> 32) & 0xFFFFFFULL);

            if (start_idx < 0 || end_idx < start_idx || n_players < 0) {
                return GL_ERR_INVALID_ARG;
            }
            if (sqe->input_ptr == 0ULL || sqe->output_ptr == 0ULL || sqe->desc_table_ptr == 0ULL) {
                return GL_ERR_NULL;
            }
            if (n_players > 0 && sqe->aux_ptr == 0ULL) {
                return GL_ERR_NULL;
            }

            const int32_t rc = gl_parallel_kinematic_step_range(
                (const GlParallelKinematicIn64*)(uintptr_t)sqe->input_ptr,
                (GlParallelKinematicOut48*)(uintptr_t)sqe->output_ptr,
                start_idx,
                end_idx,
                (const GlParallelPlayer32*)(uintptr_t)sqe->aux_ptr,
                n_players,
                (const GlSparseVoxelGrid*)(uintptr_t)sqe->desc_table_ptr,
                world_min_y,
                world_max_y
            );
            if (rc == GL_OK) {
                *out_result_count = (uint32_t)(end_idx - start_idx);
            }
            return rc;
        }

        case GL_OP_VOXEL_ASTAR: {
            if ((sqe->flags & GL_SQE_FLAG_SINGLE_GRID_ASTAR) != 0u) {
                if (sqe->input_ptr == 0ULL || sqe->output_ptr == 0ULL
                    || sqe->aux_ptr == 0ULL || sqe->desc_table_ptr == 0ULL) {
                    return GL_ERR_NULL;
                }
                const GlSparsePathReq48* req = (const GlSparsePathReq48*)(uintptr_t)sqe->input_ptr;
                int32_t* out_len = (int32_t*)(uintptr_t)sqe->output_ptr;
                int32_t* out_xyz = (int32_t*)(uintptr_t)sqe->aux_ptr;
                const int32_t max_out = (int32_t)(uint32_t)(sqe->param0 & 0xFFFFFFFFULL);
                if (max_out <= 0) {
                    return GL_ERR_INVALID_ARG;
                }
                *out_len = 0;
                const int32_t rc = gl_voxel_astar_walk(
                    (const GlVoxelGridView*)(uintptr_t)sqe->desc_table_ptr,
                    req->start_x, req->start_y, req->start_z,
                    req->goal_x, req->goal_y, req->goal_z,
                    req->mob_width, req->mob_height, req->max_fall,
                    req->max_nodes, req->reach_dist,
                    out_xyz, max_out, out_len
                );
                if (*out_len > 0) {
                    *out_result_count = (uint32_t)(*out_len);
                }
                return rc;
            }

            const int32_t start_idx    = (int32_t)(uint32_t)(sqe->param0 & 0xFFFFFFFFULL);
            const int32_t end_idx      = (int32_t)(uint32_t)(sqe->param0 >> 32);
            const int32_t world_min_y  = (int32_t)(int16_t)(uint16_t)(sqe->param1 & 0xFFFFULL);
            const int32_t world_max_y  = (int32_t)(int16_t)(uint16_t)((sqe->param1 >> 16) & 0xFFFFULL);
            const int32_t stride_nodes = (int32_t)(uint32_t)(sqe->param1 >> 32);

            if (start_idx < 0 || end_idx < start_idx || stride_nodes <= 0) {
                return GL_ERR_INVALID_ARG;
            }
            if (sqe->input_ptr == 0ULL || sqe->output_ptr == 0ULL
                || sqe->aux_ptr == 0ULL || sqe->desc_table_ptr == 0ULL) {
                return GL_ERR_NULL;
            }

            const int32_t rc = gl_sparse_voxel_astar_walk_range(
                (const GlSparseVoxelGrid*)(uintptr_t)sqe->desc_table_ptr,
                world_min_y,
                world_max_y,
                (const GlSparsePathReq48*)(uintptr_t)sqe->input_ptr,
                (GlSparsePathRes8*)(uintptr_t)sqe->output_ptr,
                (int32_t*)(uintptr_t)sqe->aux_ptr,
                stride_nodes,
                start_idx,
                end_idx
            );
            if (rc == GL_OK) {
                *out_result_count = (uint32_t)(end_idx - start_idx);
            }
            return rc;
        }

        case GL_OP_TRACKER_DELTA: {
            if (sqe->item_count > (uint32_t)INT32_MAX) {
                return GL_ERR_INVALID_ARG;
            }
            const int32_t count = (int32_t)sqe->item_count;
            if (count == 0) {
                return GL_OK;
            }
            if (sqe->input_ptr == 0ULL || sqe->output_ptr == 0ULL) {
                return GL_ERR_NULL;
            }
            const int32_t rc = gl_entity_tracker_eval_batch(
                (const uint8_t*)(uintptr_t)sqe->input_ptr,
                (uint8_t*)(uintptr_t)sqe->output_ptr,
                count
            );
            if (rc == GL_OK) {
                *out_result_count = sqe->item_count;
            }
            return rc;
        }

        case GL_OP_K4_INT8_INFER: {
            if (sqe->item_count == 0u || sqe->item_count > (uint32_t)INT32_MAX) {
                return GL_ERR_INVALID_ARG;
            }
            if (sqe->input_ptr == 0ULL || sqe->desc_table_ptr == 0ULL) {
                return GL_ERR_NULL;
            }
            if (sqe->output_ptr == 0ULL && sqe->aux_ptr == 0ULL) {
                return GL_ERR_NULL;
            }
            const GlK4ModelDesc80* desc = (const GlK4ModelDesc80*)(uintptr_t)sqe->desc_table_ptr;
            if (desc->w1_ptr == 0ULL || desc->b1_ptr == 0ULL
                || desc->w2_ptr == 0ULL || desc->b2_ptr == 0ULL
                || desc->w3_ptr == 0ULL || desc->b3_ptr == 0ULL) {
                return GL_ERR_NULL;
            }
            const int32_t n = (int32_t)sqe->item_count;
            const int32_t rc = gl_entity_k4_mlp_eval_batch(
                (const int8_t*)(uintptr_t)sqe->input_ptr,
                (const int8_t*)(uintptr_t)desc->w1_ptr,
                (const int32_t*)(uintptr_t)desc->b1_ptr,
                (const int8_t*)(uintptr_t)desc->w2_ptr,
                (const int32_t*)(uintptr_t)desc->b2_ptr,
                (const int8_t*)(uintptr_t)desc->w3_ptr,
                (const int32_t*)(uintptr_t)desc->b3_ptr,
                (int32_t*)(uintptr_t)sqe->output_ptr,
                (int32_t*)(uintptr_t)sqe->aux_ptr,
                n,
                desc->d_in, desc->h1, desc->h2, desc->d_out,
                desc->m1, desc->sh1, desc->m2, desc->sh2
            );
            if (rc == GL_OK) {
                *out_result_count = sqe->item_count;
            }
            return rc;
        }

        default:
            return GL_ERR_INVALID_ARG;
    }
}

GL_EXPORT int32_t gl_compute_ring_submit(GlComputeRing* ring, uint32_t sq_tail) {
    if (GL_UNLIKELY(ring == NULL)) {
        return GL_ERR_NULL;
    }
    if (GL_UNLIKELY(ring->abi_version != GOLDLEAF_NATIVE_ABI_VERSION)) {
        return GL_ERR_INVALID_ARG;
    }
    if (GL_UNLIKELY(ring->sq_entries_ptr == 0ULL || ring->cq_entries_ptr == 0ULL)) {
        return GL_ERR_NULL;
    }
    if (GL_UNLIKELY(!gl_is_valid_ring_mask(ring->sq_mask) || !gl_is_valid_ring_mask(ring->cq_mask))) {
        return GL_ERR_INVALID_ARG;
    }

    const uint32_t sq_cap = ring->sq_mask + 1u;
    const uint32_t cq_cap = ring->cq_mask + 1u;

    /* Acquire producer writes to SQEs and Java consumer progress on cq_head (DSN-1). */
    const uint32_t sq_head = gl_ring_load_acq_u32(&ring->sq_head);
    const uint32_t cq_head = gl_ring_load_acq_u32(&ring->cq_head);
    uint32_t cq_tail = gl_ring_load_acq_u32(&ring->cq_tail);

    /* Ensure caller-supplied sq_tail is published with release ordering. */
    gl_ring_store_rel_u32(&ring->sq_tail, sq_tail);

    const uint32_t pending = sq_tail - sq_head;
    if (pending == 0u) {
        return GL_OK;
    }
    if (GL_UNLIKELY(pending > sq_cap)) {
        return GL_ERR_BOUNDS;
    }

    const uint32_t cq_used = cq_tail - cq_head;
    if (GL_UNLIKELY(cq_used > cq_cap || pending > (cq_cap - cq_used))) {
        return GL_ERR_OUTPUT_TOO_SMALL;
    }

    const GlComputeSqe* sq_entries = (const GlComputeSqe*)(uintptr_t)ring->sq_entries_ptr;
    GlComputeCqe* cq_entries = (GlComputeCqe*)(uintptr_t)ring->cq_entries_ptr;
    const uint32_t sq_mask = ring->sq_mask;
    const uint32_t cq_mask = ring->cq_mask;
    const int stop_on_error = (ring->flags & GL_RING_FLAG_STOP_ON_ERROR) != 0u;

    uint32_t head = sq_head;
    uint64_t processed = 0ULL;
    uint64_t failed = 0ULL;

    while (head != sq_tail) {
        const GlComputeSqe* sqe = &sq_entries[head & sq_mask];
        uint32_t result_count = 0u;
        const int32_t status = gl_dispatch_single_sqe(sqe, &result_count);

        GlComputeCqe* cqe = &cq_entries[cq_tail & cq_mask];
        cqe->user_data = sqe->user_data;
        cqe->status = status;
        cqe->result_count = result_count;

        head++;
        cq_tail++;
        processed++;
        if (status < 0) {
            failed++;
            if (stop_on_error) {
                break;
            }
        }
    }

    ring->submitted_total += processed;
    ring->failed_total += failed;

    /* Release completed CQEs and consumed sq_head before returning across FFM (DSN-1). */
    gl_ring_store_rel_u32(&ring->sq_head, head);
    gl_ring_store_rel_u32(&ring->cq_tail, cq_tail);
    return GL_OK;
}
