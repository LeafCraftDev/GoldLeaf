/* Auto-generated seed-independent Vanilla 26.3 kernel (goldleaf-ADR-029). */
#ifndef GL_VANILLA_ISA_SUFFIX
#define GL_VANILLA_ISA_SUFFIX _scalar
#endif
#define GL_VANILLA_CAT2(a, b) a##b
#define GL_VANILLA_CAT(a, b) GL_VANILLA_CAT2(a, b)
#define GL_VANILLA_FN(name) GL_VANILLA_CAT(name, GL_VANILLA_ISA_SUFFIX)

/* Auto-generated C11/SIMD module by CpuSimdCBackendEmitter (goldleaf-ADR-029) */
#include <math.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#if defined(_MSC_VER)
#include <intrin.h>
#endif

#if defined(_WIN32)
#define GL_EXPORT __declspec(dllexport)
#define GL_PURE
#define GL_NOINLINE static
#else
#define GL_EXPORT __attribute__((visibility("default")))
#define GL_PURE __attribute__((pure))
#define GL_NOINLINE static __attribute__((noinline))
#endif
#if defined(_MSC_VER)
#define GL_RESTRICT __restrict
#define GL_ALIGNAS(n) __declspec(align(n))
#else
#define GL_RESTRICT __restrict__
#define GL_ALIGNAS(n) _Alignas(n)
#endif
#define GL_INLINE static inline

GL_INLINE int32_t gl_i32_add(int32_t a, int32_t b) { return (int32_t)((uint32_t)a + (uint32_t)b); }
GL_INLINE int32_t gl_i32_sub(int32_t a, int32_t b) { return (int32_t)((uint32_t)a - (uint32_t)b); }
GL_INLINE int32_t gl_i32_mul(int32_t a, int32_t b) { return (int32_t)((uint32_t)a * (uint32_t)b); }
GL_INLINE int32_t gl_i32_neg(int32_t a) { return (int32_t)(0u - (uint32_t)a); }
GL_INLINE int32_t gl_i32_shl(int32_t a, int32_t b) { return (int32_t)((uint32_t)a << ((uint32_t)b & 31u)); }
GL_INLINE int32_t gl_i32_shr(int32_t a, int32_t b) { return a >> ((uint32_t)b & 31u); }
GL_INLINE int32_t gl_i32_ushr(int32_t a, int32_t b) { return (int32_t)((uint32_t)a >> ((uint32_t)b & 31u)); }
GL_INLINE int64_t gl_i64_add(int64_t a, int64_t b) { return (int64_t)((uint64_t)a + (uint64_t)b); }
GL_INLINE int64_t gl_i64_sub(int64_t a, int64_t b) { return (int64_t)((uint64_t)a - (uint64_t)b); }
GL_INLINE int64_t gl_i64_mul(int64_t a, int64_t b) { return (int64_t)((uint64_t)a * (uint64_t)b); }
GL_INLINE int64_t gl_i64_neg(int64_t a) { return (int64_t)(0ULL - (uint64_t)a); }
GL_INLINE int64_t gl_i64_shl(int64_t a, int64_t b) { return (int64_t)((uint64_t)a << ((uint32_t)b & 63u)); }
GL_INLINE int64_t gl_i64_shr(int64_t a, int64_t b) { return a >> ((uint32_t)b & 63u); }
GL_INLINE int64_t gl_i64_ushr(int64_t a, int64_t b) { return (int64_t)((uint64_t)a >> ((uint32_t)b & 63u)); }
GL_INLINE int32_t gl_i32_abs(int32_t a) { return a < 0 ? gl_i32_neg(a) : a; }
GL_INLINE int64_t gl_i64_abs(int64_t a) { return a < 0 ? gl_i64_neg(a) : a; }
#if defined(_MSC_VER)
GL_INLINE int32_t gl_popcount32(uint32_t v) { return (int32_t)__popcnt(v); }
GL_INLINE int32_t gl_popcount64(int64_t v) { return (int32_t)__popcnt64((uint64_t)v); }
GL_INLINE int32_t gl_clz64(int64_t v) { unsigned long idx = 0; return _BitScanReverse64(&idx, (uint64_t)v) ? (int32_t)(63u - idx) : 64; }
GL_INLINE int32_t gl_ctz64(int64_t v) { unsigned long idx = 0; return _BitScanForward64(&idx, (uint64_t)v) ? (int32_t)idx : 64; }
#else
GL_INLINE int32_t gl_popcount32(uint32_t v) { return (int32_t)__builtin_popcount(v); }
GL_INLINE int32_t gl_popcount64(int64_t v) { return (int32_t)__builtin_popcountll((unsigned long long)(uint64_t)v); }
GL_INLINE int32_t gl_clz64(int64_t v) { uint64_t u = (uint64_t)v; return u == 0ULL ? 64 : (int32_t)__builtin_clzll((unsigned long long)u); }
GL_INLINE int32_t gl_ctz64(int64_t v) { uint64_t u = (uint64_t)v; return u == 0ULL ? 64 : (int32_t)__builtin_ctzll((unsigned long long)u); }
#endif

#if defined(__AVX2__)
#include <immintrin.h>

#if defined(__FMA__)
#define GL_FMADD_PS(a, b, c) _mm256_fmadd_ps((a), (b), (c))
#define GL_FMADD_PD(a, b, c) _mm256_fmadd_pd((a), (b), (c))
#else
#define GL_FMADD_PS(a, b, c) _mm256_add_ps(_mm256_mul_ps((a), (b)), (c))
#define GL_FMADD_PD(a, b, c) _mm256_add_pd(_mm256_mul_pd((a), (b)), (c))
#endif

typedef struct { __m256d lo; __m256d hi; } gl_f64x8;

GL_INLINE gl_f64x8 gl_f64x8_zero(void) { gl_f64x8 r = { _mm256_setzero_pd(), _mm256_setzero_pd() }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_set1(double v) { __m256d s = _mm256_set1_pd(v); gl_f64x8 r = { s, s }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_add(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { _mm256_add_pd(a.lo, b.lo), _mm256_add_pd(a.hi, b.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_sub(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { _mm256_sub_pd(a.lo, b.lo), _mm256_sub_pd(a.hi, b.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_mul(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { _mm256_mul_pd(a.lo, b.lo), _mm256_mul_pd(a.hi, b.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_div(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { _mm256_div_pd(a.lo, b.lo), _mm256_div_pd(a.hi, b.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_neg(gl_f64x8 a) { __m256d s = _mm256_set1_pd(-0.0); gl_f64x8 r = { _mm256_xor_pd(a.lo, s), _mm256_xor_pd(a.hi, s) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_abs(gl_f64x8 a) { __m256d s = _mm256_set1_pd(-0.0); gl_f64x8 r = { _mm256_andnot_pd(s, a.lo), _mm256_andnot_pd(s, a.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_floor(gl_f64x8 a) { gl_f64x8 r = { _mm256_floor_pd(a.lo), _mm256_floor_pd(a.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_ceil(gl_f64x8 a) { gl_f64x8 r = { _mm256_ceil_pd(a.lo), _mm256_ceil_pd(a.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_round(gl_f64x8 a) { gl_f64x8 r = { _mm256_round_pd(a.lo, _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC), _mm256_round_pd(a.hi, _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_sqrt(gl_f64x8 a) { gl_f64x8 r = { _mm256_sqrt_pd(a.lo), _mm256_sqrt_pd(a.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_min(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { _mm256_min_pd(a.lo, b.lo), _mm256_min_pd(a.hi, b.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_max(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { _mm256_max_pd(a.lo, b.lo), _mm256_max_pd(a.hi, b.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_fmadd(gl_f64x8 a, gl_f64x8 b, gl_f64x8 c) { gl_f64x8 r = { GL_FMADD_PD(a.lo, b.lo, c.lo), GL_FMADD_PD(a.hi, b.hi, c.hi) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_from_i32x8(__m256i v) { gl_f64x8 r = { _mm256_cvtepi32_pd(_mm256_castsi256_si128(v)), _mm256_cvtepi32_pd(_mm256_extracti128_si256(v, 1)) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_from_f32x8(__m256 v) { gl_f64x8 r = { _mm256_cvtps_pd(_mm256_castps256_ps128(v)), _mm256_cvtps_pd(_mm256_extractf128_ps(v, 1)) }; return r; }
GL_INLINE __m256 gl_f64x8_to_f32x8(gl_f64x8 v) { return _mm256_insertf128_ps(_mm256_castps128_ps256(_mm256_cvtpd_ps(v.lo)), _mm256_cvtpd_ps(v.hi), 1); }
GL_INLINE __m256i gl_f64x8_to_i32x8(gl_f64x8 v) { return _mm256_inserti128_si256(_mm256_castsi128_si256(_mm256_cvttpd_epi32(v.lo)), _mm256_cvttpd_epi32(v.hi), 1); }
GL_INLINE __m256i gl_pd_masks_to_i32x8(__m256d mlo, __m256d mhi) {
    __m256 p = _mm256_shuffle_ps(_mm256_castpd_ps(mlo), _mm256_castpd_ps(mhi), _MM_SHUFFLE(2, 0, 2, 0));
    return _mm256_permute4x64_epi64(_mm256_castps_si256(p), 0xD8);
}
GL_INLINE __m256i gl_f64x8_cmp_eq(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(_mm256_cmp_pd(a.lo, b.lo, _CMP_EQ_OQ), _mm256_cmp_pd(a.hi, b.hi, _CMP_EQ_OQ)); }
GL_INLINE __m256i gl_f64x8_cmp_ne(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(_mm256_cmp_pd(a.lo, b.lo, _CMP_NEQ_UQ), _mm256_cmp_pd(a.hi, b.hi, _CMP_NEQ_UQ)); }
GL_INLINE __m256i gl_f64x8_cmp_lt(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(_mm256_cmp_pd(a.lo, b.lo, _CMP_LT_OQ), _mm256_cmp_pd(a.hi, b.hi, _CMP_LT_OQ)); }
GL_INLINE __m256i gl_f64x8_cmp_le(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(_mm256_cmp_pd(a.lo, b.lo, _CMP_LE_OQ), _mm256_cmp_pd(a.hi, b.hi, _CMP_LE_OQ)); }
GL_INLINE __m256i gl_f64x8_cmp_gt(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(_mm256_cmp_pd(a.lo, b.lo, _CMP_GT_OQ), _mm256_cmp_pd(a.hi, b.hi, _CMP_GT_OQ)); }
GL_INLINE __m256i gl_f64x8_cmp_ge(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(_mm256_cmp_pd(a.lo, b.lo, _CMP_GE_OQ), _mm256_cmp_pd(a.hi, b.hi, _CMP_GE_OQ)); }
GL_INLINE __m256i gl_f64x8_isnan(gl_f64x8 a) { return gl_pd_masks_to_i32x8(_mm256_cmp_pd(a.lo, a.lo, _CMP_UNORD_Q), _mm256_cmp_pd(a.hi, a.hi, _CMP_UNORD_Q)); }
GL_INLINE __m256i gl_f64x8_isfinite(gl_f64x8 a) { __m256d z = _mm256_setzero_pd(); return gl_pd_masks_to_i32x8(_mm256_cmp_pd(_mm256_sub_pd(a.lo, a.lo), z, _CMP_EQ_OQ), _mm256_cmp_pd(_mm256_sub_pd(a.hi, a.hi), z, _CMP_EQ_OQ)); }
GL_INLINE gl_f64x8 gl_f64x8_blendv(gl_f64x8 a, gl_f64x8 b, __m256i m) {
    __m256d mlo = _mm256_castsi256_pd(_mm256_cvtepi32_epi64(_mm256_castsi256_si128(m)));
    __m256d mhi = _mm256_castsi256_pd(_mm256_cvtepi32_epi64(_mm256_extracti128_si256(m, 1)));
    gl_f64x8 r = { _mm256_blendv_pd(a.lo, b.lo, mlo), _mm256_blendv_pd(a.hi, b.hi, mhi) };
    return r;
}
GL_INLINE gl_f64x8 gl_f64x8_gather(const double* base, __m256i idx) {
    gl_f64x8 r = { _mm256_i32gather_pd(base, _mm256_castsi256_si128(idx), 8), _mm256_i32gather_pd(base, _mm256_extracti128_si256(idx, 1), 8) };
    return r;
}
GL_INLINE gl_f64x8 gl_f64x8_pow(gl_f64x8 base, gl_f64x8 exp) {
    _Alignas(32) double ba[8], ea[8], oa[8];
    _mm256_store_pd(ba, base.lo); _mm256_store_pd(ba + 4, base.hi);
    _mm256_store_pd(ea, exp.lo); _mm256_store_pd(ea + 4, exp.hi);
    for (int i = 0; i < 8; ++i) { oa[i] = pow(ba[i], ea[i]); }
    gl_f64x8 r = { _mm256_load_pd(oa), _mm256_load_pd(oa + 4) };
    return r;
}
GL_INLINE __m256 gl_f32x8_neg(__m256 a) { return _mm256_xor_ps(a, _mm256_set1_ps(-0.0f)); }
GL_INLINE __m256 gl_f32x8_abs(__m256 a) { return _mm256_andnot_ps(_mm256_set1_ps(-0.0f), a); }
GL_INLINE __m256 gl_f32x8_pow(__m256 base, __m256 exp) {
    _Alignas(32) float ba[8], ea[8], oa[8];
    _mm256_store_ps(ba, base); _mm256_store_ps(ea, exp);
    for (int i = 0; i < 8; ++i) { oa[i] = powf(ba[i], ea[i]); }
    return _mm256_load_ps(oa);
}
GL_INLINE __m256i gl_i32x8_neg(__m256i a) { return _mm256_sub_epi32(_mm256_setzero_si256(), a); }
GL_INLINE __m256i gl_i32x8_shl(__m256i a, __m256i b) { return _mm256_sllv_epi32(a, _mm256_and_si256(b, _mm256_set1_epi32(31))); }
GL_INLINE __m256i gl_i32x8_shr(__m256i a, __m256i b) { return _mm256_srav_epi32(a, _mm256_and_si256(b, _mm256_set1_epi32(31))); }
GL_INLINE __m256i gl_i32x8_ushr(__m256i a, __m256i b) { return _mm256_srlv_epi32(a, _mm256_and_si256(b, _mm256_set1_epi32(31))); }
GL_INLINE __m256i gl_i32x8_cmp_ne(__m256i a, __m256i b) { return _mm256_xor_si256(_mm256_cmpeq_epi32(a, b), _mm256_set1_epi32(-1)); }
GL_INLINE __m256i gl_i32x8_cmp_ge(__m256i a, __m256i b) { return _mm256_xor_si256(_mm256_cmpgt_epi32(b, a), _mm256_set1_epi32(-1)); }
GL_INLINE __m256i gl_i32x8_cmp_le(__m256i a, __m256i b) { return _mm256_xor_si256(_mm256_cmpgt_epi32(a, b), _mm256_set1_epi32(-1)); }
#endif

GL_NOINLINE GL_PURE float gl_perlin_3d(int32_t permOff, double x, double y, double z, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);

GL_NOINLINE GL_PURE float gl_perlin_3d(int32_t permOff, double x, double y, double z, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)permOff;
    (void)x;
    (void)y;
    (void)z;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double fxD = 0.0;
    double fyD = 0.0;
    double fzD = 0.0;
    int32_t fx = 0;
    int32_t fy = 0;
    int32_t fz = 0;
    float rx = 0.0f;
    float ry = 0.0f;
    float rz = 0.0f;
    int32_t x0 = 0;
    int32_t x1 = 0;
    int32_t xy00 = 0;
    int32_t xy01 = 0;
    int32_t z000 = 0;
    int32_t z001 = 0;
    float rx1 = 0.0f;
    float ry1 = 0.0f;
    float rz1 = 0.0f;
    float d000 = 0.0f;
    float d001 = 0.0f;
    float d010 = 0.0f;
    float d011 = 0.0f;
    int32_t xy10 = 0;
    int32_t xy11 = 0;
    int32_t z100 = 0;
    int32_t z101 = 0;
    float d100 = 0.0f;
    float d101 = 0.0f;
    float d110 = 0.0f;
    float d111 = 0.0f;
    float u = 0.0f;
    float v = 0.0f;
    float w = 0.0f;
    float x00 = 0.0f;
    float x10 = 0.0f;
    float x01 = 0.0f;
    float x11 = 0.0f;
    float y0 = 0.0f;
    float y1 = 0.0f;
    fxD = 0.0;
    fyD = 0.0;
    fzD = 0.0;
    fx = 0;
    fy = 0;
    fz = 0;
    rx = 0.00000000f;
    ry = 0.00000000f;
    rz = 0.00000000f;
    x0 = 0;
    x1 = 0;
    xy00 = 0;
    xy01 = 0;
    z000 = 0;
    z001 = 0;
    rx1 = 0.00000000f;
    ry1 = 0.00000000f;
    rz1 = 0.00000000f;
    d000 = 0.00000000f;
    d001 = 0.00000000f;
    d010 = 0.00000000f;
    d011 = 0.00000000f;
    xy10 = 0;
    xy11 = 0;
    z100 = 0;
    z101 = 0;
    d100 = 0.00000000f;
    d101 = 0.00000000f;
    d110 = 0.00000000f;
    d111 = 0.00000000f;
    u = 0.00000000f;
    v = 0.00000000f;
    w = 0.00000000f;
    x00 = 0.00000000f;
    x10 = 0.00000000f;
    x01 = 0.00000000f;
    x11 = 0.00000000f;
    y0 = 0.00000000f;
    y1 = 0.00000000f;
    fxD = floor(x);
    fyD = floor(y);
    fzD = floor(z);
    fx = ((int32_t)(fxD));
    fy = ((int32_t)(fyD));
    fz = ((int32_t)(fzD));
    rx = ((float)((x - fxD)));
    ry = ((float)((y - fyD)));
    rz = ((float)((z - fzD)));
    x0 = gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (fx & 255)))];
    x1 = gl_i32_ushr((int32_t)(x0), (int32_t)(8));
    xy00 = gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(x0, fy) & 255)))];
    xy01 = gl_i32_ushr((int32_t)(xy00), (int32_t)(8));
    z000 = gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(xy00, fz) & 255)))];
    z001 = gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(xy01, fz) & 255)))];
    rx1 = (rx - 1.00000000f);
    ry1 = (ry - 1.00000000f);
    rz1 = (rz - 1.00000000f);
    d000 = ((((z000 & 15) < 8)) ? (((((z000 & 15) < 4)) ? ((((((z000 & 15) & 2) == 0)) ? ((((((z000 & 15) & 1) == 0)) ? ((rx + ry)) : ((ry - rx)))) : ((((((z000 & 15) & 1) == 0)) ? ((rx - ry)) : (((-rx) - ry)))))) : ((((((z000 & 15) & 2) == 0)) ? ((((((z000 & 15) & 1) == 0)) ? ((rx + rz)) : ((rz - rx)))) : ((((((z000 & 15) & 1) == 0)) ? ((rx - rz)) : (((-rx) - rz)))))))) : (((((z000 & 15) < 12)) ? ((((((z000 & 15) & 2) == 0)) ? ((((((z000 & 15) & 1) == 0)) ? ((ry + rz)) : ((rz - ry)))) : ((((((z000 & 15) & 1) == 0)) ? ((ry - rz)) : (((-ry) - rz)))))) : ((((((z000 & 15) & 2) == 0)) ? ((((((z000 & 15) & 1) == 0)) ? ((rx + ry)) : ((rz - ry)))) : ((((((z000 & 15) & 1) == 0)) ? ((ry - rx)) : (((-ry) - rz)))))))));
    d001 = ((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) < 8)) ? (((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) < 4)) ? ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx + ry)) : ((ry - rx)))) : ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx - ry)) : (((-rx) - ry)))))) : ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx + rz1)) : ((rz1 - rx)))) : ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx - rz1)) : (((-rx) - rz1)))))))) : (((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) < 12)) ? ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry + rz1)) : ((rz1 - ry)))) : ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry - rz1)) : (((-ry) - rz1)))))) : ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx + ry)) : ((rz1 - ry)))) : ((((((gl_i32_ushr((int32_t)(z000), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry - rx)) : (((-ry) - rz1)))))))));
    d010 = ((((z001 & 15) < 8)) ? (((((z001 & 15) < 4)) ? ((((((z001 & 15) & 2) == 0)) ? ((((((z001 & 15) & 1) == 0)) ? ((rx + ry1)) : ((ry1 - rx)))) : ((((((z001 & 15) & 1) == 0)) ? ((rx - ry1)) : (((-rx) - ry1)))))) : ((((((z001 & 15) & 2) == 0)) ? ((((((z001 & 15) & 1) == 0)) ? ((rx + rz)) : ((rz - rx)))) : ((((((z001 & 15) & 1) == 0)) ? ((rx - rz)) : (((-rx) - rz)))))))) : (((((z001 & 15) < 12)) ? ((((((z001 & 15) & 2) == 0)) ? ((((((z001 & 15) & 1) == 0)) ? ((ry1 + rz)) : ((rz - ry1)))) : ((((((z001 & 15) & 1) == 0)) ? ((ry1 - rz)) : (((-ry1) - rz)))))) : ((((((z001 & 15) & 2) == 0)) ? ((((((z001 & 15) & 1) == 0)) ? ((rx + ry1)) : ((rz - ry1)))) : ((((((z001 & 15) & 1) == 0)) ? ((ry1 - rx)) : (((-ry1) - rz)))))))));
    d011 = ((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) < 8)) ? (((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) < 4)) ? ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx + ry1)) : ((ry1 - rx)))) : ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx - ry1)) : (((-rx) - ry1)))))) : ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx + rz1)) : ((rz1 - rx)))) : ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx - rz1)) : (((-rx) - rz1)))))))) : (((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) < 12)) ? ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry1 + rz1)) : ((rz1 - ry1)))) : ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry1 - rz1)) : (((-ry1) - rz1)))))) : ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx + ry1)) : ((rz1 - ry1)))) : ((((((gl_i32_ushr((int32_t)(z001), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry1 - rx)) : (((-ry1) - rz1)))))))));
    xy10 = gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(x1, fy) & 255)))];
    xy11 = gl_i32_ushr((int32_t)(xy10), (int32_t)(8));
    z100 = gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(xy10, fz) & 255)))];
    z101 = gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(xy11, fz) & 255)))];
    d100 = ((((z100 & 15) < 8)) ? (((((z100 & 15) < 4)) ? ((((((z100 & 15) & 2) == 0)) ? ((((((z100 & 15) & 1) == 0)) ? ((rx1 + ry)) : ((ry - rx1)))) : ((((((z100 & 15) & 1) == 0)) ? ((rx1 - ry)) : (((-rx1) - ry)))))) : ((((((z100 & 15) & 2) == 0)) ? ((((((z100 & 15) & 1) == 0)) ? ((rx1 + rz)) : ((rz - rx1)))) : ((((((z100 & 15) & 1) == 0)) ? ((rx1 - rz)) : (((-rx1) - rz)))))))) : (((((z100 & 15) < 12)) ? ((((((z100 & 15) & 2) == 0)) ? ((((((z100 & 15) & 1) == 0)) ? ((ry + rz)) : ((rz - ry)))) : ((((((z100 & 15) & 1) == 0)) ? ((ry - rz)) : (((-ry) - rz)))))) : ((((((z100 & 15) & 2) == 0)) ? ((((((z100 & 15) & 1) == 0)) ? ((rx1 + ry)) : ((rz - ry)))) : ((((((z100 & 15) & 1) == 0)) ? ((ry - rx1)) : (((-ry) - rz)))))))));
    d101 = ((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) < 8)) ? (((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) < 4)) ? ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 + ry)) : ((ry - rx1)))) : ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 - ry)) : (((-rx1) - ry)))))) : ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 + rz1)) : ((rz1 - rx1)))) : ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 - rz1)) : (((-rx1) - rz1)))))))) : (((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) < 12)) ? ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry + rz1)) : ((rz1 - ry)))) : ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry - rz1)) : (((-ry) - rz1)))))) : ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 + ry)) : ((rz1 - ry)))) : ((((((gl_i32_ushr((int32_t)(z100), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry - rx1)) : (((-ry) - rz1)))))))));
    d110 = ((((z101 & 15) < 8)) ? (((((z101 & 15) < 4)) ? ((((((z101 & 15) & 2) == 0)) ? ((((((z101 & 15) & 1) == 0)) ? ((rx1 + ry1)) : ((ry1 - rx1)))) : ((((((z101 & 15) & 1) == 0)) ? ((rx1 - ry1)) : (((-rx1) - ry1)))))) : ((((((z101 & 15) & 2) == 0)) ? ((((((z101 & 15) & 1) == 0)) ? ((rx1 + rz)) : ((rz - rx1)))) : ((((((z101 & 15) & 1) == 0)) ? ((rx1 - rz)) : (((-rx1) - rz)))))))) : (((((z101 & 15) < 12)) ? ((((((z101 & 15) & 2) == 0)) ? ((((((z101 & 15) & 1) == 0)) ? ((ry1 + rz)) : ((rz - ry1)))) : ((((((z101 & 15) & 1) == 0)) ? ((ry1 - rz)) : (((-ry1) - rz)))))) : ((((((z101 & 15) & 2) == 0)) ? ((((((z101 & 15) & 1) == 0)) ? ((rx1 + ry1)) : ((rz - ry1)))) : ((((((z101 & 15) & 1) == 0)) ? ((ry1 - rx1)) : (((-ry1) - rz)))))))));
    d111 = ((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) < 8)) ? (((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) < 4)) ? ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 + ry1)) : ((ry1 - rx1)))) : ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 - ry1)) : (((-rx1) - ry1)))))) : ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 + rz1)) : ((rz1 - rx1)))) : ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 - rz1)) : (((-rx1) - rz1)))))))) : (((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) < 12)) ? ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry1 + rz1)) : ((rz1 - ry1)))) : ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry1 - rz1)) : (((-ry1) - rz1)))))) : ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 2) == 0)) ? ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 1) == 0)) ? ((rx1 + ry1)) : ((rz1 - ry1)))) : ((((((gl_i32_ushr((int32_t)(z101), (int32_t)(8)) & 15) & 1) == 0)) ? ((ry1 - rx1)) : (((-ry1) - rz1)))))))));
    u = (((rx * rx) * rx) * ((rx * ((rx * 6.00000000f) - 15.0000000f)) + 10.0000000f));
    v = (((ry * ry) * ry) * ((ry * ((ry * 6.00000000f) - 15.0000000f)) + 10.0000000f));
    w = (((rz * rz) * rz) * ((rz * ((rz * 6.00000000f) - 15.0000000f)) + 10.0000000f));
    x00 = (d000 + (u * (d100 - d000)));
    x10 = (d010 + (u * (d110 - d010)));
    x01 = (d001 + (u * (d101 - d001)));
    x11 = (d011 + (u * (d111 - d011)));
    y0 = (x00 + (v * (x10 - x00)));
    y1 = (x01 + (v * (x11 - x01)));
    return (y0 + (w * (y1 - y0)));
}

#if defined(__AVX2__)
GL_NOINLINE __m256 gl_perlin_3d_v8(__m256i permOff, gl_f64x8 x, gl_f64x8 y, gl_f64x8 z, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);

GL_NOINLINE __m256 gl_perlin_3d_v8(__m256i permOff, gl_f64x8 x, gl_f64x8 y, gl_f64x8 z, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)permOff;
    (void)x;
    (void)y;
    (void)z;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 fxD = gl_f64x8_zero();
    gl_f64x8 fyD = gl_f64x8_zero();
    gl_f64x8 fzD = gl_f64x8_zero();
    __m256i fx = _mm256_setzero_si256();
    __m256i fy = _mm256_setzero_si256();
    __m256i fz = _mm256_setzero_si256();
    __m256 rx = _mm256_setzero_ps();
    __m256 ry = _mm256_setzero_ps();
    __m256 rz = _mm256_setzero_ps();
    __m256i x0 = _mm256_setzero_si256();
    __m256i x1 = _mm256_setzero_si256();
    __m256i xy00 = _mm256_setzero_si256();
    __m256i xy01 = _mm256_setzero_si256();
    __m256i z000 = _mm256_setzero_si256();
    __m256i z001 = _mm256_setzero_si256();
    __m256 rx1 = _mm256_setzero_ps();
    __m256 ry1 = _mm256_setzero_ps();
    __m256 rz1 = _mm256_setzero_ps();
    __m256 d000 = _mm256_setzero_ps();
    __m256 d001 = _mm256_setzero_ps();
    __m256 d010 = _mm256_setzero_ps();
    __m256 d011 = _mm256_setzero_ps();
    __m256i xy10 = _mm256_setzero_si256();
    __m256i xy11 = _mm256_setzero_si256();
    __m256i z100 = _mm256_setzero_si256();
    __m256i z101 = _mm256_setzero_si256();
    __m256 d100 = _mm256_setzero_ps();
    __m256 d101 = _mm256_setzero_ps();
    __m256 d110 = _mm256_setzero_ps();
    __m256 d111 = _mm256_setzero_ps();
    __m256 u = _mm256_setzero_ps();
    __m256 v = _mm256_setzero_ps();
    __m256 w = _mm256_setzero_ps();
    __m256 x00 = _mm256_setzero_ps();
    __m256 x10 = _mm256_setzero_ps();
    __m256 x01 = _mm256_setzero_ps();
    __m256 x11 = _mm256_setzero_ps();
    __m256 y0 = _mm256_setzero_ps();
    __m256 y1 = _mm256_setzero_ps();
    fxD = gl_f64x8_set1(0.0);
    fyD = gl_f64x8_set1(0.0);
    fzD = gl_f64x8_set1(0.0);
    fx = _mm256_set1_epi32(0);
    fy = _mm256_set1_epi32(0);
    fz = _mm256_set1_epi32(0);
    rx = _mm256_set1_ps(0.00000000f);
    ry = _mm256_set1_ps(0.00000000f);
    rz = _mm256_set1_ps(0.00000000f);
    x0 = _mm256_set1_epi32(0);
    x1 = _mm256_set1_epi32(0);
    xy00 = _mm256_set1_epi32(0);
    xy01 = _mm256_set1_epi32(0);
    z000 = _mm256_set1_epi32(0);
    z001 = _mm256_set1_epi32(0);
    rx1 = _mm256_set1_ps(0.00000000f);
    ry1 = _mm256_set1_ps(0.00000000f);
    rz1 = _mm256_set1_ps(0.00000000f);
    d000 = _mm256_set1_ps(0.00000000f);
    d001 = _mm256_set1_ps(0.00000000f);
    d010 = _mm256_set1_ps(0.00000000f);
    d011 = _mm256_set1_ps(0.00000000f);
    xy10 = _mm256_set1_epi32(0);
    xy11 = _mm256_set1_epi32(0);
    z100 = _mm256_set1_epi32(0);
    z101 = _mm256_set1_epi32(0);
    d100 = _mm256_set1_ps(0.00000000f);
    d101 = _mm256_set1_ps(0.00000000f);
    d110 = _mm256_set1_ps(0.00000000f);
    d111 = _mm256_set1_ps(0.00000000f);
    u = _mm256_set1_ps(0.00000000f);
    v = _mm256_set1_ps(0.00000000f);
    w = _mm256_set1_ps(0.00000000f);
    x00 = _mm256_set1_ps(0.00000000f);
    x10 = _mm256_set1_ps(0.00000000f);
    x01 = _mm256_set1_ps(0.00000000f);
    x11 = _mm256_set1_ps(0.00000000f);
    y0 = _mm256_set1_ps(0.00000000f);
    y1 = _mm256_set1_ps(0.00000000f);
    fxD = gl_f64x8_floor(x);
    fyD = gl_f64x8_floor(y);
    fzD = gl_f64x8_floor(z);
    fx = gl_f64x8_to_i32x8(fxD);
    fy = gl_f64x8_to_i32x8(fyD);
    fz = gl_f64x8_to_i32x8(fzD);
    rx = gl_f64x8_to_f32x8(gl_f64x8_sub(x, fxD));
    ry = gl_f64x8_to_f32x8(gl_f64x8_sub(y, fyD));
    rz = gl_f64x8_to_f32x8(gl_f64x8_sub(z, fzD));
    x0 = _mm256_i32gather_epi32(gl_perlin_padj_all, _mm256_add_epi32(permOff, _mm256_and_si256(fx, _mm256_set1_epi32(255))), 4);
    x1 = gl_i32x8_ushr(x0, _mm256_set1_epi32(8));
    xy00 = _mm256_i32gather_epi32(gl_perlin_padj_all, _mm256_add_epi32(permOff, _mm256_and_si256(_mm256_add_epi32(x0, fy), _mm256_set1_epi32(255))), 4);
    xy01 = gl_i32x8_ushr(xy00, _mm256_set1_epi32(8));
    z000 = _mm256_i32gather_epi32(gl_perlin_padj_all, _mm256_add_epi32(permOff, _mm256_and_si256(_mm256_add_epi32(xy00, fz), _mm256_set1_epi32(255))), 4);
    z001 = _mm256_i32gather_epi32(gl_perlin_padj_all, _mm256_add_epi32(permOff, _mm256_and_si256(_mm256_add_epi32(xy01, fz), _mm256_set1_epi32(255))), 4);
    rx1 = _mm256_sub_ps(rx, _mm256_set1_ps(1.00000000f));
    ry1 = _mm256_sub_ps(ry, _mm256_set1_ps(1.00000000f));
    rz1 = _mm256_sub_ps(rz, _mm256_set1_ps(1.00000000f));
    d000 = _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry), rz), _mm256_sub_ps(ry, rx), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, ry), _mm256_add_ps(rx, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry), rz), _mm256_sub_ps(ry, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, ry), _mm256_add_ps(ry, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(12), _mm256_and_si256(z000, _mm256_set1_epi32(15))))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx), rz), _mm256_sub_ps(rx, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, rx), _mm256_add_ps(rx, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx), ry), _mm256_sub_ps(rx, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(ry, rx), _mm256_add_ps(rx, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z000, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(4), _mm256_and_si256(z000, _mm256_set1_epi32(15))))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(8), _mm256_and_si256(z000, _mm256_set1_epi32(15)))));
    d001 = _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry), rz1), _mm256_sub_ps(ry, rx), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, ry), _mm256_add_ps(rx, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry), rz1), _mm256_sub_ps(ry, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, ry), _mm256_add_ps(ry, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(12), _mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15))))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx), rz1), _mm256_sub_ps(rx, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, rx), _mm256_add_ps(rx, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx), ry), _mm256_sub_ps(rx, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(ry, rx), _mm256_add_ps(rx, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(4), _mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15))))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(8), _mm256_and_si256(gl_i32x8_ushr(z000, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)))));
    d010 = _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry1), rz), _mm256_sub_ps(ry1, rx), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, ry1), _mm256_add_ps(rx, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry1), rz), _mm256_sub_ps(ry1, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, ry1), _mm256_add_ps(ry1, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(12), _mm256_and_si256(z001, _mm256_set1_epi32(15))))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx), rz), _mm256_sub_ps(rx, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, rx), _mm256_add_ps(rx, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx), ry1), _mm256_sub_ps(rx, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(ry1, rx), _mm256_add_ps(rx, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z001, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(4), _mm256_and_si256(z001, _mm256_set1_epi32(15))))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(8), _mm256_and_si256(z001, _mm256_set1_epi32(15)))));
    d011 = _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry1), rz1), _mm256_sub_ps(ry1, rx), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, ry1), _mm256_add_ps(rx, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry1), rz1), _mm256_sub_ps(ry1, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, ry1), _mm256_add_ps(ry1, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(12), _mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15))))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx), rz1), _mm256_sub_ps(rx, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, rx), _mm256_add_ps(rx, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx), ry1), _mm256_sub_ps(rx, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(ry1, rx), _mm256_add_ps(rx, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(4), _mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15))))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(8), _mm256_and_si256(gl_i32x8_ushr(z001, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)))));
    xy10 = _mm256_i32gather_epi32(gl_perlin_padj_all, _mm256_add_epi32(permOff, _mm256_and_si256(_mm256_add_epi32(x1, fy), _mm256_set1_epi32(255))), 4);
    xy11 = gl_i32x8_ushr(xy10, _mm256_set1_epi32(8));
    z100 = _mm256_i32gather_epi32(gl_perlin_padj_all, _mm256_add_epi32(permOff, _mm256_and_si256(_mm256_add_epi32(xy10, fz), _mm256_set1_epi32(255))), 4);
    z101 = _mm256_i32gather_epi32(gl_perlin_padj_all, _mm256_add_epi32(permOff, _mm256_and_si256(_mm256_add_epi32(xy11, fz), _mm256_set1_epi32(255))), 4);
    d100 = _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry), rz), _mm256_sub_ps(ry, rx1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, ry), _mm256_add_ps(rx1, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry), rz), _mm256_sub_ps(ry, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, ry), _mm256_add_ps(ry, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(12), _mm256_and_si256(z100, _mm256_set1_epi32(15))))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx1), rz), _mm256_sub_ps(rx1, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, rx1), _mm256_add_ps(rx1, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx1), ry), _mm256_sub_ps(rx1, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(ry, rx1), _mm256_add_ps(rx1, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z100, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(4), _mm256_and_si256(z100, _mm256_set1_epi32(15))))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(8), _mm256_and_si256(z100, _mm256_set1_epi32(15)))));
    d101 = _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry), rz1), _mm256_sub_ps(ry, rx1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, ry), _mm256_add_ps(rx1, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry), rz1), _mm256_sub_ps(ry, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, ry), _mm256_add_ps(ry, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(12), _mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15))))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx1), rz1), _mm256_sub_ps(rx1, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, rx1), _mm256_add_ps(rx1, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx1), ry), _mm256_sub_ps(rx1, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(ry, rx1), _mm256_add_ps(rx1, ry), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(4), _mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15))))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(8), _mm256_and_si256(gl_i32x8_ushr(z100, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)))));
    d110 = _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry1), rz), _mm256_sub_ps(ry1, rx1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, ry1), _mm256_add_ps(rx1, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry1), rz), _mm256_sub_ps(ry1, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, ry1), _mm256_add_ps(ry1, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(12), _mm256_and_si256(z101, _mm256_set1_epi32(15))))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx1), rz), _mm256_sub_ps(rx1, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz, rx1), _mm256_add_ps(rx1, rz), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx1), ry1), _mm256_sub_ps(rx1, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(ry1, rx1), _mm256_add_ps(rx1, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(z101, _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(4), _mm256_and_si256(z101, _mm256_set1_epi32(15))))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(8), _mm256_and_si256(z101, _mm256_set1_epi32(15)))));
    d111 = _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry1), rz1), _mm256_sub_ps(ry1, rx1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, ry1), _mm256_add_ps(rx1, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(ry1), rz1), _mm256_sub_ps(ry1, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, ry1), _mm256_add_ps(ry1, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(12), _mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15))))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx1), rz1), _mm256_sub_ps(rx1, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(rz1, rx1), _mm256_add_ps(rx1, rz1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_blendv_ps(_mm256_sub_ps(gl_f32x8_neg(rx1), ry1), _mm256_sub_ps(rx1, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_blendv_ps(_mm256_sub_ps(ry1, rx1), _mm256_add_ps(rx1, ry1), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(1)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpeq_epi32(_mm256_and_si256(_mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)), _mm256_set1_epi32(2)), _mm256_set1_epi32(0)))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(4), _mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15))))), _mm256_castsi256_ps(_mm256_cmpgt_epi32(_mm256_set1_epi32(8), _mm256_and_si256(gl_i32x8_ushr(z101, _mm256_set1_epi32(8)), _mm256_set1_epi32(15)))));
    u = _mm256_mul_ps(_mm256_mul_ps(_mm256_mul_ps(rx, rx), rx), _mm256_add_ps(_mm256_mul_ps(rx, _mm256_sub_ps(_mm256_mul_ps(rx, _mm256_set1_ps(6.00000000f)), _mm256_set1_ps(15.0000000f))), _mm256_set1_ps(10.0000000f)));
    v = _mm256_mul_ps(_mm256_mul_ps(_mm256_mul_ps(ry, ry), ry), _mm256_add_ps(_mm256_mul_ps(ry, _mm256_sub_ps(_mm256_mul_ps(ry, _mm256_set1_ps(6.00000000f)), _mm256_set1_ps(15.0000000f))), _mm256_set1_ps(10.0000000f)));
    w = _mm256_mul_ps(_mm256_mul_ps(_mm256_mul_ps(rz, rz), rz), _mm256_add_ps(_mm256_mul_ps(rz, _mm256_sub_ps(_mm256_mul_ps(rz, _mm256_set1_ps(6.00000000f)), _mm256_set1_ps(15.0000000f))), _mm256_set1_ps(10.0000000f)));
    x00 = _mm256_add_ps(d000, _mm256_mul_ps(u, _mm256_sub_ps(d100, d000)));
    x10 = _mm256_add_ps(d010, _mm256_mul_ps(u, _mm256_sub_ps(d110, d010)));
    x01 = _mm256_add_ps(d001, _mm256_mul_ps(u, _mm256_sub_ps(d101, d001)));
    x11 = _mm256_add_ps(d011, _mm256_mul_ps(u, _mm256_sub_ps(d111, d011)));
    y0 = _mm256_add_ps(x00, _mm256_mul_ps(v, _mm256_sub_ps(x10, x00)));
    y1 = _mm256_add_ps(x01, _mm256_mul_ps(v, _mm256_sub_ps(x11, x01)));
    return _mm256_add_ps(y0, _mm256_mul_ps(w, _mm256_sub_ps(y1, y0)));
}

#endif

static int32_t gl_v_ne_gl_cpu_biome_climate6_chunk(
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t quart_size_y,
    float* GL_RESTRICT out_interleaved6,
    const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins
) {
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    if (out_interleaved6 == NULL || quart_size_y <= 0) {
        return -1;
    }
#if defined(__AVX2__)
    const __m256i gl_lx_off = _mm256_setr_epi32(0, 4, 8, 12, 0, 4, 8, 12);
    const __m256i bx_v8 = _mm256_add_epi32(_mm256_set1_epi32(origin_bx), gl_lx_off);
    (void)bx_v8;
    for (int32_t gl_batch = 0; gl_batch < 2; ++gl_batch) {
        const int32_t gl_z0 = gl_i32_add(origin_bz, gl_batch << 3);
        const __m256i bz_v8 = _mm256_add_epi32(_mm256_set1_epi32(gl_z0), _mm256_setr_epi32(0, 0, 0, 0, 4, 4, 4, 4));
        (void)bz_v8;
        const size_t gl_col_start = (size_t)gl_batch << 3;
        __m256 out_ch0_v8 = _mm256_setzero_ps();
        __m256 out_ch1_v8 = _mm256_setzero_ps();
        __m256 out_ch2_v8 = _mm256_setzero_ps();
        __m256 out_ch3_v8 = _mm256_setzero_ps();
        __m256 out_ch4_v8 = _mm256_setzero_ps();
        __m256 out_ch5_v8 = _mm256_setzero_ps();
        gl_f64x8 nx_0_v8 = gl_f64x8_zero();
        gl_f64x8 ny_1_v8 = gl_f64x8_zero();
        gl_f64x8 nz_2_v8 = gl_f64x8_zero();
        gl_f64x8 wc_3_v8 = gl_f64x8_zero();
        gl_f64x8 wc_4_v8 = gl_f64x8_zero();
        gl_f64x8 wc_5_v8 = gl_f64x8_zero();
        gl_f64x8 wc_6_v8 = gl_f64x8_zero();
        gl_f64x8 wc_7_v8 = gl_f64x8_zero();
        gl_f64x8 wc_8_v8 = gl_f64x8_zero();
        gl_f64x8 wc_9_v8 = gl_f64x8_zero();
        gl_f64x8 wc_10_v8 = gl_f64x8_zero();
        gl_f64x8 wc_11_v8 = gl_f64x8_zero();
        gl_f64x8 wc_12_v8 = gl_f64x8_zero();
        gl_f64x8 wc_13_v8 = gl_f64x8_zero();
        gl_f64x8 wc_14_v8 = gl_f64x8_zero();
        __m256 n_15_v8 = _mm256_setzero_ps();
        gl_f64x8 nx_16_v8 = gl_f64x8_zero();
        gl_f64x8 ny_17_v8 = gl_f64x8_zero();
        gl_f64x8 nz_18_v8 = gl_f64x8_zero();
        gl_f64x8 wc_19_v8 = gl_f64x8_zero();
        gl_f64x8 wc_20_v8 = gl_f64x8_zero();
        gl_f64x8 wc_21_v8 = gl_f64x8_zero();
        gl_f64x8 wc_22_v8 = gl_f64x8_zero();
        gl_f64x8 wc_23_v8 = gl_f64x8_zero();
        gl_f64x8 wc_24_v8 = gl_f64x8_zero();
        gl_f64x8 wc_25_v8 = gl_f64x8_zero();
        gl_f64x8 wc_26_v8 = gl_f64x8_zero();
        gl_f64x8 wc_27_v8 = gl_f64x8_zero();
        gl_f64x8 wc_28_v8 = gl_f64x8_zero();
        gl_f64x8 wc_29_v8 = gl_f64x8_zero();
        gl_f64x8 wc_30_v8 = gl_f64x8_zero();
        __m256 n_31_v8 = _mm256_setzero_ps();
        __m256 cse_1_v8 = _mm256_setzero_ps();
        __m256 cse_2_v8 = _mm256_setzero_ps();
        __m256 cse_3_v8 = _mm256_setzero_ps();
        __m256 cse_4_v8 = _mm256_setzero_ps();
        __m256 cse_5_v8 = _mm256_setzero_ps();
        __m256 cse_6_v8 = _mm256_setzero_ps();
        __m256 cse_7_v8 = _mm256_setzero_ps();
        __m256 cse_8_v8 = _mm256_setzero_ps();
        nx_0_v8 = gl_f64x8_set1(0.0);
        ny_1_v8 = gl_f64x8_set1(0.0);
        nz_2_v8 = gl_f64x8_set1(0.0);
        wc_3_v8 = gl_f64x8_set1(0.0);
        wc_4_v8 = gl_f64x8_set1(0.0);
        wc_5_v8 = gl_f64x8_set1(0.0);
        wc_6_v8 = gl_f64x8_set1(0.0);
        wc_7_v8 = gl_f64x8_set1(0.0);
        wc_8_v8 = gl_f64x8_set1(0.0);
        wc_9_v8 = gl_f64x8_set1(0.0);
        wc_10_v8 = gl_f64x8_set1(0.0);
        wc_11_v8 = gl_f64x8_set1(0.0);
        wc_12_v8 = gl_f64x8_set1(0.0);
        wc_13_v8 = gl_f64x8_set1(0.0);
        wc_14_v8 = gl_f64x8_set1(0.0);
        n_15_v8 = _mm256_set1_ps(0.00000000f);
        nx_16_v8 = gl_f64x8_set1(0.0);
        ny_17_v8 = gl_f64x8_set1(0.0);
        nz_18_v8 = gl_f64x8_set1(0.0);
        wc_19_v8 = gl_f64x8_set1(0.0);
        wc_20_v8 = gl_f64x8_set1(0.0);
        wc_21_v8 = gl_f64x8_set1(0.0);
        wc_22_v8 = gl_f64x8_set1(0.0);
        wc_23_v8 = gl_f64x8_set1(0.0);
        wc_24_v8 = gl_f64x8_set1(0.0);
        wc_25_v8 = gl_f64x8_set1(0.0);
        wc_26_v8 = gl_f64x8_set1(0.0);
        wc_27_v8 = gl_f64x8_set1(0.0);
        wc_28_v8 = gl_f64x8_set1(0.0);
        wc_29_v8 = gl_f64x8_set1(0.0);
        wc_30_v8 = gl_f64x8_set1(0.0);
        n_31_v8 = _mm256_set1_ps(0.00000000f);
        cse_1_v8 = _mm256_set1_ps(0.00000000f);
        cse_2_v8 = _mm256_set1_ps(0.00000000f);
        cse_3_v8 = _mm256_set1_ps(0.00000000f);
        cse_4_v8 = _mm256_set1_ps(0.00000000f);
        cse_5_v8 = _mm256_set1_ps(0.00000000f);
        cse_6_v8 = _mm256_set1_ps(0.00000000f);
        cse_7_v8 = _mm256_set1_ps(0.00000000f);
        cse_8_v8 = _mm256_set1_ps(0.00000000f);
        nx_0_v8 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx_v8), gl_f64x8_set1(0.25));
        ny_1_v8 = gl_f64x8_set1(0.0);
        nz_2_v8 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz_v8), gl_f64x8_set1(0.25));
        wc_3_v8 = gl_f64x8_mul(nx_0_v8, gl_f64x8_set1(0.0078125));
        wc_4_v8 = gl_f64x8_mul(ny_1_v8, gl_f64x8_set1(0.0078125));
        wc_5_v8 = gl_f64x8_mul(nz_2_v8, gl_f64x8_set1(0.0078125));
        wc_6_v8 = gl_f64x8_mul(nx_0_v8, gl_f64x8_set1(0.015625));
        wc_7_v8 = gl_f64x8_mul(ny_1_v8, gl_f64x8_set1(0.015625));
        wc_8_v8 = gl_f64x8_mul(nz_2_v8, gl_f64x8_set1(0.015625));
        wc_9_v8 = gl_f64x8_mul(nx_0_v8, gl_f64x8_set1(0.007954116314199396));
        wc_10_v8 = gl_f64x8_mul(ny_1_v8, gl_f64x8_set1(0.007954116314199396));
        wc_11_v8 = gl_f64x8_mul(nz_2_v8, gl_f64x8_set1(0.007954116314199396));
        wc_12_v8 = gl_f64x8_mul(nx_0_v8, gl_f64x8_set1(0.015908232628398793));
        wc_13_v8 = gl_f64x8_mul(ny_1_v8, gl_f64x8_set1(0.015908232628398793));
        wc_14_v8 = gl_f64x8_mul(nz_2_v8, gl_f64x8_set1(0.015908232628398793));
        cse_1_v8 = gl_perlin_3d_v8(_mm256_set1_epi32(0), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[0])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[1])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[2])), gl_perlin_padj_all, gl_perlin_origins);
        cse_2_v8 = gl_perlin_3d_v8(_mm256_set1_epi32(256), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[3])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[4])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[5])), gl_perlin_padj_all, gl_perlin_origins);
        cse_3_v8 = gl_perlin_3d_v8(_mm256_set1_epi32(512), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[6])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[7])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[8])), gl_perlin_padj_all, gl_perlin_origins);
        cse_4_v8 = gl_perlin_3d_v8(_mm256_set1_epi32(768), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[9])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[10])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[11])), gl_perlin_padj_all, gl_perlin_origins);
        n_15_v8 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.740740776f), cse_1_v8), _mm256_mul_ps(_mm256_set1_ps(0.370370388f), cse_2_v8)), _mm256_mul_ps(_mm256_set1_ps(0.740740776f), cse_3_v8)), _mm256_mul_ps(_mm256_set1_ps(0.370370388f), cse_4_v8));
        nx_16_v8 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx_v8), gl_f64x8_set1(0.25));
        ny_17_v8 = gl_f64x8_set1(0.0);
        nz_18_v8 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz_v8), gl_f64x8_set1(0.25));
        wc_19_v8 = gl_f64x8_mul(nx_16_v8, gl_f64x8_set1(0.0078125));
        wc_20_v8 = gl_f64x8_mul(ny_17_v8, gl_f64x8_set1(0.0078125));
        wc_21_v8 = gl_f64x8_mul(nz_18_v8, gl_f64x8_set1(0.0078125));
        wc_22_v8 = gl_f64x8_mul(nx_16_v8, gl_f64x8_set1(0.015625));
        wc_23_v8 = gl_f64x8_mul(ny_17_v8, gl_f64x8_set1(0.015625));
        wc_24_v8 = gl_f64x8_mul(nz_18_v8, gl_f64x8_set1(0.015625));
        wc_25_v8 = gl_f64x8_mul(nx_16_v8, gl_f64x8_set1(0.007954116314199396));
        wc_26_v8 = gl_f64x8_mul(ny_17_v8, gl_f64x8_set1(0.007954116314199396));
        wc_27_v8 = gl_f64x8_mul(nz_18_v8, gl_f64x8_set1(0.007954116314199396));
        wc_28_v8 = gl_f64x8_mul(nx_16_v8, gl_f64x8_set1(0.015908232628398793));
        wc_29_v8 = gl_f64x8_mul(ny_17_v8, gl_f64x8_set1(0.015908232628398793));
        wc_30_v8 = gl_f64x8_mul(nz_18_v8, gl_f64x8_set1(0.015908232628398793));
        cse_5_v8 = gl_perlin_3d_v8(_mm256_set1_epi32(1024), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[12])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[13])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_21_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_21_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_21_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_21_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_21_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[14])), gl_perlin_padj_all, gl_perlin_origins);
        cse_6_v8 = gl_perlin_3d_v8(_mm256_set1_epi32(1280), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_22_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_22_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_22_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_22_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_22_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[15])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_23_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_23_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_23_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_23_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_23_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[16])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_24_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_24_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_24_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_24_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_24_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[17])), gl_perlin_padj_all, gl_perlin_origins);
        cse_7_v8 = gl_perlin_3d_v8(_mm256_set1_epi32(1536), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_25_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_25_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_25_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_25_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_25_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[18])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_26_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_26_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_26_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_26_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_26_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[19])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_27_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_27_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_27_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_27_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_27_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[20])), gl_perlin_padj_all, gl_perlin_origins);
        cse_8_v8 = gl_perlin_3d_v8(_mm256_set1_epi32(1792), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_28_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_28_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_28_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_28_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_28_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[21])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_29_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_29_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_29_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_29_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_29_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[22])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_30_v8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_30_v8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_30_v8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_30_v8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_30_v8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[23])), gl_perlin_padj_all, gl_perlin_origins);
        n_31_v8 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.740740776f), cse_5_v8), _mm256_mul_ps(_mm256_set1_ps(0.370370388f), cse_6_v8)), _mm256_mul_ps(_mm256_set1_ps(0.740740776f), cse_7_v8)), _mm256_mul_ps(_mm256_set1_ps(0.370370388f), cse_8_v8));
        out_ch0_v8 = n_15_v8;
        out_ch1_v8 = n_31_v8;
        for (int32_t ly = 0; ly < quart_size_y; ++ly) {
            const __m256i by_v8 = _mm256_set1_epi32(gl_i32_add(origin_by, ly << 2));
            (void)by_v8;
            GL_ALIGNAS(32) float gl_ch_tmp[6][8];
            _mm256_store_ps(gl_ch_tmp[0], out_ch0_v8);
            _mm256_store_ps(gl_ch_tmp[1], out_ch1_v8);
            _mm256_store_ps(gl_ch_tmp[2], out_ch2_v8);
            _mm256_store_ps(gl_ch_tmp[3], out_ch3_v8);
            _mm256_store_ps(gl_ch_tmp[4], out_ch4_v8);
            _mm256_store_ps(gl_ch_tmp[5], out_ch5_v8);
            for (int32_t lane = 0; lane < 8; ++lane) {
                float* GL_RESTRICT gl_out6 = out_interleaved6 + ((gl_col_start + (size_t)lane) * (size_t)quart_size_y + (size_t)ly) * 6u;
                gl_out6[0] = gl_ch_tmp[0][lane];
                gl_out6[1] = gl_ch_tmp[1][lane];
                gl_out6[2] = gl_ch_tmp[2][lane];
                gl_out6[3] = gl_ch_tmp[3][lane];
                gl_out6[4] = gl_ch_tmp[4][lane];
                gl_out6[5] = gl_ch_tmp[5][lane];
            }
        }
    }
    return 0;
#else
    for (int32_t lz = 0; lz < 4; ++lz) {
        const int32_t bz = gl_i32_add(origin_bz, lz << 2);
        (void)bz;
        for (int32_t lx = 0; lx < 4; ++lx) {
            const int32_t bx = gl_i32_add(origin_bx, lx << 2);
            (void)bx;
            const size_t col_base = ((size_t)lx + (size_t)lz * 4u) * (size_t)quart_size_y;
            float out_ch0 = 0.0f;
            float out_ch1 = 0.0f;
            float out_ch2 = 0.0f;
            float out_ch3 = 0.0f;
            float out_ch4 = 0.0f;
            float out_ch5 = 0.0f;
            double nx_0 = 0.0;
            double ny_1 = 0.0;
            double nz_2 = 0.0;
            double wc_3 = 0.0;
            double wc_4 = 0.0;
            double wc_5 = 0.0;
            double wc_6 = 0.0;
            double wc_7 = 0.0;
            double wc_8 = 0.0;
            double wc_9 = 0.0;
            double wc_10 = 0.0;
            double wc_11 = 0.0;
            double wc_12 = 0.0;
            double wc_13 = 0.0;
            double wc_14 = 0.0;
            float n_15 = 0.0f;
            double nx_16 = 0.0;
            double ny_17 = 0.0;
            double nz_18 = 0.0;
            double wc_19 = 0.0;
            double wc_20 = 0.0;
            double wc_21 = 0.0;
            double wc_22 = 0.0;
            double wc_23 = 0.0;
            double wc_24 = 0.0;
            double wc_25 = 0.0;
            double wc_26 = 0.0;
            double wc_27 = 0.0;
            double wc_28 = 0.0;
            double wc_29 = 0.0;
            double wc_30 = 0.0;
            float n_31 = 0.0f;
            float cse_1 = 0.0f;
            float cse_2 = 0.0f;
            float cse_3 = 0.0f;
            float cse_4 = 0.0f;
            float cse_5 = 0.0f;
            float cse_6 = 0.0f;
            float cse_7 = 0.0f;
            float cse_8 = 0.0f;
            nx_0 = 0.0;
            ny_1 = 0.0;
            nz_2 = 0.0;
            wc_3 = 0.0;
            wc_4 = 0.0;
            wc_5 = 0.0;
            wc_6 = 0.0;
            wc_7 = 0.0;
            wc_8 = 0.0;
            wc_9 = 0.0;
            wc_10 = 0.0;
            wc_11 = 0.0;
            wc_12 = 0.0;
            wc_13 = 0.0;
            wc_14 = 0.0;
            n_15 = 0.00000000f;
            nx_16 = 0.0;
            ny_17 = 0.0;
            nz_18 = 0.0;
            wc_19 = 0.0;
            wc_20 = 0.0;
            wc_21 = 0.0;
            wc_22 = 0.0;
            wc_23 = 0.0;
            wc_24 = 0.0;
            wc_25 = 0.0;
            wc_26 = 0.0;
            wc_27 = 0.0;
            wc_28 = 0.0;
            wc_29 = 0.0;
            wc_30 = 0.0;
            n_31 = 0.00000000f;
            cse_1 = 0.00000000f;
            cse_2 = 0.00000000f;
            cse_3 = 0.00000000f;
            cse_4 = 0.00000000f;
            cse_5 = 0.00000000f;
            cse_6 = 0.00000000f;
            cse_7 = 0.00000000f;
            cse_8 = 0.00000000f;
            nx_0 = (((double)(bx)) * 0.25);
            ny_1 = 0.0;
            nz_2 = (((double)(bz)) * 0.25);
            wc_3 = (nx_0 * 0.0078125);
            wc_4 = (ny_1 * 0.0078125);
            wc_5 = (nz_2 * 0.0078125);
            wc_6 = (nx_0 * 0.015625);
            wc_7 = (ny_1 * 0.015625);
            wc_8 = (nz_2 * 0.015625);
            wc_9 = (nx_0 * 0.007954116314199396);
            wc_10 = (ny_1 * 0.007954116314199396);
            wc_11 = (nz_2 * 0.007954116314199396);
            wc_12 = (nx_0 * 0.015908232628398793);
            wc_13 = (ny_1 * 0.015908232628398793);
            wc_14 = (nz_2 * 0.015908232628398793);
            cse_1 = gl_perlin_3d(0, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(0)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(1)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(2)]), gl_perlin_padj_all, gl_perlin_origins);
            cse_2 = gl_perlin_3d(256, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(3)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(4)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(5)]), gl_perlin_padj_all, gl_perlin_origins);
            cse_3 = gl_perlin_3d(512, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(6)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(7)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(8)]), gl_perlin_padj_all, gl_perlin_origins);
            cse_4 = gl_perlin_3d(768, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(9)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(10)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(11)]), gl_perlin_padj_all, gl_perlin_origins);
            n_15 = ((((0.740740776f * cse_1) + (0.370370388f * cse_2)) + (0.740740776f * cse_3)) + (0.370370388f * cse_4));
            nx_16 = (((double)(bx)) * 0.25);
            ny_17 = 0.0;
            nz_18 = (((double)(bz)) * 0.25);
            wc_19 = (nx_16 * 0.0078125);
            wc_20 = (ny_17 * 0.0078125);
            wc_21 = (nz_18 * 0.0078125);
            wc_22 = (nx_16 * 0.015625);
            wc_23 = (ny_17 * 0.015625);
            wc_24 = (nz_18 * 0.015625);
            wc_25 = (nx_16 * 0.007954116314199396);
            wc_26 = (ny_17 * 0.007954116314199396);
            wc_27 = (nz_18 * 0.007954116314199396);
            wc_28 = (nx_16 * 0.015908232628398793);
            wc_29 = (ny_17 * 0.015908232628398793);
            wc_30 = (nz_18 * 0.015908232628398793);
            cse_5 = gl_perlin_3d(1024, (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(12)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(13)]), (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(14)]), gl_perlin_padj_all, gl_perlin_origins);
            cse_6 = gl_perlin_3d(1280, (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(15)]), (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(16)]), (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(17)]), gl_perlin_padj_all, gl_perlin_origins);
            cse_7 = gl_perlin_3d(1536, (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(18)]), (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(19)]), (((((wc_27 >= -1.6777215999999998E7) && (wc_27 < 1.6777215999999998E7))) ? (wc_27) : ((wc_27 - (floor(((wc_27 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(20)]), gl_perlin_padj_all, gl_perlin_origins);
            cse_8 = gl_perlin_3d(1792, (((((wc_28 >= -1.6777215999999998E7) && (wc_28 < 1.6777215999999998E7))) ? (wc_28) : ((wc_28 - (floor(((wc_28 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(21)]), (((((wc_29 >= -1.6777215999999998E7) && (wc_29 < 1.6777215999999998E7))) ? (wc_29) : ((wc_29 - (floor(((wc_29 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(22)]), (((((wc_30 >= -1.6777215999999998E7) && (wc_30 < 1.6777215999999998E7))) ? (wc_30) : ((wc_30 - (floor(((wc_30 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(23)]), gl_perlin_padj_all, gl_perlin_origins);
            n_31 = ((((0.740740776f * cse_5) + (0.370370388f * cse_6)) + (0.740740776f * cse_7)) + (0.370370388f * cse_8));
            out_ch0 = n_15;
            out_ch1 = n_31;
            for (int32_t ly = 0; ly < quart_size_y; ++ly) {
                const int32_t by = gl_i32_add(origin_by, ly << 2);
                (void)by;
                float* GL_RESTRICT gl_out6 = out_interleaved6 + (col_base + (size_t)ly) * 6u;
                gl_out6[0] = out_ch0;
                gl_out6[1] = out_ch1;
                gl_out6[2] = out_ch2;
                gl_out6[3] = out_ch3;
                gl_out6[4] = out_ch4;
                gl_out6[5] = out_ch5;
            }
        }
    }
    return 0;
#endif
}

/* === Native CPU Biome R-Tree Lookup (reused from GpuBiomeRTree) === */
static const int32_t gl_rtree_nodes6d[96] = {
    -5000,-5000,0,0,0,0,4000,5000,0,0,0,3750,1,5,0,-1,
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,
    4000,0,0,0,0,0,4000,0,0,0,0,0,0,0,1,1,
    0,-5000,0,0,0,0,0,-5000,0,0,0,0,0,0,2,2,
    -5000,0,0,0,0,1750,-5000,0,0,0,0,1750,0,0,3,3,
    0,5000,0,0,0,3750,0,5000,0,0,0,3750,0,0,4,4
};
static const int32_t gl_dg_base[1] = {0};
static const int64_t gl_dg_min4[1] = {0LL};
static const int64_t gl_dg_max4[1] = {0LL};

static inline int64_t gl_cpu_rtree6d_node_dist(
    const int32_t* GL_RESTRICT node,
    const int64_t t0, const int64_t t1, const int64_t t2,
    const int64_t t3, const int64_t t5,
    const int64_t max_dist)
{
    int64_t a, b, d, sum;
    a = t0 - (int64_t)node[6];  b = (int64_t)node[0] - t0; d = a > 0 ? a : (b > 0 ? b : 0); sum = d * d; if (sum >= max_dist) return sum;
    a = t1 - (int64_t)node[7];  b = (int64_t)node[1] - t1; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;
    a = t2 - (int64_t)node[8];  b = (int64_t)node[2] - t2; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;
    a = t3 - (int64_t)node[9];  b = (int64_t)node[3] - t3; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;
    a = t5 - (int64_t)node[10]; b = (int64_t)node[4] - t5; d = a > 0 ? a : (b > 0 ? b : 0); sum += d * d; if (sum >= max_dist) return sum;
    a = -(int64_t)node[11];     b = (int64_t)node[5];      d = a > 0 ? a : (b > 0 ? b : 0); return sum + d * d;
}

static inline int64_t gl_cpu_rtree6d_lookup(
    const int32_t group_base,
    const int64_t t0, const int64_t t1, const int64_t t2,
    const int64_t t3, const int64_t t5,
    int32_t* GL_RESTRICT out_ord,
    uint8_t* GL_RESTRICT out_bid)
{
    const int32_t* root = gl_rtree_nodes6d + group_base;
    if (root[13] == 0) {
        *out_ord = root[15];
        *out_bid = (uint8_t)(root[14] & 0xFF);
        return gl_cpu_rtree6d_node_dist(root, t0, t1, t2, t3, t5, INT64_MAX);
    }
    int64_t best_dist = INT64_MAX;
    int32_t best_biome = 0;
    int32_t best_ord = INT32_MAX;
    int32_t stack_child[12];
    int32_t stack_end[12];
    int32_t sp = 0;
    stack_child[0] = root[12];
    stack_end[0] = root[12] + root[13];
    while (sp >= 0) {
        int32_t c = stack_child[sp];
        if (c >= stack_end[sp]) { sp--; continue; }
        stack_child[sp] = c + 1;
        const int32_t* child = gl_rtree_nodes6d + group_base + c * 16;
        int64_t d = gl_cpu_rtree6d_node_dist(child, t0, t1, t2, t3, t5, best_dist);
        if (d >= best_dist) continue;
        int32_t child_count = child[13];
        if (child_count == 0) {
            best_dist = d;
            best_biome = child[14];
            best_ord = child[15];
            if (d == 0) {
                *out_ord = best_ord;
                *out_bid = (uint8_t)(best_biome & 0xFF);
                return 0;
            }
        } else if (sp + 1 < 12) {
            sp++;
            stack_child[sp] = child[12];
            stack_end[sp] = child[12] + child_count;
        }
    }
    *out_ord = best_ord;
    *out_bid = (uint8_t)(best_biome & 0xFF);
    return best_dist;
}

int32_t GL_VANILLA_FN(gl_v_ne_biome_rtree_chunk)(
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t quart_size_y,
    uint8_t* GL_RESTRICT out_biomes,
    const int32_t* GL_RESTRICT gl_perlin_padj_all,
    const double* GL_RESTRICT gl_perlin_origins
) {
    if (out_biomes == NULL || quart_size_y <= 0 || quart_size_y > 256) {
        return -1;
    }
    float tmp_climate6[16 * 256 * 6];
    int32_t rc = gl_v_ne_gl_cpu_biome_climate6_chunk(origin_bx, origin_by, origin_bz, quart_size_y, tmp_climate6, gl_perlin_padj_all, gl_perlin_origins);
    if (rc != 0) {
        return rc;
    }
    for (int32_t col = 0; col < 16; ++col) {
        const size_t col_base = (size_t)col * (size_t)quart_size_y;
        int64_t prev_t0 = 0, prev_t1 = 0, prev_t2 = 0, prev_t3 = 0, prev_t5 = 0;
        int64_t g_dist[1] = {0};
        int32_t g_ord[1] = {0};
        uint8_t g_bid[1] = {0};
        for (int32_t ly = 0; ly < quart_size_y; ++ly) {
            const float* p = tmp_climate6 + (col_base + (size_t)ly) * 6u;
            const int64_t t0 = (int64_t)(p[0] * 10000.0f);
            const int64_t t1 = (int64_t)(p[1] * 10000.0f);
            const int64_t t2 = (int64_t)(p[2] * 10000.0f);
            const int64_t t3 = (int64_t)(p[3] * 10000.0f);
            const int64_t t4 = (int64_t)(p[4] * 10000.0f);
            const int64_t t5 = (int64_t)(p[5] * 10000.0f);
            if (ly == 0 || t0 != prev_t0 || t1 != prev_t1 || t2 != prev_t2 || t3 != prev_t3 || t5 != prev_t5) {
                prev_t0 = t0; prev_t1 = t1; prev_t2 = t2; prev_t3 = t3; prev_t5 = t5;
                for (int32_t g = 0; g < 1; ++g) {
                    g_dist[g] = gl_cpu_rtree6d_lookup(gl_dg_base[g], t0, t1, t2, t3, t5, &g_ord[g], &g_bid[g]);
                }
            }
            (void)t4;
            out_biomes[col_base + (size_t)ly] = g_bid[0];
        }
    }
    return 0;
}
