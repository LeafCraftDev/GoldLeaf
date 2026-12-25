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
#include <string.h>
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
GL_INLINE float gl_fmodf(float x, float y) {
    uint32_t ux = 0u, uy = 0u;
    memcpy(&ux, &x, sizeof(ux));
    memcpy(&uy, &y, sizeof(uy));
    int32_t ex = (int32_t)((ux >> 23) & 0xFFu);
    int32_t ey = (int32_t)((uy >> 23) & 0xFFu);
    uint32_t sx = ux & 0x80000000u;
    uint32_t uxi = ux & 0x7FFFFFFFu;
    uint32_t uyi = uy & 0x7FFFFFFFu;
    if (uyi == 0u || uyi > 0x7F800000u || uxi >= 0x7F800000u) { return (float)NAN; }
    if (uxi <= uyi) {
        if (uxi == uyi) { float r = 0.0f; memcpy(&r, &sx, sizeof(r)); return r; }
        return x;
    }
    uint32_t mx = uxi & 0x007FFFFFu;
    uint32_t my = uyi & 0x007FFFFFu;
    if (ex == 0) { while ((mx & 0x00800000u) == 0u) { mx <<= 1; ex--; } ex++; } else { mx |= 0x00800000u; }
    if (ey == 0) { while ((my & 0x00800000u) == 0u) { my <<= 1; ey--; } ey++; } else { my |= 0x00800000u; }
    for (; ex > ey; ex--) {
        if (mx >= my) { mx -= my; if (mx == 0u) { float r = 0.0f; memcpy(&r, &sx, sizeof(r)); return r; } }
        mx <<= 1;
    }
    if (mx >= my) { mx -= my; if (mx == 0u) { float r = 0.0f; memcpy(&r, &sx, sizeof(r)); return r; } }
    while ((mx & 0x00800000u) == 0u) { mx <<= 1; ex--; }
    uint32_t out_bits;
    if (ex > 0) {
        out_bits = sx | ((uint32_t)ex << 23) | (mx & 0x007FFFFFu);
    } else {
        int32_t shift = 1 - ex;
        out_bits = sx | (shift >= 32 ? 0u : (mx >> (uint32_t)shift));
    }
    float res = 0.0f;
    memcpy(&res, &out_bits, sizeof(res));
    return res;
}
GL_INLINE double gl_fmod(double x, double y) {
    uint64_t ux = 0ULL, uy = 0ULL;
    memcpy(&ux, &x, sizeof(ux));
    memcpy(&uy, &y, sizeof(uy));
    int32_t ex = (int32_t)((ux >> 52) & 0x7FFu);
    int32_t ey = (int32_t)((uy >> 52) & 0x7FFu);
    uint64_t sx = ux & 0x8000000000000000ULL;
    uint64_t uxi = ux & 0x7FFFFFFFFFFFFFFFULL;
    uint64_t uyi = uy & 0x7FFFFFFFFFFFFFFFULL;
    if (uyi == 0ULL || uyi > 0x7FF0000000000000ULL || uxi >= 0x7FF0000000000000ULL) { return (double)NAN; }
    if (uxi <= uyi) {
        if (uxi == uyi) { double r = 0.0; memcpy(&r, &sx, sizeof(r)); return r; }
        return x;
    }
    uint64_t mx = uxi & 0x000FFFFFFFFFFFFFULL;
    uint64_t my = uyi & 0x000FFFFFFFFFFFFFULL;
    if (ex == 0) { while ((mx & 0x0010000000000000ULL) == 0ULL) { mx <<= 1; ex--; } ex++; } else { mx |= 0x0010000000000000ULL; }
    if (ey == 0) { while ((my & 0x0010000000000000ULL) == 0ULL) { my <<= 1; ey--; } ey++; } else { my |= 0x0010000000000000ULL; }
    for (; ex > ey; ex--) {
        if (mx >= my) { mx -= my; if (mx == 0ULL) { double r = 0.0; memcpy(&r, &sx, sizeof(r)); return r; } }
        mx <<= 1;
    }
    if (mx >= my) { mx -= my; if (mx == 0ULL) { double r = 0.0; memcpy(&r, &sx, sizeof(r)); return r; } }
    while ((mx & 0x0010000000000000ULL) == 0ULL) { mx <<= 1; ex--; }
    uint64_t out_bits;
    if (ex > 0) {
        out_bits = sx | ((uint64_t)(uint32_t)ex << 52) | (mx & 0x000FFFFFFFFFFFFFULL);
    } else {
        int32_t shift = 1 - ex;
        out_bits = sx | (shift >= 64 ? 0ULL : (mx >> (uint32_t)shift));
    }
    double res = 0.0;
    memcpy(&res, &out_bits, sizeof(res));
    return res;
}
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
#define GL_HAS_VEC8 1
#include <immintrin.h>

#if defined(__FMA__)
#define GL_FMADD_PS(a, b, c) _mm256_fmadd_ps((a), (b), (c))
#define GL_FMADD_PD(a, b, c) _mm256_fmadd_pd((a), (b), (c))
#define GL_FMADD_PD512(a, b, c) _mm512_fmadd_pd((a), (b), (c))
#else
#define GL_FMADD_PS(a, b, c) _mm256_add_ps(_mm256_mul_ps((a), (b)), (c))
#define GL_FMADD_PD(a, b, c) _mm256_add_pd(_mm256_mul_pd((a), (b)), (c))
#define GL_FMADD_PD512(a, b, c) _mm512_add_pd(_mm512_mul_pd((a), (b)), (c))
#endif

#if defined(__AVX512F__) && defined(__AVX512VL__) && defined(__AVX512DQ__)
typedef __m512d gl_f64x8;

GL_INLINE gl_f64x8 gl_f64x8_zero(void) { return _mm512_setzero_pd(); }
GL_INLINE gl_f64x8 gl_f64x8_set1(double v) { return _mm512_set1_pd(v); }
GL_INLINE gl_f64x8 gl_f64x8_add(gl_f64x8 a, gl_f64x8 b) { return _mm512_add_pd(a, b); }
GL_INLINE gl_f64x8 gl_f64x8_sub(gl_f64x8 a, gl_f64x8 b) { return _mm512_sub_pd(a, b); }
GL_INLINE gl_f64x8 gl_f64x8_mul(gl_f64x8 a, gl_f64x8 b) { return _mm512_mul_pd(a, b); }
GL_INLINE gl_f64x8 gl_f64x8_div(gl_f64x8 a, gl_f64x8 b) { return _mm512_div_pd(a, b); }
GL_INLINE gl_f64x8 gl_f64x8_neg(gl_f64x8 a) { return _mm512_xor_pd(a, _mm512_set1_pd(-0.0)); }
GL_INLINE gl_f64x8 gl_f64x8_abs(gl_f64x8 a) { return _mm512_andnot_pd(_mm512_set1_pd(-0.0), a); }
GL_INLINE gl_f64x8 gl_f64x8_floor(gl_f64x8 a) { return _mm512_roundscale_pd(a, _MM_FROUND_TO_NEG_INF | _MM_FROUND_NO_EXC); }
GL_INLINE gl_f64x8 gl_f64x8_ceil(gl_f64x8 a) { return _mm512_roundscale_pd(a, _MM_FROUND_TO_POS_INF | _MM_FROUND_NO_EXC); }
GL_INLINE gl_f64x8 gl_f64x8_round(gl_f64x8 a) { return _mm512_roundscale_pd(a, _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC); }
GL_INLINE gl_f64x8 gl_f64x8_sqrt(gl_f64x8 a) { return _mm512_sqrt_pd(a); }
GL_INLINE gl_f64x8 gl_f64x8_min(gl_f64x8 a, gl_f64x8 b) { return _mm512_min_pd(a, b); }
GL_INLINE gl_f64x8 gl_f64x8_max(gl_f64x8 a, gl_f64x8 b) { return _mm512_max_pd(a, b); }
GL_INLINE gl_f64x8 gl_f64x8_fmadd(gl_f64x8 a, gl_f64x8 b, gl_f64x8 c) { return GL_FMADD_PD512(a, b, c); }
GL_INLINE gl_f64x8 gl_f64x8_from_i32x8(__m256i v) { return _mm512_cvtepi32_pd(v); }
GL_INLINE gl_f64x8 gl_f64x8_from_f32x8(__m256 v) { return _mm512_cvtps_pd(v); }
GL_INLINE __m256 gl_f64x8_to_f32x8(gl_f64x8 v) { return _mm512_cvtpd_ps(v); }
GL_INLINE __m256i gl_f64x8_to_i32x8(gl_f64x8 v) { return _mm512_cvttpd_epi32(v); }
GL_INLINE __m256i gl_f64x8_cmp_eq(gl_f64x8 a, gl_f64x8 b) { return _mm256_movm_epi32(_mm512_cmp_pd_mask(a, b, _CMP_EQ_OQ)); }
GL_INLINE __m256i gl_f64x8_cmp_ne(gl_f64x8 a, gl_f64x8 b) { return _mm256_movm_epi32(_mm512_cmp_pd_mask(a, b, _CMP_NEQ_UQ)); }
GL_INLINE __m256i gl_f64x8_cmp_lt(gl_f64x8 a, gl_f64x8 b) { return _mm256_movm_epi32(_mm512_cmp_pd_mask(a, b, _CMP_LT_OQ)); }
GL_INLINE __m256i gl_f64x8_cmp_le(gl_f64x8 a, gl_f64x8 b) { return _mm256_movm_epi32(_mm512_cmp_pd_mask(a, b, _CMP_LE_OQ)); }
GL_INLINE __m256i gl_f64x8_cmp_gt(gl_f64x8 a, gl_f64x8 b) { return _mm256_movm_epi32(_mm512_cmp_pd_mask(a, b, _CMP_GT_OQ)); }
GL_INLINE __m256i gl_f64x8_cmp_ge(gl_f64x8 a, gl_f64x8 b) { return _mm256_movm_epi32(_mm512_cmp_pd_mask(a, b, _CMP_GE_OQ)); }
GL_INLINE __m256i gl_f64x8_isnan(gl_f64x8 a) { return _mm256_movm_epi32(_mm512_cmp_pd_mask(a, a, _CMP_UNORD_Q)); }
GL_INLINE __m256i gl_f64x8_isfinite(gl_f64x8 a) { return _mm256_movm_epi32(_mm512_cmp_pd_mask(_mm512_sub_pd(a, a), _mm512_setzero_pd(), _CMP_EQ_OQ)); }
GL_INLINE gl_f64x8 gl_f64x8_blendv(gl_f64x8 a, gl_f64x8 b, __m256i m) { return _mm512_mask_blend_pd(_mm256_movepi32_mask(m), a, b); }
GL_INLINE gl_f64x8 gl_f64x8_gather(const double* base, __m256i idx) { return _mm512_i32gather_pd(idx, base, 8); }
GL_INLINE gl_f64x8 gl_f64x8_pow(gl_f64x8 base, gl_f64x8 exp) {
    _Alignas(64) double ba[8], ea[8], oa[8];
    _mm512_store_pd(ba, base); _mm512_store_pd(ea, exp);
    for (int i = 0; i < 8; ++i) { oa[i] = pow(ba[i], ea[i]); }
    return _mm512_load_pd(oa);
}
#else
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
#endif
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
#elif (defined(__aarch64__) || defined(_M_ARM64)) && (defined(__ARM_NEON) || defined(_M_ARM64)) && !defined(GL_FORCE_SCALAR)
#define GL_HAS_VEC8 1
#include <arm_neon.h>

typedef struct { int32x4_t lo; int32x4_t hi; } gl_neon_i32x8;
typedef struct { float32x4_t lo; float32x4_t hi; } gl_neon_f32x8;
typedef struct { float64x2_t v0; float64x2_t v1; float64x2_t v2; float64x2_t v3; } gl_f64x8;
#define __m256i gl_neon_i32x8
#define __m256 gl_neon_f32x8
#define _MM_FROUND_TO_NEAREST_INT 0
#define _MM_FROUND_NO_EXC 0
#define _CMP_EQ_OQ 0
#define _CMP_NEQ_UQ 1
#define _CMP_LT_OQ 2
#define _CMP_LE_OQ 3
#define _CMP_GT_OQ 4
#define _CMP_GE_OQ 5
#define _CMP_UNORD_Q 6

GL_INLINE __m256i _mm256_setzero_si256(void) { int32x4_t z = vdupq_n_s32(0); __m256i r = { z, z }; return r; }
GL_INLINE __m256i _mm256_set1_epi32(int32_t v) { int32x4_t s = vdupq_n_s32(v); __m256i r = { s, s }; return r; }
GL_INLINE __m256i _mm256_setr_epi32(int32_t a0, int32_t a1, int32_t a2, int32_t a3, int32_t a4, int32_t a5, int32_t a6, int32_t a7) {
    int32_t t0[4] = { a0, a1, a2, a3 }; int32_t t1[4] = { a4, a5, a6, a7 };
    __m256i r = { vld1q_s32(t0), vld1q_s32(t1) }; return r;
}
GL_INLINE __m256i _mm256_loadu_si256(const __m256i* p) { const int32_t* q = (const int32_t*)p; __m256i r = { vld1q_s32(q), vld1q_s32(q + 4) }; return r; }
GL_INLINE __m256i _mm256_add_epi32(__m256i a, __m256i b) { __m256i r = { vaddq_s32(a.lo, b.lo), vaddq_s32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_sub_epi32(__m256i a, __m256i b) { __m256i r = { vsubq_s32(a.lo, b.lo), vsubq_s32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_mullo_epi32(__m256i a, __m256i b) { __m256i r = { vmulq_s32(a.lo, b.lo), vmulq_s32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_abs_epi32(__m256i a) { __m256i r = { vabsq_s32(a.lo), vabsq_s32(a.hi) }; return r; }
GL_INLINE __m256i _mm256_min_epi32(__m256i a, __m256i b) { __m256i r = { vminq_s32(a.lo, b.lo), vminq_s32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_max_epi32(__m256i a, __m256i b) { __m256i r = { vmaxq_s32(a.lo, b.lo), vmaxq_s32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_and_si256(__m256i a, __m256i b) { __m256i r = { vandq_s32(a.lo, b.lo), vandq_s32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_or_si256(__m256i a, __m256i b) { __m256i r = { vorrq_s32(a.lo, b.lo), vorrq_s32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_xor_si256(__m256i a, __m256i b) { __m256i r = { veorq_s32(a.lo, b.lo), veorq_s32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_cmpeq_epi32(__m256i a, __m256i b) { __m256i r = { vreinterpretq_s32_u32(vceqq_s32(a.lo, b.lo)), vreinterpretq_s32_u32(vceqq_s32(a.hi, b.hi)) }; return r; }
GL_INLINE __m256i _mm256_cmpgt_epi32(__m256i a, __m256i b) { __m256i r = { vreinterpretq_s32_u32(vcgtq_s32(a.lo, b.lo)), vreinterpretq_s32_u32(vcgtq_s32(a.hi, b.hi)) }; return r; }
GL_INLINE __m256i _mm256_blendv_epi8(__m256i a, __m256i b, __m256i m) {
    uint32x4_t mlo = vreinterpretq_u32_s32(vshrq_n_s32(m.lo, 31));
    uint32x4_t mhi = vreinterpretq_u32_s32(vshrq_n_s32(m.hi, 31));
    __m256i r = { vbslq_s32(mlo, b.lo, a.lo), vbslq_s32(mhi, b.hi, a.hi) }; return r;
}
GL_INLINE __m256i _mm256_i32gather_epi32(const int32_t* base, __m256i idx, int scale) {
    (void)scale; int32_t ia[8]; vst1q_s32(ia, idx.lo); vst1q_s32(ia + 4, idx.hi);
    int32_t o0[4] = { base[ia[0]], base[ia[1]], base[ia[2]], base[ia[3]] };
    int32_t o1[4] = { base[ia[4]], base[ia[5]], base[ia[6]], base[ia[7]] };
    __m256i r = { vld1q_s32(o0), vld1q_s32(o1) }; return r;
}
GL_INLINE __m256 _mm256_setzero_ps(void) { float32x4_t z = vdupq_n_f32(0.0f); __m256 r = { z, z }; return r; }
GL_INLINE __m256 _mm256_set1_ps(float v) { float32x4_t s = vdupq_n_f32(v); __m256 r = { s, s }; return r; }
GL_INLINE __m256 _mm256_load_ps(const float* p) { __m256 r = { vld1q_f32(p), vld1q_f32(p + 4) }; return r; }
GL_INLINE void _mm256_store_ps(float* p, __m256 v) { vst1q_f32(p, v.lo); vst1q_f32(p + 4, v.hi); }
GL_INLINE void _mm256_storeu_ps(float* p, __m256 v) { vst1q_f32(p, v.lo); vst1q_f32(p + 4, v.hi); }
GL_INLINE __m256 _mm256_add_ps(__m256 a, __m256 b) { __m256 r = { vaddq_f32(a.lo, b.lo), vaddq_f32(a.hi, b.hi) }; return r; }
GL_INLINE __m256 _mm256_sub_ps(__m256 a, __m256 b) { __m256 r = { vsubq_f32(a.lo, b.lo), vsubq_f32(a.hi, b.hi) }; return r; }
GL_INLINE __m256 _mm256_mul_ps(__m256 a, __m256 b) { __m256 r = { vmulq_f32(a.lo, b.lo), vmulq_f32(a.hi, b.hi) }; return r; }
GL_INLINE __m256 _mm256_div_ps(__m256 a, __m256 b) { __m256 r = { vdivq_f32(a.lo, b.lo), vdivq_f32(a.hi, b.hi) }; return r; }
#define GL_FMADD_PS(a, b, c) _mm256_add_ps(_mm256_mul_ps((a), (b)), (c))
GL_INLINE __m256 _mm256_floor_ps(__m256 a) { __m256 r = { vrndmq_f32(a.lo), vrndmq_f32(a.hi) }; return r; }
GL_INLINE __m256 _mm256_ceil_ps(__m256 a) { __m256 r = { vrndpq_f32(a.lo), vrndpq_f32(a.hi) }; return r; }
GL_INLINE __m256 _mm256_round_ps(__m256 a, int mode) { (void)mode; __m256 r = { vrndnq_f32(a.lo), vrndnq_f32(a.hi) }; return r; }
GL_INLINE __m256 _mm256_sqrt_ps(__m256 a) { __m256 r = { vsqrtq_f32(a.lo), vsqrtq_f32(a.hi) }; return r; }
GL_INLINE __m256 _mm256_min_ps(__m256 a, __m256 b) { __m256 r = { vminq_f32(a.lo, b.lo), vminq_f32(a.hi, b.hi) }; return r; }
GL_INLINE __m256 _mm256_max_ps(__m256 a, __m256 b) { __m256 r = { vmaxq_f32(a.lo, b.lo), vmaxq_f32(a.hi, b.hi) }; return r; }
GL_INLINE __m256i _mm256_castps_si256(__m256 a) { __m256i r = { vreinterpretq_s32_f32(a.lo), vreinterpretq_s32_f32(a.hi) }; return r; }
GL_INLINE __m256 _mm256_castsi256_ps(__m256i a) { __m256 r = { vreinterpretq_f32_s32(a.lo), vreinterpretq_f32_s32(a.hi) }; return r; }
GL_INLINE __m256 _mm256_cvtepi32_ps(__m256i a) { __m256 r = { vcvtq_f32_s32(a.lo), vcvtq_f32_s32(a.hi) }; return r; }
GL_INLINE __m256i _mm256_cvttps_epi32(__m256 a) { __m256i r = { vcvtq_s32_f32(a.lo), vcvtq_s32_f32(a.hi) }; return r; }
GL_INLINE __m256 _mm256_blendv_ps(__m256 a, __m256 b, __m256 m) {
    uint32x4_t mlo = vreinterpretq_u32_s32(vshrq_n_s32(vreinterpretq_s32_f32(m.lo), 31));
    uint32x4_t mhi = vreinterpretq_u32_s32(vshrq_n_s32(vreinterpretq_s32_f32(m.hi), 31));
    __m256 r = { vbslq_f32(mlo, b.lo, a.lo), vbslq_f32(mhi, b.hi, a.hi) }; return r;
}
GL_INLINE __m256 _mm256_cmp_ps(__m256 a, __m256 b, int pred) {
    uint32x4_t mlo, mhi;
    if (pred == _CMP_EQ_OQ) { mlo = vceqq_f32(a.lo, b.lo); mhi = vceqq_f32(a.hi, b.hi); }
    else if (pred == _CMP_NEQ_UQ) { mlo = vmvnq_u32(vceqq_f32(a.lo, b.lo)); mhi = vmvnq_u32(vceqq_f32(a.hi, b.hi)); }
    else if (pred == _CMP_LT_OQ) { mlo = vcltq_f32(a.lo, b.lo); mhi = vcltq_f32(a.hi, b.hi); }
    else if (pred == _CMP_LE_OQ) { mlo = vcleq_f32(a.lo, b.lo); mhi = vcleq_f32(a.hi, b.hi); }
    else if (pred == _CMP_GT_OQ) { mlo = vcgtq_f32(a.lo, b.lo); mhi = vcgtq_f32(a.hi, b.hi); }
    else if (pred == _CMP_GE_OQ) { mlo = vcgeq_f32(a.lo, b.lo); mhi = vcgeq_f32(a.hi, b.hi); }
    else { mlo = vmvnq_u32(vandq_u32(vceqq_f32(a.lo, a.lo), vceqq_f32(b.lo, b.lo))); mhi = vmvnq_u32(vandq_u32(vceqq_f32(a.hi, a.hi), vceqq_f32(b.hi, b.hi))); }
    __m256 r = { vreinterpretq_f32_u32(mlo), vreinterpretq_f32_u32(mhi) }; return r;
}
GL_INLINE int _mm256_movemask_ps(__m256 v) {
    static const uint32_t w_arr[4] = { 1u, 2u, 4u, 8u };
    const uint32x4_t w = vld1q_u32(w_arr);
    const uint32x4_t mlo = vandq_u32(vreinterpretq_u32_s32(vshrq_n_s32(vreinterpretq_s32_f32(v.lo), 31)), w);
    const uint32x4_t mhi = vandq_u32(vreinterpretq_u32_s32(vshrq_n_s32(vreinterpretq_s32_f32(v.hi), 31)), w);
    return (int)(vaddvq_u32(mlo) | (vaddvq_u32(mhi) << 4));
}
GL_INLINE __m256 _mm256_i32gather_ps(const float* base, __m256i idx, int scale) {
    (void)scale; int32_t ia[8]; vst1q_s32(ia, idx.lo); vst1q_s32(ia + 4, idx.hi);
    float o0[4] = { base[ia[0]], base[ia[1]], base[ia[2]], base[ia[3]] };
    float o1[4] = { base[ia[4]], base[ia[5]], base[ia[6]], base[ia[7]] };
    __m256 r = { vld1q_f32(o0), vld1q_f32(o1) }; return r;
}
GL_INLINE gl_f64x8 gl_f64x8_zero(void) { float64x2_t z = vdupq_n_f64(0.0); gl_f64x8 r = { z, z, z, z }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_set1(double v) { float64x2_t s = vdupq_n_f64(v); gl_f64x8 r = { s, s, s, s }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_add(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { vaddq_f64(a.v0, b.v0), vaddq_f64(a.v1, b.v1), vaddq_f64(a.v2, b.v2), vaddq_f64(a.v3, b.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_sub(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { vsubq_f64(a.v0, b.v0), vsubq_f64(a.v1, b.v1), vsubq_f64(a.v2, b.v2), vsubq_f64(a.v3, b.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_mul(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { vmulq_f64(a.v0, b.v0), vmulq_f64(a.v1, b.v1), vmulq_f64(a.v2, b.v2), vmulq_f64(a.v3, b.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_div(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { vdivq_f64(a.v0, b.v0), vdivq_f64(a.v1, b.v1), vdivq_f64(a.v2, b.v2), vdivq_f64(a.v3, b.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_neg(gl_f64x8 a) { gl_f64x8 r = { vnegq_f64(a.v0), vnegq_f64(a.v1), vnegq_f64(a.v2), vnegq_f64(a.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_abs(gl_f64x8 a) { gl_f64x8 r = { vabsq_f64(a.v0), vabsq_f64(a.v1), vabsq_f64(a.v2), vabsq_f64(a.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_floor(gl_f64x8 a) { gl_f64x8 r = { vrndmq_f64(a.v0), vrndmq_f64(a.v1), vrndmq_f64(a.v2), vrndmq_f64(a.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_ceil(gl_f64x8 a) { gl_f64x8 r = { vrndpq_f64(a.v0), vrndpq_f64(a.v1), vrndpq_f64(a.v2), vrndpq_f64(a.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_round(gl_f64x8 a) { gl_f64x8 r = { vrndnq_f64(a.v0), vrndnq_f64(a.v1), vrndnq_f64(a.v2), vrndnq_f64(a.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_sqrt(gl_f64x8 a) { gl_f64x8 r = { vsqrtq_f64(a.v0), vsqrtq_f64(a.v1), vsqrtq_f64(a.v2), vsqrtq_f64(a.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_min(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { vminq_f64(a.v0, b.v0), vminq_f64(a.v1, b.v1), vminq_f64(a.v2, b.v2), vminq_f64(a.v3, b.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_max(gl_f64x8 a, gl_f64x8 b) { gl_f64x8 r = { vmaxq_f64(a.v0, b.v0), vmaxq_f64(a.v1, b.v1), vmaxq_f64(a.v2, b.v2), vmaxq_f64(a.v3, b.v3) }; return r; }
GL_INLINE gl_f64x8 gl_f64x8_fmadd(gl_f64x8 a, gl_f64x8 b, gl_f64x8 c) { return gl_f64x8_add(gl_f64x8_mul(a, b), c); }
GL_INLINE gl_f64x8 gl_f64x8_from_i32x8(__m256i v) {
    gl_f64x8 r = { vcvtq_f64_s64(vmovl_s32(vget_low_s32(v.lo))), vcvtq_f64_s64(vmovl_s32(vget_high_s32(v.lo))),
                   vcvtq_f64_s64(vmovl_s32(vget_low_s32(v.hi))), vcvtq_f64_s64(vmovl_s32(vget_high_s32(v.hi))) }; return r;
}
GL_INLINE gl_f64x8 gl_f64x8_from_f32x8(__m256 v) {
    gl_f64x8 r = { vcvt_f64_f32(vget_low_f32(v.lo)), vcvt_f64_f32(vget_high_f32(v.lo)),
                   vcvt_f64_f32(vget_low_f32(v.hi)), vcvt_f64_f32(vget_high_f32(v.hi)) }; return r;
}
GL_INLINE __m256 gl_f64x8_to_f32x8(gl_f64x8 v) {
    __m256 r = { vcombine_f32(vcvt_f32_f64(v.v0), vcvt_f32_f64(v.v1)), vcombine_f32(vcvt_f32_f64(v.v2), vcvt_f32_f64(v.v3)) }; return r;
}
GL_INLINE __m256i gl_f64x8_to_i32x8(gl_f64x8 v) {
    __m256i r = { vcombine_s32(vqmovn_s64(vcvtq_s64_f64(v.v0)), vqmovn_s64(vcvtq_s64_f64(v.v1))),
                  vcombine_s32(vqmovn_s64(vcvtq_s64_f64(v.v2)), vqmovn_s64(vcvtq_s64_f64(v.v3))) }; return r;
}
GL_INLINE __m256i gl_pd_masks_to_i32x8(uint64x2_t m0, uint64x2_t m1, uint64x2_t m2, uint64x2_t m3) {
    __m256i r = { vcombine_s32(vreinterpret_s32_u32(vmovn_u64(m0)), vreinterpret_s32_u32(vmovn_u64(m1))),
                  vcombine_s32(vreinterpret_s32_u32(vmovn_u64(m2)), vreinterpret_s32_u32(vmovn_u64(m3))) }; return r;
}
GL_INLINE __m256i gl_f64x8_cmp_eq(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(vceqq_f64(a.v0, b.v0), vceqq_f64(a.v1, b.v1), vceqq_f64(a.v2, b.v2), vceqq_f64(a.v3, b.v3)); }
GL_INLINE __m256i gl_f64x8_cmp_ne(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(vreinterpretq_u64_u32(vmvnq_u32(vreinterpretq_u32_u64(vceqq_f64(a.v0, b.v0)))), vreinterpretq_u64_u32(vmvnq_u32(vreinterpretq_u32_u64(vceqq_f64(a.v1, b.v1)))), vreinterpretq_u64_u32(vmvnq_u32(vreinterpretq_u32_u64(vceqq_f64(a.v2, b.v2)))), vreinterpretq_u64_u32(vmvnq_u32(vreinterpretq_u32_u64(vceqq_f64(a.v3, b.v3))))); }
GL_INLINE __m256i gl_f64x8_cmp_lt(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(vcltq_f64(a.v0, b.v0), vcltq_f64(a.v1, b.v1), vcltq_f64(a.v2, b.v2), vcltq_f64(a.v3, b.v3)); }
GL_INLINE __m256i gl_f64x8_cmp_le(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(vcleq_f64(a.v0, b.v0), vcleq_f64(a.v1, b.v1), vcleq_f64(a.v2, b.v2), vcleq_f64(a.v3, b.v3)); }
GL_INLINE __m256i gl_f64x8_cmp_gt(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(vcgtq_f64(a.v0, b.v0), vcgtq_f64(a.v1, b.v1), vcgtq_f64(a.v2, b.v2), vcgtq_f64(a.v3, b.v3)); }
GL_INLINE __m256i gl_f64x8_cmp_ge(gl_f64x8 a, gl_f64x8 b) { return gl_pd_masks_to_i32x8(vcgeq_f64(a.v0, b.v0), vcgeq_f64(a.v1, b.v1), vcgeq_f64(a.v2, b.v2), vcgeq_f64(a.v3, b.v3)); }
GL_INLINE __m256i gl_f64x8_isnan(gl_f64x8 a) { return gl_f64x8_cmp_ne(a, a); }
GL_INLINE __m256i gl_f64x8_isfinite(gl_f64x8 a) { gl_f64x8 z = gl_f64x8_zero(); return gl_f64x8_cmp_eq(gl_f64x8_sub(a, a), z); }
GL_INLINE gl_f64x8 gl_f64x8_blendv(gl_f64x8 a, gl_f64x8 b, __m256i m) {
    int32x4_t slo = vshrq_n_s32(m.lo, 31); int32x4_t shi = vshrq_n_s32(m.hi, 31);
    uint64x2_t m0 = vreinterpretq_u64_s64(vmovl_s32(vget_low_s32(slo)));
    uint64x2_t m1 = vreinterpretq_u64_s64(vmovl_s32(vget_high_s32(slo)));
    uint64x2_t m2 = vreinterpretq_u64_s64(vmovl_s32(vget_low_s32(shi)));
    uint64x2_t m3 = vreinterpretq_u64_s64(vmovl_s32(vget_high_s32(shi)));
    gl_f64x8 r = { vbslq_f64(m0, b.v0, a.v0), vbslq_f64(m1, b.v1, a.v1), vbslq_f64(m2, b.v2, a.v2), vbslq_f64(m3, b.v3, a.v3) }; return r;
}
GL_INLINE gl_f64x8 gl_f64x8_gather(const double* base, __m256i idx) {
    int32_t ia[8]; vst1q_s32(ia, idx.lo); vst1q_s32(ia + 4, idx.hi);
    double d0[2] = { base[ia[0]], base[ia[1]] }; double d1[2] = { base[ia[2]], base[ia[3]] };
    double d2[2] = { base[ia[4]], base[ia[5]] }; double d3[2] = { base[ia[6]], base[ia[7]] };
    gl_f64x8 r = { vld1q_f64(d0), vld1q_f64(d1), vld1q_f64(d2), vld1q_f64(d3) }; return r;
}
GL_INLINE gl_f64x8 gl_f64x8_pow(gl_f64x8 base, gl_f64x8 exp) {
    double ba[8], ea[8], oa[8];
    vst1q_f64(ba, base.v0); vst1q_f64(ba + 2, base.v1); vst1q_f64(ba + 4, base.v2); vst1q_f64(ba + 6, base.v3);
    vst1q_f64(ea, exp.v0); vst1q_f64(ea + 2, exp.v1); vst1q_f64(ea + 4, exp.v2); vst1q_f64(ea + 6, exp.v3);
    for (int i = 0; i < 8; ++i) { oa[i] = pow(ba[i], ea[i]); }
    gl_f64x8 r = { vld1q_f64(oa), vld1q_f64(oa + 2), vld1q_f64(oa + 4), vld1q_f64(oa + 6) }; return r;
}
GL_INLINE __m256 gl_f32x8_neg(__m256 a) { __m256 r = { vnegq_f32(a.lo), vnegq_f32(a.hi) }; return r; }
GL_INLINE __m256 gl_f32x8_abs(__m256 a) { __m256 r = { vabsq_f32(a.lo), vabsq_f32(a.hi) }; return r; }
GL_INLINE __m256 gl_f32x8_pow(__m256 base, __m256 exp) {
    float ba[8], ea[8], oa[8];
    vst1q_f32(ba, base.lo); vst1q_f32(ba + 4, base.hi);
    vst1q_f32(ea, exp.lo); vst1q_f32(ea + 4, exp.hi);
    for (int i = 0; i < 8; ++i) { oa[i] = powf(ba[i], ea[i]); }
    __m256 r = { vld1q_f32(oa), vld1q_f32(oa + 4) }; return r;
}
GL_INLINE __m256i gl_i32x8_neg(__m256i a) { __m256i r = { vnegq_s32(a.lo), vnegq_s32(a.hi) }; return r; }
GL_INLINE __m256i gl_i32x8_shl(__m256i a, __m256i b) {
    int32x4_t m = vdupq_n_s32(31);
    __m256i r = { vshlq_s32(a.lo, vandq_s32(b.lo, m)), vshlq_s32(a.hi, vandq_s32(b.hi, m)) }; return r;
}
GL_INLINE __m256i gl_i32x8_shr(__m256i a, __m256i b) {
    int32x4_t m = vdupq_n_s32(31);
    __m256i r = { vshlq_s32(a.lo, vnegq_s32(vandq_s32(b.lo, m))), vshlq_s32(a.hi, vnegq_s32(vandq_s32(b.hi, m))) }; return r;
}
GL_INLINE __m256i gl_i32x8_ushr(__m256i a, __m256i b) {
    int32x4_t m = vdupq_n_s32(31);
    __m256i r = { vreinterpretq_s32_u32(vshlq_u32(vreinterpretq_u32_s32(a.lo), vnegq_s32(vandq_s32(b.lo, m)))),
                  vreinterpretq_s32_u32(vshlq_u32(vreinterpretq_u32_s32(a.hi), vnegq_s32(vandq_s32(b.hi, m)))) }; return r;
}
GL_INLINE __m256i gl_i32x8_cmp_ne(__m256i a, __m256i b) { __m256i r = { vreinterpretq_s32_u32(vmvnq_u32(vceqq_s32(a.lo, b.lo))), vreinterpretq_s32_u32(vmvnq_u32(vceqq_s32(a.hi, b.hi))) }; return r; }
GL_INLINE __m256i gl_i32x8_cmp_ge(__m256i a, __m256i b) { __m256i r = { vreinterpretq_s32_u32(vcgeq_s32(a.lo, b.lo)), vreinterpretq_s32_u32(vcgeq_s32(a.hi, b.hi)) }; return r; }
GL_INLINE __m256i gl_i32x8_cmp_le(__m256i a, __m256i b) { __m256i r = { vreinterpretq_s32_u32(vcleq_s32(a.lo, b.lo)), vreinterpretq_s32_u32(vcleq_s32(a.hi, b.hi)) }; return r; }
#endif

GL_NOINLINE GL_PURE float gl_perlin_3d_smeared(int32_t permOff, double x, double y, double z, double origY, double fudgeYScale, double invFudgeYScale, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float gl_end_island_density(int32_t permOff, int32_t bx, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);

GL_NOINLINE GL_PURE float gl_perlin_3d_smeared(int32_t permOff, double x, double y, double z, double origY, double fudgeYScale, double invFudgeYScale, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)permOff;
    (void)x;
    (void)y;
    (void)z;
    (void)origY;
    (void)fudgeYScale;
    (void)invFudgeYScale;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double fxD = 0.0;
    double fyD = 0.0;
    double fzD = 0.0;
    int32_t fx = 0;
    int32_t fy = 0;
    int32_t fz = 0;
    float rx = 0.0f;
    double ryD = 0.0;
    float ryAlpha = 0.0f;
    float rz = 0.0f;
    double fudgeLimit = 0.0;
    double fudge = 0.0;
    float ry = 0.0f;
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
    ryD = 0.0;
    ryAlpha = 0.00000000f;
    rz = 0.00000000f;
    fudgeLimit = 0.0;
    fudge = 0.0;
    ry = 0.00000000f;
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
    ryD = (y - fyD);
    ryAlpha = ((float)(ryD));
    rz = ((float)((z - fzD)));
    fudgeLimit = ((((origY >= 0.0) && (origY < ryD))) ? (origY) : (ryD));
    fudge = (floor(((fudgeLimit * invFudgeYScale) + 1.0000000116860974E-7)) * fudgeYScale);
    ry = ((float)((ryD - fudge)));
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
    v = (((ryAlpha * ryAlpha) * ryAlpha) * ((ryAlpha * ((ryAlpha * 6.00000000f) - 15.0000000f)) + 10.0000000f));
    w = (((rz * rz) * rz) * ((rz * ((rz * 6.00000000f) - 15.0000000f)) + 10.0000000f));
    x00 = (d000 + (u * (d100 - d000)));
    x10 = (d010 + (u * (d110 - d010)));
    x01 = (d001 + (u * (d101 - d001)));
    x11 = (d011 + (u * (d111 - d011)));
    y0 = (x00 + (v * (x10 - x00)));
    y1 = (x01 + (v * (x11 - x01)));
    return (y0 + (w * (y1 - y0)));
}

GL_NOINLINE GL_PURE float gl_end_island_density(int32_t permOff, int32_t bx, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)permOff;
    (void)bx;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    int32_t sectionX = 0;
    int32_t sectionZ = 0;
    int32_t chunkX = 0;
    int32_t chunkZ = 0;
    int32_t subSectionX = 0;
    int32_t subSectionZ = 0;
    float doffs = 0.0f;
    int32_t xo = 0;
    int32_t zo = 0;
    int64_t tx = 0LL;
    int64_t tz = 0LL;
    int64_t distSq = 0LL;
    double xin = 0.0;
    double yin = 0.0;
    double s = 0.0;
    double iD = 0.0;
    double jD = 0.0;
    int32_t ii = 0;
    int32_t jj = 0;
    double t = 0.0;
    float x0 = 0.0f;
    float y0 = 0.0f;
    int32_t i1 = 0;
    int32_t j1 = 0;
    float x1 = 0.0f;
    float y1 = 0.0f;
    float x2 = 0.0f;
    float y2 = 0.0f;
    int32_t pj0 = 0;
    int32_t pj1 = 0;
    int32_t pj2 = 0;
    int32_t gi0 = 0;
    int32_t gi1 = 0;
    int32_t gi2 = 0;
    float t0 = 0.0f;
    float t0s = 0.0f;
    float n0 = 0.0f;
    float t1 = 0.0f;
    float t1s = 0.0f;
    float n1 = 0.0f;
    float t2 = 0.0f;
    float t2s = 0.0f;
    float n2 = 0.0f;
    float nVal = 0.0f;
    float islandSize = 0.0f;
    float xd = 0.0f;
    float zd = 0.0f;
    float newDoffs = 0.0f;
    sectionX = 0;
    sectionZ = 0;
    chunkX = 0;
    chunkZ = 0;
    subSectionX = 0;
    subSectionZ = 0;
    doffs = 0.00000000f;
    xo = 0;
    zo = 0;
    tx = 0LL;
    tz = 0LL;
    distSq = 0LL;
    xin = 0.0;
    yin = 0.0;
    s = 0.0;
    iD = 0.0;
    jD = 0.0;
    ii = 0;
    jj = 0;
    t = 0.0;
    x0 = 0.00000000f;
    y0 = 0.00000000f;
    i1 = 0;
    j1 = 0;
    x1 = 0.00000000f;
    y1 = 0.00000000f;
    x2 = 0.00000000f;
    y2 = 0.00000000f;
    pj0 = 0;
    pj1 = 0;
    pj2 = 0;
    gi0 = 0;
    gi1 = 0;
    gi2 = 0;
    t0 = 0.00000000f;
    t0s = 0.00000000f;
    n0 = 0.00000000f;
    t1 = 0.00000000f;
    t1s = 0.00000000f;
    n1 = 0.00000000f;
    t2 = 0.00000000f;
    t2s = 0.00000000f;
    n2 = 0.00000000f;
    nVal = 0.00000000f;
    islandSize = 0.00000000f;
    xd = 0.00000000f;
    zd = 0.00000000f;
    newDoffs = 0.00000000f;
    sectionX = (bx / 8);
    sectionZ = (bz / 8);
    chunkX = (sectionX / 2);
    chunkZ = (sectionZ / 2);
    subSectionX = (sectionX % 2);
    subSectionZ = (sectionZ % 2);
    doffs = -100.000000f;
    xo = (-12);
    while ((xo <= 12)) {
        zo = (-12);
        tx = gl_i64_add(((int64_t)(chunkX)), ((int64_t)(xo)));
        while ((zo <= 12)) {
            tz = gl_i64_add(((int64_t)(chunkZ)), ((int64_t)(zo)));
            distSq = gl_i64_add(gl_i64_mul(tx, tx), gl_i64_mul(tz, tz));
            if ((distSq > 4096LL)) {
                xin = ((double)(tx));
                yin = ((double)(tz));
                s = ((xin + yin) * 0.3660254037844386);
                iD = floor((xin + s));
                jD = floor((yin + s));
                ii = (((int32_t)(iD)) & 255);
                jj = (((int32_t)(jD)) & 255);
                t = ((iD + jD) * 0.21132486540518713);
                x0 = ((float)(((xin - iD) + t)));
                y0 = ((float)(((yin - jD) + t)));
                i1 = (((x0 > y0)) ? (1) : (0));
                j1 = gl_i32_sub(1, i1);
                x1 = ((x0 - ((float)(i1))) + 0.211324871f);
                y1 = ((y0 - ((float)(j1))) + 0.211324871f);
                x2 = ((x0 - 1.00000000f) + 0.422649741f);
                y2 = ((y0 - 1.00000000f) + 0.422649741f);
                pj0 = (gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (jj & 255)))] & 255);
                pj1 = (gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(jj, j1) & 255)))] & 255);
                pj2 = (gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(jj, 1) & 255)))] & 255);
                gi0 = ((gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(ii, pj0) & 255)))] & 255) % 12);
                gi1 = ((gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(gl_i32_add(ii, i1), pj1) & 255)))] & 255) % 12);
                gi2 = ((gl_perlin_padj_all[(size_t)(gl_i32_add(permOff, (gl_i32_add(gl_i32_add(ii, 1), pj2) & 255)))] & 255) % 12);
                t0 = ((0.500000000f - (x0 * x0)) - (y0 * y0));
                t0s = (t0 * t0);
                n0 = (((t0 < 0.00000000f)) ? (0.00000000f) : (((t0s * t0s) * (((((gi0 < 8)) ? (((((gi0 & 1) == 0)) ? (1.00000000f) : (-1.00000000f))) : (0.00000000f)) * x0) + ((((gi0 < 4)) ? (((((gi0 & 2) == 0)) ? (1.00000000f) : (-1.00000000f))) : ((((gi0 >= 8)) ? (((((gi0 & 1) == 0)) ? (1.00000000f) : (-1.00000000f))) : (0.00000000f)))) * y0)))));
                t1 = ((0.500000000f - (x1 * x1)) - (y1 * y1));
                t1s = (t1 * t1);
                n1 = (((t1 < 0.00000000f)) ? (0.00000000f) : (((t1s * t1s) * (((((gi1 < 8)) ? (((((gi1 & 1) == 0)) ? (1.00000000f) : (-1.00000000f))) : (0.00000000f)) * x1) + ((((gi1 < 4)) ? (((((gi1 & 2) == 0)) ? (1.00000000f) : (-1.00000000f))) : ((((gi1 >= 8)) ? (((((gi1 & 1) == 0)) ? (1.00000000f) : (-1.00000000f))) : (0.00000000f)))) * y1)))));
                t2 = ((0.500000000f - (x2 * x2)) - (y2 * y2));
                t2s = (t2 * t2);
                n2 = (((t2 < 0.00000000f)) ? (0.00000000f) : (((t2s * t2s) * (((((gi2 < 8)) ? (((((gi2 & 1) == 0)) ? (1.00000000f) : (-1.00000000f))) : (0.00000000f)) * x2) + ((((gi2 < 4)) ? (((((gi2 & 2) == 0)) ? (1.00000000f) : (-1.00000000f))) : ((((gi2 >= 8)) ? (((((gi2 & 1) == 0)) ? (1.00000000f) : (-1.00000000f))) : (0.00000000f)))) * y2)))));
                nVal = (70.0000000f * ((n0 + n1) + n2));
                if ((nVal < -0.899999976f)) {
                    islandSize = (gl_fmodf(((fabsf(((float)(tx))) * 3439.00000f) + (fabsf(((float)(tz))) * 147.000000f)), 13.0000000f) + 9.00000000f);
                    xd = ((float)(gl_i32_sub(subSectionX, gl_i32_mul(xo, 2))));
                    zd = ((float)(gl_i32_sub(subSectionZ, gl_i32_mul(zo, 2))));
                    newDoffs = fminf(fmaxf((100.000000f - (sqrtf(((xd * xd) + (zd * zd))) * islandSize)), -100.000000f), 80.0000000f);
                    doffs = fmaxf(doffs, newDoffs);
                }
            }
            zo = gl_i32_add(zo, 1);
        }
        xo = gl_i32_add(xo, 1);
    }
    return ((doffs - 8.00000000f) / 128.000000f);
}

#if !defined(GL_HAS_VEC8)
GL_INLINE GL_PURE float evalDensity(int32_t bx, int32_t by, int32_t bz, float gl_ch_0, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_ch_0;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    float sqz_0 = 0.0f;
    float n_1 = 0.0f;
    float n_2 = 0.0f;
    sqz_0 = 0.00000000f;
    n_1 = 0.00000000f;
    n_2 = 0.00000000f;
    sqz_0 = fminf(fmaxf(gl_ch_0, -1.00000000f), 1.00000000f);
    n_1 = ((sqz_0 * 0.500000000f) - (((sqz_0 * sqz_0) * sqz_0) / 24.0000000f));
    n_2 = (n_1 + 0.00000000f);
    return n_2;
}

#endif

#if defined(GL_HAS_VEC8)
GL_NOINLINE __m256 gl_perlin_3d_smeared_v8(__m256i permOff, gl_f64x8 x, gl_f64x8 y, gl_f64x8 z, gl_f64x8 origY, gl_f64x8 fudgeYScale, gl_f64x8 invFudgeYScale, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_INLINE __m256 evalDensity_v8(__m256i bx, __m256i by, __m256i bz, __m256 gl_ch_0, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);

GL_NOINLINE __m256 gl_perlin_3d_smeared_v8(__m256i permOff, gl_f64x8 x, gl_f64x8 y, gl_f64x8 z, gl_f64x8 origY, gl_f64x8 fudgeYScale, gl_f64x8 invFudgeYScale, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)permOff;
    (void)x;
    (void)y;
    (void)z;
    (void)origY;
    (void)fudgeYScale;
    (void)invFudgeYScale;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 fxD = gl_f64x8_zero();
    gl_f64x8 fyD = gl_f64x8_zero();
    gl_f64x8 fzD = gl_f64x8_zero();
    __m256i fx = _mm256_setzero_si256();
    __m256i fy = _mm256_setzero_si256();
    __m256i fz = _mm256_setzero_si256();
    __m256 rx = _mm256_setzero_ps();
    gl_f64x8 ryD = gl_f64x8_zero();
    __m256 ryAlpha = _mm256_setzero_ps();
    __m256 rz = _mm256_setzero_ps();
    gl_f64x8 fudgeLimit = gl_f64x8_zero();
    gl_f64x8 fudge = gl_f64x8_zero();
    __m256 ry = _mm256_setzero_ps();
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
    ryD = gl_f64x8_set1(0.0);
    ryAlpha = _mm256_set1_ps(0.00000000f);
    rz = _mm256_set1_ps(0.00000000f);
    fudgeLimit = gl_f64x8_set1(0.0);
    fudge = gl_f64x8_set1(0.0);
    ry = _mm256_set1_ps(0.00000000f);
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
    ryD = gl_f64x8_sub(y, fyD);
    ryAlpha = gl_f64x8_to_f32x8(ryD);
    rz = gl_f64x8_to_f32x8(gl_f64x8_sub(z, fzD));
    fudgeLimit = gl_f64x8_blendv(ryD, origY, _mm256_and_si256(gl_f64x8_cmp_ge(origY, gl_f64x8_set1(0.0)), gl_f64x8_cmp_lt(origY, ryD)));
    fudge = gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_mul(fudgeLimit, invFudgeYScale), gl_f64x8_set1(1.0000000116860974E-7))), fudgeYScale);
    ry = gl_f64x8_to_f32x8(gl_f64x8_sub(ryD, fudge));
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
    v = _mm256_mul_ps(_mm256_mul_ps(_mm256_mul_ps(ryAlpha, ryAlpha), ryAlpha), _mm256_add_ps(_mm256_mul_ps(ryAlpha, _mm256_sub_ps(_mm256_mul_ps(ryAlpha, _mm256_set1_ps(6.00000000f)), _mm256_set1_ps(15.0000000f))), _mm256_set1_ps(10.0000000f)));
    w = _mm256_mul_ps(_mm256_mul_ps(_mm256_mul_ps(rz, rz), rz), _mm256_add_ps(_mm256_mul_ps(rz, _mm256_sub_ps(_mm256_mul_ps(rz, _mm256_set1_ps(6.00000000f)), _mm256_set1_ps(15.0000000f))), _mm256_set1_ps(10.0000000f)));
    x00 = _mm256_add_ps(d000, _mm256_mul_ps(u, _mm256_sub_ps(d100, d000)));
    x10 = _mm256_add_ps(d010, _mm256_mul_ps(u, _mm256_sub_ps(d110, d010)));
    x01 = _mm256_add_ps(d001, _mm256_mul_ps(u, _mm256_sub_ps(d101, d001)));
    x11 = _mm256_add_ps(d011, _mm256_mul_ps(u, _mm256_sub_ps(d111, d011)));
    y0 = _mm256_add_ps(x00, _mm256_mul_ps(v, _mm256_sub_ps(x10, x00)));
    y1 = _mm256_add_ps(x01, _mm256_mul_ps(v, _mm256_sub_ps(x11, x01)));
    return _mm256_add_ps(y0, _mm256_mul_ps(w, _mm256_sub_ps(y1, y0)));
}

GL_INLINE __m256 evalDensity_v8(__m256i bx, __m256i by, __m256i bz, __m256 gl_ch_0, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_ch_0;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    __m256 sqz_0 = _mm256_setzero_ps();
    __m256 n_1 = _mm256_setzero_ps();
    __m256 n_2 = _mm256_setzero_ps();
    sqz_0 = _mm256_set1_ps(0.00000000f);
    n_1 = _mm256_set1_ps(0.00000000f);
    n_2 = _mm256_set1_ps(0.00000000f);
    sqz_0 = _mm256_min_ps(_mm256_max_ps(gl_ch_0, _mm256_set1_ps(-1.00000000f)), _mm256_set1_ps(1.00000000f));
    n_1 = _mm256_sub_ps(_mm256_mul_ps(sqz_0, _mm256_set1_ps(0.500000000f)), _mm256_div_ps(_mm256_mul_ps(_mm256_mul_ps(sqz_0, sqz_0), sqz_0), _mm256_set1_ps(24.0000000f)));
    n_2 = _mm256_add_ps(n_1, _mm256_set1_ps(0.00000000f));
    return n_2;
}

#endif

static void gl_cpu_coarse_col_0(
    int32_t bx,
    int32_t bz,
    int32_t origin_by,
    int32_t total_cy,
    float* GL_RESTRICT out_col,
    const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins
) {
    (void)bx; (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    float n_0 = 0.0f;
    float n_1 = 0.0f;
    float dpx_2 = 0.0f;
    float dpz_4 = 0.0f;
    float n_5 = 0.0f;
    float n_6 = 0.0f;
    float n_7 = 0.0f;
    double nx_8 = 0.0;
    double ny_9 = 0.0;
    double nz_10 = 0.0;
    double wc_11 = 0.0;
    double wc_12 = 0.0;
    double wc_13 = 0.0;
    double wc_14 = 0.0;
    double wc_15 = 0.0;
    double wc_16 = 0.0;
    double wc_17 = 0.0;
    double wc_18 = 0.0;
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
    double wc_31 = 0.0;
    double wc_32 = 0.0;
    double wc_33 = 0.0;
    double wc_34 = 0.0;
    float bn_c_35 = 0.0f;
    double nx_36 = 0.0;
    double ny_37 = 0.0;
    double nz_38 = 0.0;
    double wc_39 = 0.0;
    double wc_40 = 0.0;
    double wc_41 = 0.0;
    double wc_42 = 0.0;
    double wc_43 = 0.0;
    double wc_44 = 0.0;
    double wc_45 = 0.0;
    double wc_46 = 0.0;
    double wc_47 = 0.0;
    double wc_48 = 0.0;
    double wc_49 = 0.0;
    double wc_50 = 0.0;
    double wc_51 = 0.0;
    double wc_52 = 0.0;
    double wc_53 = 0.0;
    double wc_54 = 0.0;
    double wc_55 = 0.0;
    double wc_56 = 0.0;
    double wc_57 = 0.0;
    double wc_58 = 0.0;
    double wc_59 = 0.0;
    double wc_60 = 0.0;
    double wc_61 = 0.0;
    double wc_62 = 0.0;
    double wc_63 = 0.0;
    double wc_64 = 0.0;
    double wc_65 = 0.0;
    double wc_66 = 0.0;
    double wc_67 = 0.0;
    double wc_68 = 0.0;
    double wc_69 = 0.0;
    double wc_70 = 0.0;
    double wc_71 = 0.0;
    double wc_72 = 0.0;
    double wc_73 = 0.0;
    double wc_74 = 0.0;
    double wc_75 = 0.0;
    double wc_76 = 0.0;
    double wc_77 = 0.0;
    double wc_78 = 0.0;
    double wc_79 = 0.0;
    double wc_80 = 0.0;
    double wc_81 = 0.0;
    double wc_82 = 0.0;
    double wc_83 = 0.0;
    double wc_84 = 0.0;
    double wc_85 = 0.0;
    double wc_86 = 0.0;
    float bn_lo_87 = 0.0f;
    double nx_88 = 0.0;
    double ny_89 = 0.0;
    double nz_90 = 0.0;
    double wc_91 = 0.0;
    double wc_92 = 0.0;
    double wc_93 = 0.0;
    double wc_94 = 0.0;
    double wc_95 = 0.0;
    double wc_96 = 0.0;
    double wc_97 = 0.0;
    double wc_98 = 0.0;
    double wc_99 = 0.0;
    double wc_100 = 0.0;
    double wc_101 = 0.0;
    double wc_102 = 0.0;
    double wc_103 = 0.0;
    double wc_104 = 0.0;
    double wc_105 = 0.0;
    double wc_106 = 0.0;
    double wc_107 = 0.0;
    double wc_108 = 0.0;
    double wc_109 = 0.0;
    double wc_110 = 0.0;
    double wc_111 = 0.0;
    double wc_112 = 0.0;
    double wc_113 = 0.0;
    double wc_114 = 0.0;
    double wc_115 = 0.0;
    double wc_116 = 0.0;
    double wc_117 = 0.0;
    double wc_118 = 0.0;
    double wc_119 = 0.0;
    double wc_120 = 0.0;
    double wc_121 = 0.0;
    double wc_122 = 0.0;
    double wc_123 = 0.0;
    double wc_124 = 0.0;
    double wc_125 = 0.0;
    double wc_126 = 0.0;
    double wc_127 = 0.0;
    double wc_128 = 0.0;
    double wc_129 = 0.0;
    double wc_130 = 0.0;
    double wc_131 = 0.0;
    double wc_132 = 0.0;
    double wc_133 = 0.0;
    double wc_134 = 0.0;
    double wc_135 = 0.0;
    double wc_136 = 0.0;
    double wc_137 = 0.0;
    double wc_138 = 0.0;
    float bn_hi_139 = 0.0f;
    float n_140 = 0.0f;
    float n_141 = 0.0f;
    float n_142 = 0.0f;
    float n_143 = 0.0f;
    float n_144 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    float cse_3 = 0.0f;
    float cse_4 = 0.0f;
    float cse_5 = 0.0f;
    float cse_6 = 0.0f;
    float cse_7 = 0.0f;
    float cse_8 = 0.0f;
    float cse_9 = 0.0f;
    float cse_10 = 0.0f;
    float cse_11 = 0.0f;
    float cse_12 = 0.0f;
    float cse_13 = 0.0f;
    float cse_14 = 0.0f;
    float cse_15 = 0.0f;
    float cse_16 = 0.0f;
    float cse_17 = 0.0f;
    float cse_18 = 0.0f;
    float cse_19 = 0.0f;
    float cse_20 = 0.0f;
    float cse_21 = 0.0f;
    float cse_22 = 0.0f;
    float cse_23 = 0.0f;
    float cse_24 = 0.0f;
    float cse_25 = 0.0f;
    float cse_26 = 0.0f;
    float cse_27 = 0.0f;
    float cse_28 = 0.0f;
    float cse_29 = 0.0f;
    float cse_30 = 0.0f;
    float cse_31 = 0.0f;
    float cse_32 = 0.0f;
    float cse_33 = 0.0f;
    float cse_34 = 0.0f;
    float cse_35 = 0.0f;
    float cse_36 = 0.0f;
    float cse_37 = 0.0f;
    float cse_38 = 0.0f;
    float cse_39 = 0.0f;
    float cse_40 = 0.0f;
    float cse_41 = 0.0f;
    n_0 = 0.00000000f;
    n_1 = 0.00000000f;
    dpx_2 = 0.00000000f;
    dpz_4 = 0.00000000f;
    n_5 = 0.00000000f;
    n_6 = 0.00000000f;
    n_7 = 0.00000000f;
    nx_8 = 0.0;
    ny_9 = 0.0;
    nz_10 = 0.0;
    wc_11 = 0.0;
    wc_12 = 0.0;
    wc_13 = 0.0;
    wc_14 = 0.0;
    wc_15 = 0.0;
    wc_16 = 0.0;
    wc_17 = 0.0;
    wc_18 = 0.0;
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
    wc_31 = 0.0;
    wc_32 = 0.0;
    wc_33 = 0.0;
    wc_34 = 0.0;
    bn_c_35 = 0.00000000f;
    nx_36 = 0.0;
    ny_37 = 0.0;
    nz_38 = 0.0;
    wc_39 = 0.0;
    wc_40 = 0.0;
    wc_41 = 0.0;
    wc_42 = 0.0;
    wc_43 = 0.0;
    wc_44 = 0.0;
    wc_45 = 0.0;
    wc_46 = 0.0;
    wc_47 = 0.0;
    wc_48 = 0.0;
    wc_49 = 0.0;
    wc_50 = 0.0;
    wc_51 = 0.0;
    wc_52 = 0.0;
    wc_53 = 0.0;
    wc_54 = 0.0;
    wc_55 = 0.0;
    wc_56 = 0.0;
    wc_57 = 0.0;
    wc_58 = 0.0;
    wc_59 = 0.0;
    wc_60 = 0.0;
    wc_61 = 0.0;
    wc_62 = 0.0;
    wc_63 = 0.0;
    wc_64 = 0.0;
    wc_65 = 0.0;
    wc_66 = 0.0;
    wc_67 = 0.0;
    wc_68 = 0.0;
    wc_69 = 0.0;
    wc_70 = 0.0;
    wc_71 = 0.0;
    wc_72 = 0.0;
    wc_73 = 0.0;
    wc_74 = 0.0;
    wc_75 = 0.0;
    wc_76 = 0.0;
    wc_77 = 0.0;
    wc_78 = 0.0;
    wc_79 = 0.0;
    wc_80 = 0.0;
    wc_81 = 0.0;
    wc_82 = 0.0;
    wc_83 = 0.0;
    wc_84 = 0.0;
    wc_85 = 0.0;
    wc_86 = 0.0;
    bn_lo_87 = 0.00000000f;
    nx_88 = 0.0;
    ny_89 = 0.0;
    nz_90 = 0.0;
    wc_91 = 0.0;
    wc_92 = 0.0;
    wc_93 = 0.0;
    wc_94 = 0.0;
    wc_95 = 0.0;
    wc_96 = 0.0;
    wc_97 = 0.0;
    wc_98 = 0.0;
    wc_99 = 0.0;
    wc_100 = 0.0;
    wc_101 = 0.0;
    wc_102 = 0.0;
    wc_103 = 0.0;
    wc_104 = 0.0;
    wc_105 = 0.0;
    wc_106 = 0.0;
    wc_107 = 0.0;
    wc_108 = 0.0;
    wc_109 = 0.0;
    wc_110 = 0.0;
    wc_111 = 0.0;
    wc_112 = 0.0;
    wc_113 = 0.0;
    wc_114 = 0.0;
    wc_115 = 0.0;
    wc_116 = 0.0;
    wc_117 = 0.0;
    wc_118 = 0.0;
    wc_119 = 0.0;
    wc_120 = 0.0;
    wc_121 = 0.0;
    wc_122 = 0.0;
    wc_123 = 0.0;
    wc_124 = 0.0;
    wc_125 = 0.0;
    wc_126 = 0.0;
    wc_127 = 0.0;
    wc_128 = 0.0;
    wc_129 = 0.0;
    wc_130 = 0.0;
    wc_131 = 0.0;
    wc_132 = 0.0;
    wc_133 = 0.0;
    wc_134 = 0.0;
    wc_135 = 0.0;
    wc_136 = 0.0;
    wc_137 = 0.0;
    wc_138 = 0.0;
    bn_hi_139 = 0.00000000f;
    n_140 = 0.00000000f;
    n_141 = 0.00000000f;
    n_142 = 0.00000000f;
    n_143 = 0.00000000f;
    n_144 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    cse_7 = 0.00000000f;
    cse_8 = 0.00000000f;
    cse_9 = 0.00000000f;
    cse_10 = 0.00000000f;
    cse_11 = 0.00000000f;
    cse_12 = 0.00000000f;
    cse_13 = 0.00000000f;
    cse_14 = 0.00000000f;
    cse_15 = 0.00000000f;
    cse_16 = 0.00000000f;
    cse_17 = 0.00000000f;
    cse_18 = 0.00000000f;
    cse_19 = 0.00000000f;
    cse_20 = 0.00000000f;
    cse_21 = 0.00000000f;
    cse_22 = 0.00000000f;
    cse_23 = 0.00000000f;
    cse_24 = 0.00000000f;
    cse_25 = 0.00000000f;
    cse_26 = 0.00000000f;
    cse_27 = 0.00000000f;
    cse_28 = 0.00000000f;
    cse_29 = 0.00000000f;
    cse_30 = 0.00000000f;
    cse_31 = 0.00000000f;
    cse_32 = 0.00000000f;
    cse_33 = 0.00000000f;
    cse_34 = 0.00000000f;
    cse_35 = 0.00000000f;
    cse_36 = 0.00000000f;
    cse_37 = 0.00000000f;
    cse_38 = 0.00000000f;
    cse_39 = 0.00000000f;
    cse_40 = 0.00000000f;
    cse_41 = 0.00000000f;
    dpx_2 = ((float)(gl_i32_sub(0, bx)));
    dpz_4 = ((float)(gl_i32_sub(0, bz)));
    n_5 = ((fminf(fmaxf((100.000000f - sqrtf((((dpx_2 * dpx_2) + 0.00000000f) + (dpz_4 * dpz_4)))), -100.000000f), 80.0000000f) - 8.00000000f) * 0.00781250000f);
    cse_1 = gl_end_island_density(0, bx, bz, gl_perlin_padj_all, gl_perlin_origins);
    n_6 = cse_1;
    n_7 = fmaxf(n_5, n_6);
    nx_8 = (((double)(bx)) * 2.1387875000000003);
    nz_10 = (((double)(bz)) * 2.1387875000000003);
    wc_11 = nx_8;
    wc_13 = nz_10;
    wc_14 = (nx_8 * 0.5);
    wc_16 = (nz_10 * 0.5);
    wc_17 = (nx_8 * 0.25);
    wc_19 = (nz_10 * 0.25);
    wc_20 = (nx_8 * 0.125);
    wc_22 = (nz_10 * 0.125);
    wc_23 = (nx_8 * 0.0625);
    wc_25 = (nz_10 * 0.0625);
    wc_26 = (nx_8 * 0.03125);
    wc_28 = (nz_10 * 0.03125);
    wc_29 = (nx_8 * 0.015625);
    wc_31 = (nz_10 * 0.015625);
    wc_32 = (nx_8 * 0.0078125);
    wc_34 = (nz_10 * 0.0078125);
    nx_36 = (((double)(bx)) * 171.103);
    nz_38 = (((double)(bz)) * 171.103);
    wc_39 = nx_36;
    wc_41 = nz_38;
    wc_42 = (nx_36 * 0.5);
    wc_44 = (nz_38 * 0.5);
    wc_45 = (nx_36 * 0.25);
    wc_47 = (nz_38 * 0.25);
    wc_48 = (nx_36 * 0.125);
    wc_50 = (nz_38 * 0.125);
    wc_51 = (nx_36 * 0.0625);
    wc_53 = (nz_38 * 0.0625);
    wc_54 = (nx_36 * 0.03125);
    wc_56 = (nz_38 * 0.03125);
    wc_57 = (nx_36 * 0.015625);
    wc_59 = (nz_38 * 0.015625);
    wc_60 = (nx_36 * 0.0078125);
    wc_62 = (nz_38 * 0.0078125);
    wc_63 = (nx_36 * 0.00390625);
    wc_65 = (nz_38 * 0.00390625);
    wc_66 = (nx_36 * 0.001953125);
    wc_68 = (nz_38 * 0.001953125);
    wc_69 = (nx_36 * 9.765625E-4);
    wc_71 = (nz_38 * 9.765625E-4);
    wc_72 = (nx_36 * 4.8828125E-4);
    wc_74 = (nz_38 * 4.8828125E-4);
    wc_75 = (nx_36 * 2.44140625E-4);
    wc_77 = (nz_38 * 2.44140625E-4);
    wc_78 = (nx_36 * 1.220703125E-4);
    wc_80 = (nz_38 * 1.220703125E-4);
    wc_81 = (nx_36 * 6.103515625E-5);
    wc_83 = (nz_38 * 6.103515625E-5);
    wc_84 = (nx_36 * 3.0517578125E-5);
    wc_86 = (nz_38 * 3.0517578125E-5);
    nx_88 = (((double)(bx)) * 171.103);
    nz_90 = (((double)(bz)) * 171.103);
    wc_91 = nx_88;
    wc_93 = nz_90;
    wc_94 = (nx_88 * 0.5);
    wc_96 = (nz_90 * 0.5);
    wc_97 = (nx_88 * 0.25);
    wc_99 = (nz_90 * 0.25);
    wc_100 = (nx_88 * 0.125);
    wc_102 = (nz_90 * 0.125);
    wc_103 = (nx_88 * 0.0625);
    wc_105 = (nz_90 * 0.0625);
    wc_106 = (nx_88 * 0.03125);
    wc_108 = (nz_90 * 0.03125);
    wc_109 = (nx_88 * 0.015625);
    wc_111 = (nz_90 * 0.015625);
    wc_112 = (nx_88 * 0.0078125);
    wc_114 = (nz_90 * 0.0078125);
    wc_115 = (nx_88 * 0.00390625);
    wc_117 = (nz_90 * 0.00390625);
    wc_118 = (nx_88 * 0.001953125);
    wc_120 = (nz_90 * 0.001953125);
    wc_121 = (nx_88 * 9.765625E-4);
    wc_123 = (nz_90 * 9.765625E-4);
    wc_124 = (nx_88 * 4.8828125E-4);
    wc_126 = (nz_90 * 4.8828125E-4);
    wc_127 = (nx_88 * 2.44140625E-4);
    wc_129 = (nz_90 * 2.44140625E-4);
    wc_130 = (nx_88 * 1.220703125E-4);
    wc_132 = (nz_90 * 1.220703125E-4);
    wc_133 = (nx_88 * 6.103515625E-5);
    wc_135 = (nz_90 * 6.103515625E-5);
    wc_136 = (nx_88 * 3.0517578125E-5);
    wc_138 = (nz_90 * 3.0517578125E-5);
    for (int32_t gy_idx = 0; gy_idx < total_cy; ++gy_idx) {
        const int32_t by = gl_i32_add(origin_by, gy_idx * 4);
        (void)by;
        n_0 = (0.00000000f + (((float)(gl_i32_sub(((((by) > (4) ? (by) : (4))) < (32) ? (((by) > (4) ? (by) : (4))) : (32)), 4))) * 0.0357142873f));
        n_1 = (1.00000000f + (((float)(gl_i32_sub(((((by) > (56) ? (by) : (56))) < (312) ? (((by) > (56) ? (by) : (56))) : (312)), 56))) * -0.00390625000f));
        ny_9 = (((double)(by)) * 1.0693937500000001);
        wc_12 = ny_9;
        wc_15 = (ny_9 * 0.5);
        wc_18 = (ny_9 * 0.25);
        wc_21 = (ny_9 * 0.125);
        wc_24 = (ny_9 * 0.0625);
        wc_27 = (ny_9 * 0.03125);
        wc_30 = (ny_9 * 0.015625);
        wc_33 = (ny_9 * 0.0078125);
        cse_2 = gl_perlin_3d_smeared(8448, (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(96)]), (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(97)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(98)]), ny_9, 4.277575000000001, 0.23377731541819835, gl_perlin_padj_all, gl_perlin_origins);
        cse_3 = gl_perlin_3d_smeared(8704, (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(99)]), (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(100)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(101)]), (ny_9 * 0.5), 2.1387875000000003, 0.4675546308363967, gl_perlin_padj_all, gl_perlin_origins);
        cse_4 = gl_perlin_3d_smeared(8960, (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(102)]), (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(103)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(104)]), (ny_9 * 0.25), 1.0693937500000001, 0.9351092616727934, gl_perlin_padj_all, gl_perlin_origins);
        cse_5 = gl_perlin_3d_smeared(9216, (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(105)]), (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(106)]), (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(107)]), (ny_9 * 0.125), 0.5346968750000001, 1.8702185233455868, gl_perlin_padj_all, gl_perlin_origins);
        cse_6 = gl_perlin_3d_smeared(9472, (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(108)]), (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(109)]), (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(110)]), (ny_9 * 0.0625), 0.26734843750000004, 3.7404370466911736, gl_perlin_padj_all, gl_perlin_origins);
        cse_7 = gl_perlin_3d_smeared(9728, (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(111)]), (((((wc_27 >= -1.6777215999999998E7) && (wc_27 < 1.6777215999999998E7))) ? (wc_27) : ((wc_27 - (floor(((wc_27 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(112)]), (((((wc_28 >= -1.6777215999999998E7) && (wc_28 < 1.6777215999999998E7))) ? (wc_28) : ((wc_28 - (floor(((wc_28 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(113)]), (ny_9 * 0.03125), 0.13367421875000002, 7.480874093382347, gl_perlin_padj_all, gl_perlin_origins);
        cse_8 = gl_perlin_3d_smeared(9984, (((((wc_29 >= -1.6777215999999998E7) && (wc_29 < 1.6777215999999998E7))) ? (wc_29) : ((wc_29 - (floor(((wc_29 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(114)]), (((((wc_30 >= -1.6777215999999998E7) && (wc_30 < 1.6777215999999998E7))) ? (wc_30) : ((wc_30 - (floor(((wc_30 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(115)]), (((((wc_31 >= -1.6777215999999998E7) && (wc_31 < 1.6777215999999998E7))) ? (wc_31) : ((wc_31 - (floor(((wc_31 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(116)]), (ny_9 * 0.015625), 0.06683710937500001, 14.961748186764694, gl_perlin_padj_all, gl_perlin_origins);
        cse_9 = gl_perlin_3d_smeared(10240, (((((wc_32 >= -1.6777215999999998E7) && (wc_32 < 1.6777215999999998E7))) ? (wc_32) : ((wc_32 - (floor(((wc_32 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(117)]), (((((wc_33 >= -1.6777215999999998E7) && (wc_33 < 1.6777215999999998E7))) ? (wc_33) : ((wc_33 - (floor(((wc_33 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(118)]), (((((wc_34 >= -1.6777215999999998E7) && (wc_34 < 1.6777215999999998E7))) ? (wc_34) : ((wc_34 - (floor(((wc_34 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(119)]), (ny_9 * 0.0078125), 0.033418554687500004, 29.92349637352939, gl_perlin_padj_all, gl_perlin_origins);
        bn_c_35 = fminf(fmaxf((((((((((0.0500000007f * cse_2) + (0.100000001f * cse_3)) + (0.200000003f * cse_4)) + (0.400000006f * cse_5)) + (0.800000012f * cse_6)) + (1.60000002f * cse_7)) + (3.20000005f * cse_8)) + (6.40000010f * cse_9)) + 0.500000000f), 0.00000000f), 1.00000000f);
        ny_37 = (((double)(by)) * 171.103);
        wc_40 = ny_37;
        wc_43 = (ny_37 * 0.5);
        wc_46 = (ny_37 * 0.25);
        wc_49 = (ny_37 * 0.125);
        wc_52 = (ny_37 * 0.0625);
        wc_55 = (ny_37 * 0.03125);
        wc_58 = (ny_37 * 0.015625);
        wc_61 = (ny_37 * 0.0078125);
        wc_64 = (ny_37 * 0.00390625);
        wc_67 = (ny_37 * 0.001953125);
        wc_70 = (ny_37 * 9.765625E-4);
        wc_73 = (ny_37 * 4.8828125E-4);
        wc_76 = (ny_37 * 2.44140625E-4);
        wc_79 = (ny_37 * 1.220703125E-4);
        wc_82 = (ny_37 * 6.103515625E-5);
        wc_85 = (ny_37 * 3.0517578125E-5);
        cse_10 = gl_perlin_3d_smeared(256, (((((wc_39 >= -1.6777215999999998E7) && (wc_39 < 1.6777215999999998E7))) ? (wc_39) : ((wc_39 - (floor(((wc_39 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(0)]), (((((wc_40 >= -1.6777215999999998E7) && (wc_40 < 1.6777215999999998E7))) ? (wc_40) : ((wc_40 - (floor(((wc_40 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(1)]), (((((wc_41 >= -1.6777215999999998E7) && (wc_41 < 1.6777215999999998E7))) ? (wc_41) : ((wc_41 - (floor(((wc_41 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(2)]), ny_37, 684.412, 0.0014611082213637399, gl_perlin_padj_all, gl_perlin_origins);
        cse_11 = gl_perlin_3d_smeared(512, (((((wc_42 >= -1.6777215999999998E7) && (wc_42 < 1.6777215999999998E7))) ? (wc_42) : ((wc_42 - (floor(((wc_42 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(3)]), (((((wc_43 >= -1.6777215999999998E7) && (wc_43 < 1.6777215999999998E7))) ? (wc_43) : ((wc_43 - (floor(((wc_43 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(4)]), (((((wc_44 >= -1.6777215999999998E7) && (wc_44 < 1.6777215999999998E7))) ? (wc_44) : ((wc_44 - (floor(((wc_44 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(5)]), (ny_37 * 0.5), 342.206, 0.0029222164427274797, gl_perlin_padj_all, gl_perlin_origins);
        cse_12 = gl_perlin_3d_smeared(768, (((((wc_45 >= -1.6777215999999998E7) && (wc_45 < 1.6777215999999998E7))) ? (wc_45) : ((wc_45 - (floor(((wc_45 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(6)]), (((((wc_46 >= -1.6777215999999998E7) && (wc_46 < 1.6777215999999998E7))) ? (wc_46) : ((wc_46 - (floor(((wc_46 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(7)]), (((((wc_47 >= -1.6777215999999998E7) && (wc_47 < 1.6777215999999998E7))) ? (wc_47) : ((wc_47 - (floor(((wc_47 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(8)]), (ny_37 * 0.25), 171.103, 0.0058444328854549595, gl_perlin_padj_all, gl_perlin_origins);
        cse_13 = gl_perlin_3d_smeared(1024, (((((wc_48 >= -1.6777215999999998E7) && (wc_48 < 1.6777215999999998E7))) ? (wc_48) : ((wc_48 - (floor(((wc_48 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(9)]), (((((wc_49 >= -1.6777215999999998E7) && (wc_49 < 1.6777215999999998E7))) ? (wc_49) : ((wc_49 - (floor(((wc_49 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(10)]), (((((wc_50 >= -1.6777215999999998E7) && (wc_50 < 1.6777215999999998E7))) ? (wc_50) : ((wc_50 - (floor(((wc_50 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(11)]), (ny_37 * 0.125), 85.5515, 0.011688865770909919, gl_perlin_padj_all, gl_perlin_origins);
        cse_14 = gl_perlin_3d_smeared(1280, (((((wc_51 >= -1.6777215999999998E7) && (wc_51 < 1.6777215999999998E7))) ? (wc_51) : ((wc_51 - (floor(((wc_51 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(12)]), (((((wc_52 >= -1.6777215999999998E7) && (wc_52 < 1.6777215999999998E7))) ? (wc_52) : ((wc_52 - (floor(((wc_52 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(13)]), (((((wc_53 >= -1.6777215999999998E7) && (wc_53 < 1.6777215999999998E7))) ? (wc_53) : ((wc_53 - (floor(((wc_53 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(14)]), (ny_37 * 0.0625), 42.77575, 0.023377731541819838, gl_perlin_padj_all, gl_perlin_origins);
        cse_15 = gl_perlin_3d_smeared(1536, (((((wc_54 >= -1.6777215999999998E7) && (wc_54 < 1.6777215999999998E7))) ? (wc_54) : ((wc_54 - (floor(((wc_54 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(15)]), (((((wc_55 >= -1.6777215999999998E7) && (wc_55 < 1.6777215999999998E7))) ? (wc_55) : ((wc_55 - (floor(((wc_55 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(16)]), (((((wc_56 >= -1.6777215999999998E7) && (wc_56 < 1.6777215999999998E7))) ? (wc_56) : ((wc_56 - (floor(((wc_56 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(17)]), (ny_37 * 0.03125), 21.387875, 0.046755463083639676, gl_perlin_padj_all, gl_perlin_origins);
        cse_16 = gl_perlin_3d_smeared(1792, (((((wc_57 >= -1.6777215999999998E7) && (wc_57 < 1.6777215999999998E7))) ? (wc_57) : ((wc_57 - (floor(((wc_57 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(18)]), (((((wc_58 >= -1.6777215999999998E7) && (wc_58 < 1.6777215999999998E7))) ? (wc_58) : ((wc_58 - (floor(((wc_58 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(19)]), (((((wc_59 >= -1.6777215999999998E7) && (wc_59 < 1.6777215999999998E7))) ? (wc_59) : ((wc_59 - (floor(((wc_59 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(20)]), (ny_37 * 0.015625), 10.6939375, 0.09351092616727935, gl_perlin_padj_all, gl_perlin_origins);
        cse_17 = gl_perlin_3d_smeared(2048, (((((wc_60 >= -1.6777215999999998E7) && (wc_60 < 1.6777215999999998E7))) ? (wc_60) : ((wc_60 - (floor(((wc_60 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(21)]), (((((wc_61 >= -1.6777215999999998E7) && (wc_61 < 1.6777215999999998E7))) ? (wc_61) : ((wc_61 - (floor(((wc_61 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(22)]), (((((wc_62 >= -1.6777215999999998E7) && (wc_62 < 1.6777215999999998E7))) ? (wc_62) : ((wc_62 - (floor(((wc_62 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(23)]), (ny_37 * 0.0078125), 5.34696875, 0.1870218523345587, gl_perlin_padj_all, gl_perlin_origins);
        cse_18 = gl_perlin_3d_smeared(2304, (((((wc_63 >= -1.6777215999999998E7) && (wc_63 < 1.6777215999999998E7))) ? (wc_63) : ((wc_63 - (floor(((wc_63 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(24)]), (((((wc_64 >= -1.6777215999999998E7) && (wc_64 < 1.6777215999999998E7))) ? (wc_64) : ((wc_64 - (floor(((wc_64 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(25)]), (((((wc_65 >= -1.6777215999999998E7) && (wc_65 < 1.6777215999999998E7))) ? (wc_65) : ((wc_65 - (floor(((wc_65 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(26)]), (ny_37 * 0.00390625), 2.673484375, 0.3740437046691174, gl_perlin_padj_all, gl_perlin_origins);
        cse_19 = gl_perlin_3d_smeared(2560, (((((wc_66 >= -1.6777215999999998E7) && (wc_66 < 1.6777215999999998E7))) ? (wc_66) : ((wc_66 - (floor(((wc_66 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(27)]), (((((wc_67 >= -1.6777215999999998E7) && (wc_67 < 1.6777215999999998E7))) ? (wc_67) : ((wc_67 - (floor(((wc_67 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(28)]), (((((wc_68 >= -1.6777215999999998E7) && (wc_68 < 1.6777215999999998E7))) ? (wc_68) : ((wc_68 - (floor(((wc_68 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(29)]), (ny_37 * 0.001953125), 1.3367421875, 0.7480874093382348, gl_perlin_padj_all, gl_perlin_origins);
        cse_20 = gl_perlin_3d_smeared(2816, (((((wc_69 >= -1.6777215999999998E7) && (wc_69 < 1.6777215999999998E7))) ? (wc_69) : ((wc_69 - (floor(((wc_69 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(30)]), (((((wc_70 >= -1.6777215999999998E7) && (wc_70 < 1.6777215999999998E7))) ? (wc_70) : ((wc_70 - (floor(((wc_70 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(31)]), (((((wc_71 >= -1.6777215999999998E7) && (wc_71 < 1.6777215999999998E7))) ? (wc_71) : ((wc_71 - (floor(((wc_71 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(32)]), (ny_37 * 9.765625E-4), 0.66837109375, 1.4961748186764696, gl_perlin_padj_all, gl_perlin_origins);
        cse_21 = gl_perlin_3d_smeared(3072, (((((wc_72 >= -1.6777215999999998E7) && (wc_72 < 1.6777215999999998E7))) ? (wc_72) : ((wc_72 - (floor(((wc_72 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(33)]), (((((wc_73 >= -1.6777215999999998E7) && (wc_73 < 1.6777215999999998E7))) ? (wc_73) : ((wc_73 - (floor(((wc_73 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(34)]), (((((wc_74 >= -1.6777215999999998E7) && (wc_74 < 1.6777215999999998E7))) ? (wc_74) : ((wc_74 - (floor(((wc_74 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(35)]), (ny_37 * 4.8828125E-4), 0.334185546875, 2.9923496373529392, gl_perlin_padj_all, gl_perlin_origins);
        cse_22 = gl_perlin_3d_smeared(3328, (((((wc_75 >= -1.6777215999999998E7) && (wc_75 < 1.6777215999999998E7))) ? (wc_75) : ((wc_75 - (floor(((wc_75 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(36)]), (((((wc_76 >= -1.6777215999999998E7) && (wc_76 < 1.6777215999999998E7))) ? (wc_76) : ((wc_76 - (floor(((wc_76 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(37)]), (((((wc_77 >= -1.6777215999999998E7) && (wc_77 < 1.6777215999999998E7))) ? (wc_77) : ((wc_77 - (floor(((wc_77 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(38)]), (ny_37 * 2.44140625E-4), 0.1670927734375, 5.9846992747058785, gl_perlin_padj_all, gl_perlin_origins);
        cse_23 = gl_perlin_3d_smeared(3584, (((((wc_78 >= -1.6777215999999998E7) && (wc_78 < 1.6777215999999998E7))) ? (wc_78) : ((wc_78 - (floor(((wc_78 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(39)]), (((((wc_79 >= -1.6777215999999998E7) && (wc_79 < 1.6777215999999998E7))) ? (wc_79) : ((wc_79 - (floor(((wc_79 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(40)]), (((((wc_80 >= -1.6777215999999998E7) && (wc_80 < 1.6777215999999998E7))) ? (wc_80) : ((wc_80 - (floor(((wc_80 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(41)]), (ny_37 * 1.220703125E-4), 0.08354638671875, 11.969398549411757, gl_perlin_padj_all, gl_perlin_origins);
        cse_24 = gl_perlin_3d_smeared(3840, (((((wc_81 >= -1.6777215999999998E7) && (wc_81 < 1.6777215999999998E7))) ? (wc_81) : ((wc_81 - (floor(((wc_81 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(42)]), (((((wc_82 >= -1.6777215999999998E7) && (wc_82 < 1.6777215999999998E7))) ? (wc_82) : ((wc_82 - (floor(((wc_82 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(43)]), (((((wc_83 >= -1.6777215999999998E7) && (wc_83 < 1.6777215999999998E7))) ? (wc_83) : ((wc_83 - (floor(((wc_83 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(44)]), (ny_37 * 6.103515625E-5), 0.041773193359375, 23.938797098823514, gl_perlin_padj_all, gl_perlin_origins);
        cse_25 = gl_perlin_3d_smeared(4096, (((((wc_84 >= -1.6777215999999998E7) && (wc_84 < 1.6777215999999998E7))) ? (wc_84) : ((wc_84 - (floor(((wc_84 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(45)]), (((((wc_85 >= -1.6777215999999998E7) && (wc_85 < 1.6777215999999998E7))) ? (wc_85) : ((wc_85 - (floor(((wc_85 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(46)]), (((((wc_86 >= -1.6777215999999998E7) && (wc_86 < 1.6777215999999998E7))) ? (wc_86) : ((wc_86 - (floor(((wc_86 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(47)]), (ny_37 * 3.0517578125E-5), 0.0208865966796875, 47.87759419764703, gl_perlin_padj_all, gl_perlin_origins);
        bn_lo_87 = ((((((((((((((((1.52587891e-05f * cse_10) + (3.05175781e-05f * cse_11)) + (6.10351563e-05f * cse_12)) + (0.000122070313f * cse_13)) + (0.000244140625f * cse_14)) + (0.000488281250f * cse_15)) + (0.000976562500f * cse_16)) + (0.00195312500f * cse_17)) + (0.00390625000f * cse_18)) + (0.00781250000f * cse_19)) + (0.0156250000f * cse_20)) + (0.0312500000f * cse_21)) + (0.0625000000f * cse_22)) + (0.125000000f * cse_23)) + (0.250000000f * cse_24)) + (0.500000000f * cse_25));
        ny_89 = (((double)(by)) * 171.103);
        wc_92 = ny_89;
        wc_95 = (ny_89 * 0.5);
        wc_98 = (ny_89 * 0.25);
        wc_101 = (ny_89 * 0.125);
        wc_104 = (ny_89 * 0.0625);
        wc_107 = (ny_89 * 0.03125);
        wc_110 = (ny_89 * 0.015625);
        wc_113 = (ny_89 * 0.0078125);
        wc_116 = (ny_89 * 0.00390625);
        wc_119 = (ny_89 * 0.001953125);
        wc_122 = (ny_89 * 9.765625E-4);
        wc_125 = (ny_89 * 4.8828125E-4);
        wc_128 = (ny_89 * 2.44140625E-4);
        wc_131 = (ny_89 * 1.220703125E-4);
        wc_134 = (ny_89 * 6.103515625E-5);
        wc_137 = (ny_89 * 3.0517578125E-5);
        cse_26 = gl_perlin_3d_smeared(4352, (((((wc_91 >= -1.6777215999999998E7) && (wc_91 < 1.6777215999999998E7))) ? (wc_91) : ((wc_91 - (floor(((wc_91 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(48)]), (((((wc_92 >= -1.6777215999999998E7) && (wc_92 < 1.6777215999999998E7))) ? (wc_92) : ((wc_92 - (floor(((wc_92 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(49)]), (((((wc_93 >= -1.6777215999999998E7) && (wc_93 < 1.6777215999999998E7))) ? (wc_93) : ((wc_93 - (floor(((wc_93 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(50)]), ny_89, 684.412, 0.0014611082213637399, gl_perlin_padj_all, gl_perlin_origins);
        cse_27 = gl_perlin_3d_smeared(4608, (((((wc_94 >= -1.6777215999999998E7) && (wc_94 < 1.6777215999999998E7))) ? (wc_94) : ((wc_94 - (floor(((wc_94 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(51)]), (((((wc_95 >= -1.6777215999999998E7) && (wc_95 < 1.6777215999999998E7))) ? (wc_95) : ((wc_95 - (floor(((wc_95 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(52)]), (((((wc_96 >= -1.6777215999999998E7) && (wc_96 < 1.6777215999999998E7))) ? (wc_96) : ((wc_96 - (floor(((wc_96 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(53)]), (ny_89 * 0.5), 342.206, 0.0029222164427274797, gl_perlin_padj_all, gl_perlin_origins);
        cse_28 = gl_perlin_3d_smeared(4864, (((((wc_97 >= -1.6777215999999998E7) && (wc_97 < 1.6777215999999998E7))) ? (wc_97) : ((wc_97 - (floor(((wc_97 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(54)]), (((((wc_98 >= -1.6777215999999998E7) && (wc_98 < 1.6777215999999998E7))) ? (wc_98) : ((wc_98 - (floor(((wc_98 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(55)]), (((((wc_99 >= -1.6777215999999998E7) && (wc_99 < 1.6777215999999998E7))) ? (wc_99) : ((wc_99 - (floor(((wc_99 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(56)]), (ny_89 * 0.25), 171.103, 0.0058444328854549595, gl_perlin_padj_all, gl_perlin_origins);
        cse_29 = gl_perlin_3d_smeared(5120, (((((wc_100 >= -1.6777215999999998E7) && (wc_100 < 1.6777215999999998E7))) ? (wc_100) : ((wc_100 - (floor(((wc_100 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(57)]), (((((wc_101 >= -1.6777215999999998E7) && (wc_101 < 1.6777215999999998E7))) ? (wc_101) : ((wc_101 - (floor(((wc_101 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(58)]), (((((wc_102 >= -1.6777215999999998E7) && (wc_102 < 1.6777215999999998E7))) ? (wc_102) : ((wc_102 - (floor(((wc_102 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(59)]), (ny_89 * 0.125), 85.5515, 0.011688865770909919, gl_perlin_padj_all, gl_perlin_origins);
        cse_30 = gl_perlin_3d_smeared(5376, (((((wc_103 >= -1.6777215999999998E7) && (wc_103 < 1.6777215999999998E7))) ? (wc_103) : ((wc_103 - (floor(((wc_103 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(60)]), (((((wc_104 >= -1.6777215999999998E7) && (wc_104 < 1.6777215999999998E7))) ? (wc_104) : ((wc_104 - (floor(((wc_104 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(61)]), (((((wc_105 >= -1.6777215999999998E7) && (wc_105 < 1.6777215999999998E7))) ? (wc_105) : ((wc_105 - (floor(((wc_105 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(62)]), (ny_89 * 0.0625), 42.77575, 0.023377731541819838, gl_perlin_padj_all, gl_perlin_origins);
        cse_31 = gl_perlin_3d_smeared(5632, (((((wc_106 >= -1.6777215999999998E7) && (wc_106 < 1.6777215999999998E7))) ? (wc_106) : ((wc_106 - (floor(((wc_106 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(63)]), (((((wc_107 >= -1.6777215999999998E7) && (wc_107 < 1.6777215999999998E7))) ? (wc_107) : ((wc_107 - (floor(((wc_107 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(64)]), (((((wc_108 >= -1.6777215999999998E7) && (wc_108 < 1.6777215999999998E7))) ? (wc_108) : ((wc_108 - (floor(((wc_108 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(65)]), (ny_89 * 0.03125), 21.387875, 0.046755463083639676, gl_perlin_padj_all, gl_perlin_origins);
        cse_32 = gl_perlin_3d_smeared(5888, (((((wc_109 >= -1.6777215999999998E7) && (wc_109 < 1.6777215999999998E7))) ? (wc_109) : ((wc_109 - (floor(((wc_109 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(66)]), (((((wc_110 >= -1.6777215999999998E7) && (wc_110 < 1.6777215999999998E7))) ? (wc_110) : ((wc_110 - (floor(((wc_110 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(67)]), (((((wc_111 >= -1.6777215999999998E7) && (wc_111 < 1.6777215999999998E7))) ? (wc_111) : ((wc_111 - (floor(((wc_111 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(68)]), (ny_89 * 0.015625), 10.6939375, 0.09351092616727935, gl_perlin_padj_all, gl_perlin_origins);
        cse_33 = gl_perlin_3d_smeared(6144, (((((wc_112 >= -1.6777215999999998E7) && (wc_112 < 1.6777215999999998E7))) ? (wc_112) : ((wc_112 - (floor(((wc_112 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(69)]), (((((wc_113 >= -1.6777215999999998E7) && (wc_113 < 1.6777215999999998E7))) ? (wc_113) : ((wc_113 - (floor(((wc_113 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(70)]), (((((wc_114 >= -1.6777215999999998E7) && (wc_114 < 1.6777215999999998E7))) ? (wc_114) : ((wc_114 - (floor(((wc_114 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(71)]), (ny_89 * 0.0078125), 5.34696875, 0.1870218523345587, gl_perlin_padj_all, gl_perlin_origins);
        cse_34 = gl_perlin_3d_smeared(6400, (((((wc_115 >= -1.6777215999999998E7) && (wc_115 < 1.6777215999999998E7))) ? (wc_115) : ((wc_115 - (floor(((wc_115 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(72)]), (((((wc_116 >= -1.6777215999999998E7) && (wc_116 < 1.6777215999999998E7))) ? (wc_116) : ((wc_116 - (floor(((wc_116 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(73)]), (((((wc_117 >= -1.6777215999999998E7) && (wc_117 < 1.6777215999999998E7))) ? (wc_117) : ((wc_117 - (floor(((wc_117 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(74)]), (ny_89 * 0.00390625), 2.673484375, 0.3740437046691174, gl_perlin_padj_all, gl_perlin_origins);
        cse_35 = gl_perlin_3d_smeared(6656, (((((wc_118 >= -1.6777215999999998E7) && (wc_118 < 1.6777215999999998E7))) ? (wc_118) : ((wc_118 - (floor(((wc_118 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(75)]), (((((wc_119 >= -1.6777215999999998E7) && (wc_119 < 1.6777215999999998E7))) ? (wc_119) : ((wc_119 - (floor(((wc_119 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(76)]), (((((wc_120 >= -1.6777215999999998E7) && (wc_120 < 1.6777215999999998E7))) ? (wc_120) : ((wc_120 - (floor(((wc_120 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(77)]), (ny_89 * 0.001953125), 1.3367421875, 0.7480874093382348, gl_perlin_padj_all, gl_perlin_origins);
        cse_36 = gl_perlin_3d_smeared(6912, (((((wc_121 >= -1.6777215999999998E7) && (wc_121 < 1.6777215999999998E7))) ? (wc_121) : ((wc_121 - (floor(((wc_121 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(78)]), (((((wc_122 >= -1.6777215999999998E7) && (wc_122 < 1.6777215999999998E7))) ? (wc_122) : ((wc_122 - (floor(((wc_122 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(79)]), (((((wc_123 >= -1.6777215999999998E7) && (wc_123 < 1.6777215999999998E7))) ? (wc_123) : ((wc_123 - (floor(((wc_123 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(80)]), (ny_89 * 9.765625E-4), 0.66837109375, 1.4961748186764696, gl_perlin_padj_all, gl_perlin_origins);
        cse_37 = gl_perlin_3d_smeared(7168, (((((wc_124 >= -1.6777215999999998E7) && (wc_124 < 1.6777215999999998E7))) ? (wc_124) : ((wc_124 - (floor(((wc_124 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(81)]), (((((wc_125 >= -1.6777215999999998E7) && (wc_125 < 1.6777215999999998E7))) ? (wc_125) : ((wc_125 - (floor(((wc_125 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(82)]), (((((wc_126 >= -1.6777215999999998E7) && (wc_126 < 1.6777215999999998E7))) ? (wc_126) : ((wc_126 - (floor(((wc_126 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(83)]), (ny_89 * 4.8828125E-4), 0.334185546875, 2.9923496373529392, gl_perlin_padj_all, gl_perlin_origins);
        cse_38 = gl_perlin_3d_smeared(7424, (((((wc_127 >= -1.6777215999999998E7) && (wc_127 < 1.6777215999999998E7))) ? (wc_127) : ((wc_127 - (floor(((wc_127 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(84)]), (((((wc_128 >= -1.6777215999999998E7) && (wc_128 < 1.6777215999999998E7))) ? (wc_128) : ((wc_128 - (floor(((wc_128 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(85)]), (((((wc_129 >= -1.6777215999999998E7) && (wc_129 < 1.6777215999999998E7))) ? (wc_129) : ((wc_129 - (floor(((wc_129 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(86)]), (ny_89 * 2.44140625E-4), 0.1670927734375, 5.9846992747058785, gl_perlin_padj_all, gl_perlin_origins);
        cse_39 = gl_perlin_3d_smeared(7680, (((((wc_130 >= -1.6777215999999998E7) && (wc_130 < 1.6777215999999998E7))) ? (wc_130) : ((wc_130 - (floor(((wc_130 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(87)]), (((((wc_131 >= -1.6777215999999998E7) && (wc_131 < 1.6777215999999998E7))) ? (wc_131) : ((wc_131 - (floor(((wc_131 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(88)]), (((((wc_132 >= -1.6777215999999998E7) && (wc_132 < 1.6777215999999998E7))) ? (wc_132) : ((wc_132 - (floor(((wc_132 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(89)]), (ny_89 * 1.220703125E-4), 0.08354638671875, 11.969398549411757, gl_perlin_padj_all, gl_perlin_origins);
        cse_40 = gl_perlin_3d_smeared(7936, (((((wc_133 >= -1.6777215999999998E7) && (wc_133 < 1.6777215999999998E7))) ? (wc_133) : ((wc_133 - (floor(((wc_133 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(90)]), (((((wc_134 >= -1.6777215999999998E7) && (wc_134 < 1.6777215999999998E7))) ? (wc_134) : ((wc_134 - (floor(((wc_134 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(91)]), (((((wc_135 >= -1.6777215999999998E7) && (wc_135 < 1.6777215999999998E7))) ? (wc_135) : ((wc_135 - (floor(((wc_135 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(92)]), (ny_89 * 6.103515625E-5), 0.041773193359375, 23.938797098823514, gl_perlin_padj_all, gl_perlin_origins);
        cse_41 = gl_perlin_3d_smeared(8192, (((((wc_136 >= -1.6777215999999998E7) && (wc_136 < 1.6777215999999998E7))) ? (wc_136) : ((wc_136 - (floor(((wc_136 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(93)]), (((((wc_137 >= -1.6777215999999998E7) && (wc_137 < 1.6777215999999998E7))) ? (wc_137) : ((wc_137 - (floor(((wc_137 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(94)]), (((((wc_138 >= -1.6777215999999998E7) && (wc_138 < 1.6777215999999998E7))) ? (wc_138) : ((wc_138 - (floor(((wc_138 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(95)]), (ny_89 * 3.0517578125E-5), 0.0208865966796875, 47.87759419764703, gl_perlin_padj_all, gl_perlin_origins);
        bn_hi_139 = ((((((((((((((((1.52587891e-05f * cse_26) + (3.05175781e-05f * cse_27)) + (6.10351563e-05f * cse_28)) + (0.000122070313f * cse_29)) + (0.000244140625f * cse_30)) + (0.000488281250f * cse_31)) + (0.000976562500f * cse_32)) + (0.00195312500f * cse_33)) + (0.00390625000f * cse_34)) + (0.00781250000f * cse_35)) + (0.0156250000f * cse_36)) + (0.0312500000f * cse_37)) + (0.0625000000f * cse_38)) + (0.125000000f * cse_39)) + (0.250000000f * cse_40)) + (0.500000000f * cse_41));
        n_140 = (bn_lo_87 + (bn_c_35 * (bn_hi_139 - bn_lo_87)));
        n_141 = (n_7 + n_140);
        n_142 = (((n_1 == 0.00000000f)) ? (-23.4375000f) : ((((n_1 == 1.00000000f)) ? (n_141) : ((-23.4375000f + (n_1 * (n_141 - -23.4375000f)))))));
        n_143 = (((n_0 == 0.00000000f)) ? (-0.234375000f) : ((((n_0 == 1.00000000f)) ? (n_142) : ((-0.234375000f + (n_0 * (n_142 - -0.234375000f)))))));
        n_144 = (n_143 * 0.639999986f);
        out_col[gy_idx] = (float)(n_144);
    }
}

static inline float gl_cpu_bury_contrib(const float dx, const float dy, const float dz) {
    const float d2 = dx * dx + dy * dy + dz * dz;
    return d2 >= 36.0f ? 0.0f : (1.0f - sqrtf(d2) / 6.0f);
}

static inline double gl_cpu_fast_inv_sqrt(double x) {
    const double xhalf = 0.5 * x;
    uint64_t u = 0u;
    memcpy(&u, &x, sizeof(u));
    u = UINT64_C(6910469410427058090) - (u >> 1);
    memcpy(&x, &u, sizeof(x));
    return x * (1.5 - xhalf * x * x);
}

static inline float gl_cpu_beard_contrib(const int32_t dx, const int32_t dy, const int32_t dz, const int32_t y_to_ground) {
    const int32_t xi = dx + 12;
    const int32_t yi = dy + 12;
    const int32_t zi = dz + 12;
    if ((uint32_t)xi >= 24u || (uint32_t)yi >= 24u || (uint32_t)zi >= 24u) {
        return 0.0f;
    }
    const float dy_off = (float)y_to_ground + 0.5f;
    const float d2 = ((float)(dx * dx) + dy_off * dy_off) + (float)(dz * dz);
    const float val = -dy_off * (float)gl_cpu_fast_inv_sqrt((double)(d2 / 2.0f)) / 2.0f;
    const double kdy = (double)dy + 0.5;
    const double kd2 = (double)(dx * dx) + kdy * kdy + (double)(dz * dz);
    const float k = (float)exp(-kd2 / 16.0);
    return val * k;
}

static inline float gl_cpu_eval_beardifier(
    const int32_t bx,
    const int32_t by,
    const int32_t bz,
    const int32_t* GL_RESTRICT beard_items8,
    const int32_t beard_count
) {
    float total = 0.0f;
    for (int32_t bi = 0; bi < beard_count; ++bi) {
        const int32_t* it = beard_items8 + ((size_t)bi << 3);
        const int32_t mode = it[7];
        if (mode == 5) {
            const int32_t jdx = bx - it[0];
            const int32_t jdy = by - it[1];
            const int32_t jdz = bz - it[2];
            total += gl_cpu_beard_contrib(jdx, jdy, jdz, jdy) * 0.4f;
        } else {
            int32_t bdx = it[0] - bx;
            const int32_t bdx2 = bx - it[3];
            if (bdx2 > bdx) bdx = bdx2;
            if (bdx < 0) bdx = 0;
            int32_t bdz = it[2] - bz;
            const int32_t bdz2 = bz - it[5];
            if (bdz2 > bdz) bdz = bdz2;
            if (bdz < 0) bdz = 0;
            const int32_t ground_y = it[6];
            const int32_t dy_g = by - ground_y;
            if (mode == 1) {
                total += gl_cpu_bury_contrib((float)bdx, (float)dy_g / 2.0f, (float)bdz);
            } else if (mode == 2) {
                total += gl_cpu_beard_contrib(bdx, dy_g, bdz, dy_g) * 0.8f;
            } else if (mode == 3) {
                int32_t bdy = ground_y - by;
                const int32_t bdy2 = by - it[4];
                if (bdy2 > bdy) bdy = bdy2;
                if (bdy < 0) bdy = 0;
                total += gl_cpu_beard_contrib(bdx, bdy, bdz, dy_g) * 0.8f;
            } else if (mode == 4) {
                int32_t bdy = it[1] - by;
                const int32_t bdy2 = by - it[4];
                if (bdy2 > bdy) bdy = bdy2;
                if (bdy < 0) bdy = 0;
                total += gl_cpu_bury_contrib((float)bdx / 2.0f, (float)bdy / 2.0f, (float)bdz / 2.0f) * 0.8f;
            }
        }
    }
    return total;
}

static inline uint8_t gl_cpu_encode_aquifer_density(const float d) {
    const float nd = (d < 0.0f) ? -d : 0.0f;
    int32_t qd = (nd < 1.0f) ? (int32_t)(nd * 64.0f + 0.5f) : (64 + (int32_t)((nd - 1.0f) * 8.0f + 0.5f));
    if (qd < 0) qd = 0;
    if (qd > 127) qd = 127;
    return (uint8_t)(128 + qd);
}

static int32_t gl_cpu_terrain_u8_chunk_impl(
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint8_t* GL_RESTRICT out_voxels,
    const int32_t* GL_RESTRICT beard_items8,
    int32_t beard_count,
    const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins
) {
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    if (out_voxels == NULL || section_count <= 0 || section_count > 64 || beard_count < 0 || (beard_count > 0 && beard_items8 == NULL)) {
        return -1;
    }
    const int32_t fluid_is_air = (default_fluid_is_air & 1) != 0 ? 1 : 0;
    const int32_t use_aquifer = (default_fluid_is_air & 2) != 0 ? 1 : 0;
    const int32_t total_cy = section_count * 4 + 1;
    const size_t col_stride = ((size_t)total_cy + 7u) & ~(size_t)7u;
    const size_t ch_stride = (size_t)9u * col_stride;
    float coarse_vals[2376];
    for (int32_t cz = 0; cz < 3; ++cz) {
        const int32_t gz = gl_i32_add(origin_bz, cz * 8);
        for (int32_t cx = 0; cx < 3; ++cx) {
            const int32_t gx = gl_i32_add(origin_bx, cx * 8);
            const size_t col_off = (size_t)(cz * 3 + cx) * col_stride;
            gl_cpu_coarse_col_0(gx, gz, origin_by, total_cy, coarse_vals + (size_t)0u * ch_stride + col_off, gl_perlin_padj_all, gl_perlin_origins);
        }
    }
    for (int32_t s = 0; s < section_count; ++s) {
        const int32_t base_y = gl_i32_add(origin_by, s << 4);
        const int32_t base_cy = s * 4;
        uint8_t* GL_RESTRICT sec_voxels = out_voxels + ((size_t)s << 12);
        int32_t sec_has_beard = 0;
        if (beard_count > 0) {
            for (int32_t bi = 0; bi < beard_count; ++bi) {
                const int32_t* it = beard_items8 + ((size_t)bi << 3);
                const int32_t imin_y = (it[7] == 5) ? (it[1] - 12) : (((it[1] < it[6]) ? it[1] : it[6]) - 12);
                const int32_t imax_y = (it[7] == 5) ? (it[1] + 12) : (((it[4] > it[6]) ? it[4] : it[6]) + 12);
                if (base_y + 15 >= imin_y && base_y <= imax_y) { sec_has_beard = 1; break; }
            }
        }
#if defined(GL_HAS_VEC8)
        const __m256i gl_x_lanes = _mm256_setr_epi32(0, 1, 2, 3, 4, 5, 6, 7);
        for (int32_t lz = 0; lz < 16; ++lz) {
            const int32_t bz = gl_i32_add(origin_bz, lz);
            const __m256i v_bz = _mm256_set1_epi32(bz);
            const int32_t col_cz = lz / 8;
            const float col_fz = (float)(lz - col_cz * 8) * 0.125000000f;
            for (int32_t lx_base = 0; lx_base < 16; lx_base += 8) {
                const __m256i v_bx = _mm256_add_epi32(_mm256_set1_epi32(gl_i32_add(origin_bx, lx_base)), gl_x_lanes);
                for (int32_t cy = 0; cy < 4; ++cy) {
                    const size_t gy0 = (size_t)(base_cy + cy);
                    GL_ALIGNAS(32) float cx0_arr_0[8];
                    GL_ALIGNAS(32) float step_arr_0[8];
                    const size_t chb_0 = (size_t)0u * ch_stride;
                    for (int32_t lane = 0; lane < 8; ++lane) {
                        const int32_t lx = lx_base + lane;
                        const int32_t col_cx = lx / 8;
                        const float col_fx = (float)(lx - col_cx * 8) * 0.125000000f;
                        const size_t col00 = (size_t)(col_cz * 3 + col_cx) * col_stride;
                        const size_t col10 = (size_t)(col_cz * 3 + col_cx + 1) * col_stride;
                        const size_t col01 = (size_t)((col_cz + 1) * 3 + col_cx) * col_stride;
                        const size_t col11 = (size_t)((col_cz + 1) * 3 + col_cx + 1) * col_stride;
                        const float c000 = coarse_vals[chb_0 + col00 + gy0];
                        const float c010 = coarse_vals[chb_0 + col00 + gy0 + 1u];
                        const float c100 = coarse_vals[chb_0 + col10 + gy0];
                        const float c110 = coarse_vals[chb_0 + col10 + gy0 + 1u];
                        const float c001 = coarse_vals[chb_0 + col01 + gy0];
                        const float c011 = coarse_vals[chb_0 + col01 + gy0 + 1u];
                        const float c101 = coarse_vals[chb_0 + col11 + gy0];
                        const float c111 = coarse_vals[chb_0 + col11 + gy0 + 1u];
                        const float cz00 = c000 + col_fz * (c001 - c000);
                        const float cz01 = c010 + col_fz * (c011 - c010);
                        const float cz10 = c100 + col_fz * (c101 - c100);
                        const float cz11 = c110 + col_fz * (c111 - c110);
                        const float cx0 = cz00 + col_fx * (cz10 - cz00);
                        const float cx1 = cz01 + col_fx * (cz11 - cz01);
                        cx0_arr_0[lane] = cx0;
                        step_arr_0[lane] = (cx1 - cx0) * 0.250000000f;
                    }
                    const __m256 v_cx0_0 = _mm256_load_ps(cx0_arr_0);
                    const __m256 v_step_0 = _mm256_load_ps(step_arr_0);
                    for (int32_t sub_y = 0; sub_y < 4; ++sub_y) {
                        const int32_t ly = cy * 4 + sub_y;
                        const int32_t by = gl_i32_add(base_y, ly);
                        const __m256i v_by = _mm256_set1_epi32(by);
                        const __m256 v_sy = _mm256_set1_ps((float)sub_y);
                        const __m256 v_ci_0 = GL_FMADD_PS(v_step_0, v_sy, v_cx0_0);
                        __m256 v_d = evalDensity_v8(v_bx, v_by, v_bz, v_ci_0, gl_perlin_padj_all, gl_perlin_origins);
                        if (sec_has_beard != 0) {
                            GL_ALIGNAS(32) float beard8[8];
                            for (int32_t bl = 0; bl < 8; ++bl) {
                                beard8[bl] = gl_cpu_eval_beardifier(gl_i32_add(origin_bx, lx_base + bl), by, bz, beard_items8, beard_count);
                            }
                            v_d = _mm256_add_ps(v_d, _mm256_load_ps(beard8));
                        }
                        const int solid_mask = _mm256_movemask_ps(_mm256_cmp_ps(v_d, _mm256_setzero_ps(), _CMP_GT_OQ));
                        uint8_t* GL_RESTRICT dst8 = sec_voxels + ((size_t)ly << 8) + ((size_t)lz << 4) + (size_t)lx_base;
                        if (solid_mask == 0xFF) {
                            for (int32_t bi = 0; bi < 8; ++bi) { dst8[bi] = 1u; }
                        } else if (use_aquifer != 0 && by >= deep_fluid_y) {
                            GL_ALIGNAS(32) float d8[8];
                            _mm256_store_ps(d8, v_d);
                            for (int32_t bi = 0; bi < 8; ++bi) {
                                dst8[bi] = ((solid_mask >> bi) & 1) ? 1u : gl_cpu_encode_aquifer_density(d8[bi]);
                            }
                        } else {
                            const uint8_t bg_code = (by < deep_fluid_y) ? 3u : ((by < sea_level && fluid_is_air == 0) ? 2u : 0u);
                            if (solid_mask == 0) {
                                for (int32_t bi = 0; bi < 8; ++bi) { dst8[bi] = bg_code; }
                            } else {
                                for (int32_t bi = 0; bi < 8; ++bi) { dst8[bi] = ((solid_mask >> bi) & 1) ? 1u : bg_code; }
                            }
                        }
                    }
                }
            }
        }
#else
        for (int32_t lz = 0; lz < 16; ++lz) {
            const int32_t bz = gl_i32_add(origin_bz, lz);
            const int32_t col_cz = lz / 8;
            const float col_fz = (float)(lz - col_cz * 8) * 0.125000000f;
            for (int32_t lx = 0; lx < 16; ++lx) {
                const int32_t bx = gl_i32_add(origin_bx, lx);
                const int32_t col_cx = lx / 8;
                const float col_fx = (float)(lx - col_cx * 8) * 0.125000000f;
                const uint32_t x_shift = (uint32_t)(lx << 1);
                const size_t col00 = (size_t)(col_cz * 3 + col_cx) * col_stride;
                const size_t col10 = (size_t)(col_cz * 3 + col_cx + 1) * col_stride;
                const size_t col01 = (size_t)((col_cz + 1) * 3 + col_cx) * col_stride;
                const size_t col11 = (size_t)((col_cz + 1) * 3 + col_cx + 1) * col_stride;
                for (int32_t cy = 0; cy < 4; ++cy) {
                    const size_t gy0 = (size_t)(base_cy + cy);
                    const size_t chb_0 = (size_t)0u * ch_stride;
                    const float c000_0 = coarse_vals[chb_0 + col00 + gy0];
                    const float c010_0 = coarse_vals[chb_0 + col00 + gy0 + 1u];
                    const float c100_0 = coarse_vals[chb_0 + col10 + gy0];
                    const float c110_0 = coarse_vals[chb_0 + col10 + gy0 + 1u];
                    const float c001_0 = coarse_vals[chb_0 + col01 + gy0];
                    const float c011_0 = coarse_vals[chb_0 + col01 + gy0 + 1u];
                    const float c101_0 = coarse_vals[chb_0 + col11 + gy0];
                    const float c111_0 = coarse_vals[chb_0 + col11 + gy0 + 1u];
                    const float cz00_0 = c000_0 + col_fz * (c001_0 - c000_0);
                    const float cz01_0 = c010_0 + col_fz * (c011_0 - c010_0);
                    const float cz10_0 = c100_0 + col_fz * (c101_0 - c100_0);
                    const float cz11_0 = c110_0 + col_fz * (c111_0 - c110_0);
                    const float cx0_0 = cz00_0 + col_fx * (cz10_0 - cz00_0);
                    const float cx1_0 = cz01_0 + col_fx * (cz11_0 - cz01_0);
                    const float step_0 = (cx1_0 - cx0_0) * 0.250000000f;
                    for (int32_t sub_y = 0; sub_y < 4; ++sub_y) {
                        const int32_t ly = cy * 4 + sub_y;
                        const int32_t by = gl_i32_add(base_y, ly);
                        const float ci_0 = cx0_0 + step_0 * (float)sub_y;
                        float d = (float)evalDensity(bx, by, bz, ci_0, gl_perlin_padj_all, gl_perlin_origins);
                        if (sec_has_beard != 0) {
                            d += gl_cpu_eval_beardifier(bx, by, bz, beard_items8, beard_count);
                        }
                        uint8_t code;
                        if (d > 0.0f) {
                            code = 1u;
                        } else if (by < deep_fluid_y) {
                            code = 3u;
                        } else if (use_aquifer != 0) {
                            code = gl_cpu_encode_aquifer_density(d);
                        } else if (by < sea_level && fluid_is_air == 0) {
                            code = 2u;
                        } else {
                            code = 0u;
                        }
                        sec_voxels[((size_t)ly << 8) + ((size_t)lz << 4) + (size_t)lx] = code;
                    }
                }
            }
        }
#endif
    }
    return 0;
}

int32_t GL_VANILLA_FN(gl_v_en_terrain_u8_chunk_beard)(
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint8_t* GL_RESTRICT out_voxels,
    const int32_t* GL_RESTRICT beard_items8,
    int32_t beard_count,
    const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins
) {
    return gl_cpu_terrain_u8_chunk_impl(
        origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y,
        default_fluid_is_air, out_voxels, beard_items8, beard_count, gl_perlin_padj_all, gl_perlin_origins);
}

int32_t GL_VANILLA_FN(gl_v_en_terrain_u8_chunk)(
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    int32_t section_count,
    int32_t sea_level,
    int32_t deep_fluid_y,
    int32_t default_fluid_is_air,
    uint8_t* GL_RESTRICT out_voxels,
    const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins
) {
    return gl_cpu_terrain_u8_chunk_impl(
        origin_bx, origin_by, origin_bz, section_count, sea_level, deep_fluid_y,
        default_fluid_is_air, out_voxels, NULL, 0, gl_perlin_padj_all, gl_perlin_origins);
}
