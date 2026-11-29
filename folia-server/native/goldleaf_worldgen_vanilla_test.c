#include "goldleaf_worldgen_vanilla.h"

#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

int main(void) {
    assert(goldleaf_worldgen_abi_version() == GOLDLEAF_WORLDGEN_ABI_VERSION);

    float corners[125];
    uint16_t ord_scalar[4096];
    uint16_t ord_avx2[4096];
    uint8_t packed[4096 * 2];
    int32_t non_air_scalar = -1;
    int32_t non_air_avx2 = -1;
    int32_t written = -1;

    /* Bounds and null guard checks */
    assert(gl_wg_vanilla_eval_density_grid(0, 1LL, 0, 0, 0, 4, 4, 5, 5, 5, NULL, 125) == GL_WG_ERR_NULL);
    assert(gl_wg_vanilla_eval_density_grid(99, 1LL, 0, 0, 0, 4, 4, 5, 5, 5, corners, 125) == GL_WG_ERR_INVALID_ARG);
    assert(gl_wg_vanilla_eval_density_grid(0, 1LL, 0, 0, 0, 4, 4, 5, 5, 5, corners, 100) == GL_WG_ERR_OUTPUT_TOO_SMALL);
    assert(gl_wg_vanilla_trilinear_section_fill(corners, 124, 48, 63, ord_scalar, 4096, &non_air_scalar) == GL_WG_ERR_BOUNDS);
    assert(gl_wg_vanilla_pack_section_flat_bitpack(ord_scalar, 4096, 0, packed, sizeof(packed), &written) == GL_WG_ERR_INVALID_ARG);

    /* Parity across all 3 Vanilla dimensions and scalar vs AVX2 */
    for (int32_t dim = GL_WG_DIM_OVERWORLD; dim <= GL_WG_DIM_END; ++dim) {
        assert(gl_wg_vanilla_eval_density_grid(dim, 0x123456789ABCDEF0LL, -64, 48, 128, 4, 4, 5, 5, 5, corners, 125) == GL_WG_OK);
        for (int i = 0; i < 125; ++i) {
            assert(isfinite(corners[i]));
        }

        goldleaf_worldgen_set_isa_override(GL_WG_ISA_SCALAR);
        assert(gl_wg_vanilla_trilinear_section_fill(corners, 125, 48, 63, ord_scalar, 4096, &non_air_scalar) == GL_WG_OK);

        goldleaf_worldgen_set_isa_override(GL_WG_ISA_AUTO);
        assert(gl_wg_vanilla_trilinear_section_fill(corners, 125, 48, 63, ord_avx2, 4096, &non_air_avx2) == GL_WG_OK);

        assert(non_air_scalar == non_air_avx2);
        assert(memcmp(ord_scalar, ord_avx2, sizeof(ord_scalar)) == 0);

        assert(gl_wg_vanilla_pack_section_flat_bitpack(ord_scalar, 4096, 4, packed, (int32_t)sizeof(packed), &written) == GL_WG_OK);
        assert(written == 2048);
    }

    printf("goldleaf_worldgen_vanilla_test PASS (active_isa=%d, abi=%d)\n",
           goldleaf_worldgen_active_isa(), goldleaf_worldgen_abi_version());
    return 0;
}
