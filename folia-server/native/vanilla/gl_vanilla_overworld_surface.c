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

GL_NOINLINE GL_PURE float gl_perlin_3d(int32_t permOff, double x, double y, double z, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_1(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_2(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_3(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_4(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_5(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_6(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_7(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_8(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_9(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_10(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_11(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_12(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_13(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_14(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_15(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_16(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_17(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_18(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_19(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_20(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_21(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE GL_PURE float eval_root_0(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);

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

GL_NOINLINE GL_PURE float eval_root_1(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    double wc_15 = 0.0;
    double wc_16 = 0.0;
    double wc_17 = 0.0;
    double wc_18 = 0.0;
    double wc_19 = 0.0;
    double wc_20 = 0.0;
    float n_21 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    float cse_3 = 0.0f;
    float cse_4 = 0.0f;
    float cse_5 = 0.0f;
    float cse_6 = 0.0f;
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
    wc_15 = 0.0;
    wc_16 = 0.0;
    wc_17 = 0.0;
    wc_18 = 0.0;
    wc_19 = 0.0;
    wc_20 = 0.0;
    n_21 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.015625);
    wc_4 = (ny_1 * 0.015625);
    wc_5 = (nz_2 * 0.015625);
    wc_6 = (nx_0 * 0.015908232628398793);
    wc_7 = (ny_1 * 0.015908232628398793);
    wc_8 = (nz_2 * 0.015908232628398793);
    wc_9 = (nx_0 * 0.03125);
    wc_10 = (ny_1 * 0.03125);
    wc_11 = (nz_2 * 0.03125);
    wc_12 = (nx_0 * 0.031816465256797585);
    wc_13 = (ny_1 * 0.031816465256797585);
    wc_14 = (nz_2 * 0.031816465256797585);
    wc_15 = (nx_0 * 0.0625);
    wc_16 = (ny_1 * 0.0625);
    wc_17 = (nz_2 * 0.0625);
    wc_18 = (nx_0 * 0.06363293051359517);
    wc_19 = (ny_1 * 0.06363293051359517);
    wc_20 = (nz_2 * 0.06363293051359517);
    cse_1 = gl_perlin_3d(0, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(0)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(1)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(2)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(256, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(3)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(4)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(5)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(512, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(6)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(7)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(8)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(768, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(9)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(10)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(11)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(1024, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(12)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(13)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(14)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(1280, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(15)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(16)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(17)]), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = ((((((0.714285731f * cse_1) + (0.714285731f * cse_2)) + (0.357142866f * cse_3)) + (0.357142866f * cse_4)) + (0.178571433f * cse_5)) + (0.178571433f * cse_6));
    return n_21;
}

GL_NOINLINE GL_PURE float eval_root_2(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.25);
    wc_4 = (ny_1 * 0.25);
    wc_5 = (nz_2 * 0.25);
    wc_6 = (nx_0 * 0.2545317220543807);
    wc_7 = (ny_1 * 0.2545317220543807);
    wc_8 = (nz_2 * 0.2545317220543807);
    cse_1 = gl_perlin_3d(1536, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(18)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(19)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(20)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(1792, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(21)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(22)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(23)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((0.833333313f * cse_1) + (0.833333313f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_3(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    float n_27 = 0.0f;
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
    n_27 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    cse_7 = 0.00000000f;
    cse_8 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.0078125);
    wc_4 = (ny_1 * 0.0078125);
    wc_5 = (nz_2 * 0.0078125);
    wc_6 = (nx_0 * 0.007954116314199396);
    wc_7 = (ny_1 * 0.007954116314199396);
    wc_8 = (nz_2 * 0.007954116314199396);
    wc_9 = (nx_0 * 0.015625);
    wc_10 = (ny_1 * 0.015625);
    wc_11 = (nz_2 * 0.015625);
    wc_12 = (nx_0 * 0.015908232628398793);
    wc_13 = (ny_1 * 0.015908232628398793);
    wc_14 = (nz_2 * 0.015908232628398793);
    wc_15 = (nx_0 * 0.03125);
    wc_16 = (ny_1 * 0.03125);
    wc_17 = (nz_2 * 0.03125);
    wc_18 = (nx_0 * 0.031816465256797585);
    wc_19 = (ny_1 * 0.031816465256797585);
    wc_20 = (nz_2 * 0.031816465256797585);
    wc_21 = (nx_0 * 0.0625);
    wc_22 = (ny_1 * 0.0625);
    wc_23 = (nz_2 * 0.0625);
    wc_24 = (nx_0 * 0.06363293051359517);
    wc_25 = (ny_1 * 0.06363293051359517);
    wc_26 = (nz_2 * 0.06363293051359517);
    cse_1 = gl_perlin_3d(2048, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(24)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(25)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(26)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(2304, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(27)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(28)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(29)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(2560, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(30)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(31)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(32)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(2816, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(33)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(34)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(35)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(3072, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(36)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(37)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(38)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(3328, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(39)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(40)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(41)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d(3584, (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(42)]), (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(43)]), (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(44)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d(3840, (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(45)]), (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(46)]), (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(47)]), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = ((((((((0.711111128f * cse_1) + (0.711111128f * cse_2)) + (0.355555564f * cse_3)) + (0.355555564f * cse_4)) + (0.177777782f * cse_5)) + (0.177777782f * cse_6)) + (0.0888888910f * cse_7)) + (0.0888888910f * cse_8));
    return n_27;
}

GL_NOINLINE GL_PURE float eval_root_4(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    float n_27 = 0.0f;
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
    n_27 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    cse_7 = 0.00000000f;
    cse_8 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.0625);
    wc_4 = (ny_1 * 0.0625);
    wc_5 = (nz_2 * 0.0625);
    wc_6 = (nx_0 * 0.06363293051359517);
    wc_7 = (ny_1 * 0.06363293051359517);
    wc_8 = (nz_2 * 0.06363293051359517);
    wc_9 = (nx_0 * 0.125);
    wc_10 = (ny_1 * 0.125);
    wc_11 = (nz_2 * 0.125);
    wc_12 = (nx_0 * 0.12726586102719034);
    wc_13 = (ny_1 * 0.12726586102719034);
    wc_14 = (nz_2 * 0.12726586102719034);
    wc_15 = (nx_0 * 0.25);
    wc_16 = (ny_1 * 0.25);
    wc_17 = (nz_2 * 0.25);
    wc_18 = (nx_0 * 0.2545317220543807);
    wc_19 = (ny_1 * 0.2545317220543807);
    wc_20 = (nz_2 * 0.2545317220543807);
    wc_21 = (nx_0 * 0.5);
    wc_22 = (ny_1 * 0.5);
    wc_23 = (nz_2 * 0.5);
    wc_24 = (nx_0 * 0.5090634441087614);
    wc_25 = (ny_1 * 0.5090634441087614);
    wc_26 = (nz_2 * 0.5090634441087614);
    cse_1 = gl_perlin_3d(4096, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(48)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(49)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(50)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(4352, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(51)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(52)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(53)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(4608, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(54)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(55)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(56)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(4864, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(57)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(58)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(59)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(5120, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(60)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(61)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(62)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(5376, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(63)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(64)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(65)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d(5632, (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(66)]), (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(67)]), (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(68)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d(5888, (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(69)]), (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(70)]), (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(71)]), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = ((((((((0.711111128f * cse_1) + (0.711111128f * cse_2)) + (0.355555564f * cse_3)) + (0.355555564f * cse_4)) + (0.177777782f * cse_5)) + (0.177777782f * cse_6)) + (0.0888888910f * cse_7)) + (0.0888888910f * cse_8));
    return n_27;
}

GL_NOINLINE GL_PURE float eval_root_5(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    float n_27 = 0.0f;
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
    n_27 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    cse_7 = 0.00000000f;
    cse_8 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.015625);
    wc_4 = (ny_1 * 0.015625);
    wc_5 = (nz_2 * 0.015625);
    wc_6 = (nx_0 * 0.015908232628398793);
    wc_7 = (ny_1 * 0.015908232628398793);
    wc_8 = (nz_2 * 0.015908232628398793);
    wc_9 = (nx_0 * 0.03125);
    wc_10 = (ny_1 * 0.03125);
    wc_11 = (nz_2 * 0.03125);
    wc_12 = (nx_0 * 0.031816465256797585);
    wc_13 = (ny_1 * 0.031816465256797585);
    wc_14 = (nz_2 * 0.031816465256797585);
    wc_15 = (nx_0 * 0.0625);
    wc_16 = (ny_1 * 0.0625);
    wc_17 = (nz_2 * 0.0625);
    wc_18 = (nx_0 * 0.06363293051359517);
    wc_19 = (ny_1 * 0.06363293051359517);
    wc_20 = (nz_2 * 0.06363293051359517);
    wc_21 = (nx_0 * 0.125);
    wc_22 = (ny_1 * 0.125);
    wc_23 = (nz_2 * 0.125);
    wc_24 = (nx_0 * 0.12726586102719034);
    wc_25 = (ny_1 * 0.12726586102719034);
    wc_26 = (nz_2 * 0.12726586102719034);
    cse_1 = gl_perlin_3d(6144, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(72)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(73)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(74)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(6400, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(75)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(76)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(77)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(6656, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(78)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(79)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(80)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(6912, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(81)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(82)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(83)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(7168, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(84)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(85)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(86)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(7424, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(87)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(88)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(89)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d(7680, (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(90)]), (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(91)]), (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(92)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d(7936, (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(93)]), (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(94)]), (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(95)]), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = ((((((((0.711111128f * cse_1) + (0.711111128f * cse_2)) + (0.355555564f * cse_3)) + (0.355555564f * cse_4)) + (0.177777782f * cse_5)) + (0.177777782f * cse_6)) + (0.0888888910f * cse_7)) + (0.0888888910f * cse_8));
    return n_27;
}

GL_NOINLINE GL_PURE float eval_root_6(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    float n_27 = 0.0f;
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
    n_27 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    cse_7 = 0.00000000f;
    cse_8 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.001953125);
    wc_4 = (ny_1 * 0.001953125);
    wc_5 = (nz_2 * 0.001953125);
    wc_6 = (nx_0 * 0.001988529078549849);
    wc_7 = (ny_1 * 0.001988529078549849);
    wc_8 = (nz_2 * 0.001988529078549849);
    wc_9 = (nx_0 * 0.00390625);
    wc_10 = (ny_1 * 0.00390625);
    wc_11 = (nz_2 * 0.00390625);
    wc_12 = (nx_0 * 0.003977058157099698);
    wc_13 = (ny_1 * 0.003977058157099698);
    wc_14 = (nz_2 * 0.003977058157099698);
    wc_15 = (nx_0 * 0.0078125);
    wc_16 = (ny_1 * 0.0078125);
    wc_17 = (nz_2 * 0.0078125);
    wc_18 = (nx_0 * 0.007954116314199396);
    wc_19 = (ny_1 * 0.007954116314199396);
    wc_20 = (nz_2 * 0.007954116314199396);
    wc_21 = (nx_0 * 0.015625);
    wc_22 = (ny_1 * 0.015625);
    wc_23 = (nz_2 * 0.015625);
    wc_24 = (nx_0 * 0.015908232628398793);
    wc_25 = (ny_1 * 0.015908232628398793);
    wc_26 = (nz_2 * 0.015908232628398793);
    cse_1 = gl_perlin_3d(8192, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(96)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(97)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(98)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(8448, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(99)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(100)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(101)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(8704, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(102)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(103)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(104)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(8960, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(105)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(106)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(107)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(9216, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(108)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(109)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(110)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(9472, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(111)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(112)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(113)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d(9728, (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(114)]), (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(115)]), (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(116)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d(9984, (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(117)]), (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(118)]), (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(119)]), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = ((((((((0.711111128f * cse_1) + (0.711111128f * cse_2)) + (0.355555564f * cse_3)) + (0.355555564f * cse_4)) + (0.177777782f * cse_5)) + (0.177777782f * cse_6)) + (0.0888888910f * cse_7)) + (0.0888888910f * cse_8));
    return n_27;
}

GL_NOINLINE GL_PURE float eval_root_7(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    float n_27 = 0.0f;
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
    n_27 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    cse_7 = 0.00000000f;
    cse_8 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.00390625);
    wc_4 = (ny_1 * 0.00390625);
    wc_5 = (nz_2 * 0.00390625);
    wc_6 = (nx_0 * 0.003977058157099698);
    wc_7 = (ny_1 * 0.003977058157099698);
    wc_8 = (nz_2 * 0.003977058157099698);
    wc_9 = (nx_0 * 0.0078125);
    wc_10 = (ny_1 * 0.0078125);
    wc_11 = (nz_2 * 0.0078125);
    wc_12 = (nx_0 * 0.007954116314199396);
    wc_13 = (ny_1 * 0.007954116314199396);
    wc_14 = (nz_2 * 0.007954116314199396);
    wc_15 = (nx_0 * 0.015625);
    wc_16 = (ny_1 * 0.015625);
    wc_17 = (nz_2 * 0.015625);
    wc_18 = (nx_0 * 0.015908232628398793);
    wc_19 = (ny_1 * 0.015908232628398793);
    wc_20 = (nz_2 * 0.015908232628398793);
    wc_21 = (nx_0 * 0.03125);
    wc_22 = (ny_1 * 0.03125);
    wc_23 = (nz_2 * 0.03125);
    wc_24 = (nx_0 * 0.031816465256797585);
    wc_25 = (ny_1 * 0.031816465256797585);
    wc_26 = (nz_2 * 0.031816465256797585);
    cse_1 = gl_perlin_3d(10240, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(120)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(121)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(122)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(10496, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(123)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(124)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(125)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(10752, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(126)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(127)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(128)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(11008, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(129)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(130)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(131)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(11264, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(132)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(133)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(134)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(11520, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(135)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(136)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(137)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d(11776, (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(138)]), (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(139)]), (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(140)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d(12032, (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(141)]), (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(142)]), (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(143)]), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = ((((((((0.711111128f * cse_1) + (0.711111128f * cse_2)) + (0.355555564f * cse_3)) + (0.355555564f * cse_4)) + (0.177777782f * cse_5)) + (0.177777782f * cse_6)) + (0.0888888910f * cse_7)) + (0.0888888910f * cse_8));
    return n_27;
}

GL_NOINLINE GL_PURE float eval_root_8(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    float cse_3 = 0.0f;
    float cse_4 = 0.0f;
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
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.03125);
    wc_4 = (ny_1 * 0.03125);
    wc_5 = (nz_2 * 0.03125);
    wc_6 = (nx_0 * 0.031816465256797585);
    wc_7 = (ny_1 * 0.031816465256797585);
    wc_8 = (nz_2 * 0.031816465256797585);
    wc_9 = (nx_0 * 0.125);
    wc_10 = (ny_1 * 0.125);
    wc_11 = (nz_2 * 0.125);
    wc_12 = (nx_0 * 0.12726586102719034);
    wc_13 = (ny_1 * 0.12726586102719034);
    wc_14 = (nz_2 * 0.12726586102719034);
    cse_1 = gl_perlin_3d(12288, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(144)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(145)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(146)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(12544, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(147)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(148)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(149)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(12800, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(150)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(151)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(152)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(13056, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(153)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(154)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(155)]), gl_perlin_padj_all, gl_perlin_origins);
    n_15 = ((((0.714285731f * cse_1) + (0.714285731f * cse_2)) + (0.178571433f * cse_3)) + (0.178571433f * cse_4));
    return n_15;
}

GL_NOINLINE GL_PURE float eval_root_9(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.125);
    wc_4 = (ny_1 * 0.125);
    wc_5 = (nz_2 * 0.125);
    wc_6 = (nx_0 * 0.12726586102719034);
    wc_7 = (ny_1 * 0.12726586102719034);
    wc_8 = (nz_2 * 0.12726586102719034);
    cse_1 = gl_perlin_3d(13312, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(156)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(157)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(158)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(13568, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(159)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(160)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(161)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((2.50000000f * cse_1) + (2.50000000f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_10(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = (((double)(bx)) * 1.5);
    ny_1 = (((double)(by)) * 1.5);
    nz_2 = (((double)(bz)) * 1.5);
    wc_3 = (nx_0 * 0.00390625);
    wc_4 = (ny_1 * 0.00390625);
    wc_5 = (nz_2 * 0.00390625);
    wc_6 = (nx_0 * 0.003977058157099698);
    wc_7 = (ny_1 * 0.003977058157099698);
    wc_8 = (nz_2 * 0.003977058157099698);
    cse_1 = gl_perlin_3d(13824, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(162)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(163)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(164)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(14080, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(165)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(166)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(167)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((0.833333313f * cse_1) + (0.833333313f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_11(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = (((double)(bx)) * 4.0);
    ny_1 = (((double)(by)) * 4.0);
    nz_2 = (((double)(bz)) * 4.0);
    wc_3 = (nx_0 * 0.0078125);
    wc_4 = (ny_1 * 0.0078125);
    wc_5 = (nz_2 * 0.0078125);
    wc_6 = (nx_0 * 0.007954116314199396);
    wc_7 = (ny_1 * 0.007954116314199396);
    wc_8 = (nz_2 * 0.007954116314199396);
    cse_1 = gl_perlin_3d(14336, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(168)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(169)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(170)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(14592, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(171)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(172)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(173)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((0.833333313f * cse_1) + (0.833333313f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_12(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = (((double)(bx)) * 4.0);
    ny_1 = (((double)(by)) * 4.0);
    nz_2 = (((double)(bz)) * 4.0);
    wc_3 = (nx_0 * 0.0078125);
    wc_4 = (ny_1 * 0.0078125);
    wc_5 = (nz_2 * 0.0078125);
    wc_6 = (nx_0 * 0.007954116314199396);
    wc_7 = (ny_1 * 0.007954116314199396);
    wc_8 = (nz_2 * 0.007954116314199396);
    cse_1 = gl_perlin_3d(14848, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(174)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(175)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(176)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(15104, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(177)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(178)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(179)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((0.833333313f * cse_1) + (0.833333313f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_13(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.03125);
    wc_4 = (ny_1 * 0.03125);
    wc_5 = (nz_2 * 0.03125);
    wc_6 = (nx_0 * 0.031816465256797585);
    wc_7 = (ny_1 * 0.031816465256797585);
    wc_8 = (nz_2 * 0.031816465256797585);
    cse_1 = gl_perlin_3d(15360, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(180)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(181)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(182)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(15616, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(183)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(184)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(185)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((0.833333313f * cse_1) + (0.833333313f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_14(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    double wc_15 = 0.0;
    double wc_16 = 0.0;
    double wc_17 = 0.0;
    double wc_18 = 0.0;
    double wc_19 = 0.0;
    double wc_20 = 0.0;
    float n_21 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    float cse_3 = 0.0f;
    float cse_4 = 0.0f;
    float cse_5 = 0.0f;
    float cse_6 = 0.0f;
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
    wc_15 = 0.0;
    wc_16 = 0.0;
    wc_17 = 0.0;
    wc_18 = 0.0;
    wc_19 = 0.0;
    wc_20 = 0.0;
    n_21 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.015625);
    wc_4 = (ny_1 * 0.015625);
    wc_5 = (nz_2 * 0.015625);
    wc_6 = (nx_0 * 0.015908232628398793);
    wc_7 = (ny_1 * 0.015908232628398793);
    wc_8 = (nz_2 * 0.015908232628398793);
    wc_9 = (nx_0 * 0.03125);
    wc_10 = (ny_1 * 0.03125);
    wc_11 = (nz_2 * 0.03125);
    wc_12 = (nx_0 * 0.031816465256797585);
    wc_13 = (ny_1 * 0.031816465256797585);
    wc_14 = (nz_2 * 0.031816465256797585);
    wc_15 = (nx_0 * 0.125);
    wc_16 = (ny_1 * 0.125);
    wc_17 = (nz_2 * 0.125);
    wc_18 = (nx_0 * 0.12726586102719034);
    wc_19 = (ny_1 * 0.12726586102719034);
    wc_20 = (nz_2 * 0.12726586102719034);
    cse_1 = gl_perlin_3d(15872, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(186)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(187)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(188)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(16128, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(189)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(190)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(191)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(16384, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(192)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(193)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(194)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(16640, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(195)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(196)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(197)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(16896, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(198)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(199)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(200)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(17152, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(201)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(202)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(203)]), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = ((((((0.711111128f * cse_1) + (0.711111128f * cse_2)) + (0.355555564f * cse_3)) + (0.355555564f * cse_4)) + (0.0888888910f * cse_5)) + (0.0888888910f * cse_6));
    return n_21;
}

GL_NOINLINE GL_PURE float eval_root_15(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.00390625);
    wc_4 = (ny_1 * 0.00390625);
    wc_5 = (nz_2 * 0.00390625);
    wc_6 = (nx_0 * 0.003977058157099698);
    wc_7 = (ny_1 * 0.003977058157099698);
    wc_8 = (nz_2 * 0.003977058157099698);
    cse_1 = gl_perlin_3d(17408, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(204)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(205)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(206)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(17664, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(207)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(208)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(209)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((0.833333313f * cse_1) + (0.833333313f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_16(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    double wc_15 = 0.0;
    double wc_16 = 0.0;
    double wc_17 = 0.0;
    double wc_18 = 0.0;
    double wc_19 = 0.0;
    double wc_20 = 0.0;
    float n_21 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    float cse_3 = 0.0f;
    float cse_4 = 0.0f;
    float cse_5 = 0.0f;
    float cse_6 = 0.0f;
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
    wc_15 = 0.0;
    wc_16 = 0.0;
    wc_17 = 0.0;
    wc_18 = 0.0;
    wc_19 = 0.0;
    wc_20 = 0.0;
    n_21 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.015625);
    wc_4 = (ny_1 * 0.015625);
    wc_5 = (nz_2 * 0.015625);
    wc_6 = (nx_0 * 0.015908232628398793);
    wc_7 = (ny_1 * 0.015908232628398793);
    wc_8 = (nz_2 * 0.015908232628398793);
    wc_9 = (nx_0 * 0.03125);
    wc_10 = (ny_1 * 0.03125);
    wc_11 = (nz_2 * 0.03125);
    wc_12 = (nx_0 * 0.031816465256797585);
    wc_13 = (ny_1 * 0.031816465256797585);
    wc_14 = (nz_2 * 0.031816465256797585);
    wc_15 = (nx_0 * 0.0625);
    wc_16 = (ny_1 * 0.0625);
    wc_17 = (nz_2 * 0.0625);
    wc_18 = (nx_0 * 0.06363293051359517);
    wc_19 = (ny_1 * 0.06363293051359517);
    wc_20 = (nz_2 * 0.06363293051359517);
    cse_1 = gl_perlin_3d(17920, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(210)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(211)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(212)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(18176, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(213)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(214)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(215)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(18432, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(216)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(217)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(218)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(18688, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(219)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(220)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(221)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(18944, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(222)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(223)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(224)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(19200, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(225)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(226)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(227)]), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = ((((((0.714285731f * cse_1) + (0.714285731f * cse_2)) + (0.357142866f * cse_3)) + (0.357142866f * cse_4)) + (0.178571433f * cse_5)) + (0.178571433f * cse_6));
    return n_21;
}

GL_NOINLINE GL_PURE float eval_root_17(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    float n_27 = 0.0f;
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
    n_27 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    cse_7 = 0.00000000f;
    cse_8 = 0.00000000f;
    nx_0 = (((double)(bx)) * 0.2);
    ny_1 = (((double)(by)) * 0.2);
    nz_2 = (((double)(bz)) * 0.2);
    wc_3 = (nx_0 * 0.25);
    wc_4 = (ny_1 * 0.25);
    wc_5 = (nz_2 * 0.25);
    wc_6 = (nx_0 * 0.2545317220543807);
    wc_7 = (ny_1 * 0.2545317220543807);
    wc_8 = (nz_2 * 0.2545317220543807);
    wc_9 = (nx_0 * 0.5);
    wc_10 = (ny_1 * 0.5);
    wc_11 = (nz_2 * 0.5);
    wc_12 = (nx_0 * 0.5090634441087614);
    wc_13 = (ny_1 * 0.5090634441087614);
    wc_14 = (nz_2 * 0.5090634441087614);
    wc_15 = nx_0;
    wc_16 = ny_1;
    wc_17 = nz_2;
    wc_18 = (nx_0 * 1.0181268882175227);
    wc_19 = (ny_1 * 1.0181268882175227);
    wc_20 = (nz_2 * 1.0181268882175227);
    wc_21 = (nx_0 * 2.0);
    wc_22 = (ny_1 * 2.0);
    wc_23 = (nz_2 * 2.0);
    wc_24 = (nx_0 * 2.0362537764350455);
    wc_25 = (ny_1 * 2.0362537764350455);
    wc_26 = (nz_2 * 2.0362537764350455);
    cse_1 = gl_perlin_3d(19456, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(228)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(229)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(230)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(19712, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(231)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(232)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(233)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(19968, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(234)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(235)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(236)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(20224, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(237)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(238)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(239)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(20480, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(240)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(241)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(242)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(20736, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(243)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(244)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(245)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d(20992, (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(246)]), (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(247)]), (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(248)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d(21248, (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(249)]), (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(250)]), (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(251)]), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = ((((((((0.711111128f * cse_1) + (0.711111128f * cse_2)) + (0.355555564f * cse_3)) + (0.355555564f * cse_4)) + (0.177777782f * cse_5)) + (0.177777782f * cse_6)) + (0.0888888910f * cse_7)) + (0.0888888910f * cse_8));
    return n_27;
}

GL_NOINLINE GL_PURE float eval_root_18(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = (((double)(bx)) * 0.75);
    ny_1 = (((double)(by)) * 0.75);
    nz_2 = (((double)(bz)) * 0.75);
    wc_3 = (nx_0 * 0.00390625);
    wc_4 = (ny_1 * 0.00390625);
    wc_5 = (nz_2 * 0.00390625);
    wc_6 = (nx_0 * 0.003977058157099698);
    wc_7 = (ny_1 * 0.003977058157099698);
    wc_8 = (nz_2 * 0.003977058157099698);
    cse_1 = gl_perlin_3d(21504, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(252)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(253)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(254)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(21760, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(255)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(256)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(257)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((0.833333313f * cse_1) + (0.833333313f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_19(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    double wc_15 = 0.0;
    double wc_16 = 0.0;
    double wc_17 = 0.0;
    double wc_18 = 0.0;
    double wc_19 = 0.0;
    double wc_20 = 0.0;
    float n_21 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    float cse_3 = 0.0f;
    float cse_4 = 0.0f;
    float cse_5 = 0.0f;
    float cse_6 = 0.0f;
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
    wc_15 = 0.0;
    wc_16 = 0.0;
    wc_17 = 0.0;
    wc_18 = 0.0;
    wc_19 = 0.0;
    wc_20 = 0.0;
    n_21 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.015625);
    wc_4 = (ny_1 * 0.015625);
    wc_5 = (nz_2 * 0.015625);
    wc_6 = (nx_0 * 0.015908232628398793);
    wc_7 = (ny_1 * 0.015908232628398793);
    wc_8 = (nz_2 * 0.015908232628398793);
    wc_9 = (nx_0 * 0.03125);
    wc_10 = (ny_1 * 0.03125);
    wc_11 = (nz_2 * 0.03125);
    wc_12 = (nx_0 * 0.031816465256797585);
    wc_13 = (ny_1 * 0.031816465256797585);
    wc_14 = (nz_2 * 0.031816465256797585);
    wc_15 = (nx_0 * 0.0625);
    wc_16 = (ny_1 * 0.0625);
    wc_17 = (nz_2 * 0.0625);
    wc_18 = (nx_0 * 0.06363293051359517);
    wc_19 = (ny_1 * 0.06363293051359517);
    wc_20 = (nz_2 * 0.06363293051359517);
    cse_1 = gl_perlin_3d(22016, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(258)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(259)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(260)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(22272, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(261)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(262)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(263)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(22528, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(264)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(265)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(266)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(22784, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(267)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(268)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(269)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(23040, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(270)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(271)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(272)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(23296, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(273)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(274)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(275)]), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = ((((((0.714285731f * cse_1) + (0.714285731f * cse_2)) + (0.357142866f * cse_3)) + (0.357142866f * cse_4)) + (0.178571433f * cse_5)) + (0.178571433f * cse_6));
    return n_21;
}

GL_NOINLINE GL_PURE float eval_root_20(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    float n_27 = 0.0f;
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
    n_27 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    cse_7 = 0.00000000f;
    cse_8 = 0.00000000f;
    nx_0 = (((double)(bx)) * 1.28);
    ny_1 = (((double)(by)) * 1.28);
    nz_2 = (((double)(bz)) * 1.28);
    wc_3 = (nx_0 * 0.015625);
    wc_4 = (ny_1 * 0.015625);
    wc_5 = (nz_2 * 0.015625);
    wc_6 = (nx_0 * 0.015908232628398793);
    wc_7 = (ny_1 * 0.015908232628398793);
    wc_8 = (nz_2 * 0.015908232628398793);
    wc_9 = (nx_0 * 0.03125);
    wc_10 = (ny_1 * 0.03125);
    wc_11 = (nz_2 * 0.03125);
    wc_12 = (nx_0 * 0.031816465256797585);
    wc_13 = (ny_1 * 0.031816465256797585);
    wc_14 = (nz_2 * 0.031816465256797585);
    wc_15 = (nx_0 * 0.0625);
    wc_16 = (ny_1 * 0.0625);
    wc_17 = (nz_2 * 0.0625);
    wc_18 = (nx_0 * 0.06363293051359517);
    wc_19 = (ny_1 * 0.06363293051359517);
    wc_20 = (nz_2 * 0.06363293051359517);
    wc_21 = (nx_0 * 0.125);
    wc_22 = (ny_1 * 0.125);
    wc_23 = (nz_2 * 0.125);
    wc_24 = (nx_0 * 0.12726586102719034);
    wc_25 = (ny_1 * 0.12726586102719034);
    wc_26 = (nz_2 * 0.12726586102719034);
    cse_1 = gl_perlin_3d(23552, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(276)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(277)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(278)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(23808, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(279)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(280)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(281)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(24064, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(282)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(283)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(284)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(24320, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(285)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(286)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(287)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(24576, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(288)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(289)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(290)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(24832, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(291)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(292)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(293)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d(25088, (((((wc_21 >= -1.6777215999999998E7) && (wc_21 < 1.6777215999999998E7))) ? (wc_21) : ((wc_21 - (floor(((wc_21 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(294)]), (((((wc_22 >= -1.6777215999999998E7) && (wc_22 < 1.6777215999999998E7))) ? (wc_22) : ((wc_22 - (floor(((wc_22 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(295)]), (((((wc_23 >= -1.6777215999999998E7) && (wc_23 < 1.6777215999999998E7))) ? (wc_23) : ((wc_23 - (floor(((wc_23 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(296)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d(25344, (((((wc_24 >= -1.6777215999999998E7) && (wc_24 < 1.6777215999999998E7))) ? (wc_24) : ((wc_24 - (floor(((wc_24 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(297)]), (((((wc_25 >= -1.6777215999999998E7) && (wc_25 < 1.6777215999999998E7))) ? (wc_25) : ((wc_25 - (floor(((wc_25 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(298)]), (((((wc_26 >= -1.6777215999999998E7) && (wc_26 < 1.6777215999999998E7))) ? (wc_26) : ((wc_26 - (floor(((wc_26 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(299)]), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = ((((((((0.711111128f * cse_1) + (0.711111128f * cse_2)) + (0.355555564f * cse_3)) + (0.355555564f * cse_4)) + (0.177777782f * cse_5)) + (0.177777782f * cse_6)) + (0.0888888910f * cse_7)) + (0.0888888910f * cse_8));
    return n_27;
}

GL_NOINLINE GL_PURE float eval_root_21(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    double nx_0 = 0.0;
    double ny_1 = 0.0;
    double nz_2 = 0.0;
    double wc_3 = 0.0;
    double wc_4 = 0.0;
    double wc_5 = 0.0;
    double wc_6 = 0.0;
    double wc_7 = 0.0;
    double wc_8 = 0.0;
    float n_9 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    nx_0 = 0.0;
    ny_1 = 0.0;
    nz_2 = 0.0;
    wc_3 = 0.0;
    wc_4 = 0.0;
    wc_5 = 0.0;
    wc_6 = 0.0;
    wc_7 = 0.0;
    wc_8 = 0.0;
    n_9 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    nx_0 = (((double)(bx)) * 1.17);
    ny_1 = (((double)(by)) * 1.17);
    nz_2 = (((double)(bz)) * 1.17);
    wc_3 = (nx_0 * 0.125);
    wc_4 = (ny_1 * 0.125);
    wc_5 = (nz_2 * 0.125);
    wc_6 = (nx_0 * 0.12726586102719034);
    wc_7 = (ny_1 * 0.12726586102719034);
    wc_8 = (nz_2 * 0.12726586102719034);
    cse_1 = gl_perlin_3d(25600, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(300)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(301)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(302)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(25856, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(303)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(304)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(305)]), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = ((0.833333313f * cse_1) + (0.833333313f * cse_2));
    return n_9;
}

GL_NOINLINE GL_PURE float eval_root_0(int32_t bx, int32_t by, int32_t bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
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
    double wc_15 = 0.0;
    double wc_16 = 0.0;
    double wc_17 = 0.0;
    double wc_18 = 0.0;
    double wc_19 = 0.0;
    double wc_20 = 0.0;
    float n_21 = 0.0f;
    float cse_1 = 0.0f;
    float cse_2 = 0.0f;
    float cse_3 = 0.0f;
    float cse_4 = 0.0f;
    float cse_5 = 0.0f;
    float cse_6 = 0.0f;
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
    wc_15 = 0.0;
    wc_16 = 0.0;
    wc_17 = 0.0;
    wc_18 = 0.0;
    wc_19 = 0.0;
    wc_20 = 0.0;
    n_21 = 0.00000000f;
    cse_1 = 0.00000000f;
    cse_2 = 0.00000000f;
    cse_3 = 0.00000000f;
    cse_4 = 0.00000000f;
    cse_5 = 0.00000000f;
    cse_6 = 0.00000000f;
    nx_0 = ((double)(bx));
    ny_1 = ((double)(by));
    nz_2 = ((double)(bz));
    wc_3 = (nx_0 * 0.015625);
    wc_4 = (ny_1 * 0.015625);
    wc_5 = (nz_2 * 0.015625);
    wc_6 = (nx_0 * 0.015908232628398793);
    wc_7 = (ny_1 * 0.015908232628398793);
    wc_8 = (nz_2 * 0.015908232628398793);
    wc_9 = (nx_0 * 0.03125);
    wc_10 = (ny_1 * 0.03125);
    wc_11 = (nz_2 * 0.03125);
    wc_12 = (nx_0 * 0.031816465256797585);
    wc_13 = (ny_1 * 0.031816465256797585);
    wc_14 = (nz_2 * 0.031816465256797585);
    wc_15 = (nx_0 * 0.0625);
    wc_16 = (ny_1 * 0.0625);
    wc_17 = (nz_2 * 0.0625);
    wc_18 = (nx_0 * 0.06363293051359517);
    wc_19 = (ny_1 * 0.06363293051359517);
    wc_20 = (nz_2 * 0.06363293051359517);
    cse_1 = gl_perlin_3d(0, (((((wc_3 >= -1.6777215999999998E7) && (wc_3 < 1.6777215999999998E7))) ? (wc_3) : ((wc_3 - (floor(((wc_3 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(0)]), (((((wc_4 >= -1.6777215999999998E7) && (wc_4 < 1.6777215999999998E7))) ? (wc_4) : ((wc_4 - (floor(((wc_4 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(1)]), (((((wc_5 >= -1.6777215999999998E7) && (wc_5 < 1.6777215999999998E7))) ? (wc_5) : ((wc_5 - (floor(((wc_5 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(2)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d(256, (((((wc_6 >= -1.6777215999999998E7) && (wc_6 < 1.6777215999999998E7))) ? (wc_6) : ((wc_6 - (floor(((wc_6 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(3)]), (((((wc_7 >= -1.6777215999999998E7) && (wc_7 < 1.6777215999999998E7))) ? (wc_7) : ((wc_7 - (floor(((wc_7 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(4)]), (((((wc_8 >= -1.6777215999999998E7) && (wc_8 < 1.6777215999999998E7))) ? (wc_8) : ((wc_8 - (floor(((wc_8 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(5)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d(512, (((((wc_9 >= -1.6777215999999998E7) && (wc_9 < 1.6777215999999998E7))) ? (wc_9) : ((wc_9 - (floor(((wc_9 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(6)]), (((((wc_10 >= -1.6777215999999998E7) && (wc_10 < 1.6777215999999998E7))) ? (wc_10) : ((wc_10 - (floor(((wc_10 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(7)]), (((((wc_11 >= -1.6777215999999998E7) && (wc_11 < 1.6777215999999998E7))) ? (wc_11) : ((wc_11 - (floor(((wc_11 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(8)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d(768, (((((wc_12 >= -1.6777215999999998E7) && (wc_12 < 1.6777215999999998E7))) ? (wc_12) : ((wc_12 - (floor(((wc_12 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(9)]), (((((wc_13 >= -1.6777215999999998E7) && (wc_13 < 1.6777215999999998E7))) ? (wc_13) : ((wc_13 - (floor(((wc_13 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(10)]), (((((wc_14 >= -1.6777215999999998E7) && (wc_14 < 1.6777215999999998E7))) ? (wc_14) : ((wc_14 - (floor(((wc_14 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(11)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d(1024, (((((wc_15 >= -1.6777215999999998E7) && (wc_15 < 1.6777215999999998E7))) ? (wc_15) : ((wc_15 - (floor(((wc_15 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(12)]), (((((wc_16 >= -1.6777215999999998E7) && (wc_16 < 1.6777215999999998E7))) ? (wc_16) : ((wc_16 - (floor(((wc_16 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(13)]), (((((wc_17 >= -1.6777215999999998E7) && (wc_17 < 1.6777215999999998E7))) ? (wc_17) : ((wc_17 - (floor(((wc_17 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(14)]), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d(1280, (((((wc_18 >= -1.6777215999999998E7) && (wc_18 < 1.6777215999999998E7))) ? (wc_18) : ((wc_18 - (floor(((wc_18 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(15)]), (((((wc_19 >= -1.6777215999999998E7) && (wc_19 < 1.6777215999999998E7))) ? (wc_19) : ((wc_19 - (floor(((wc_19 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(16)]), (((((wc_20 >= -1.6777215999999998E7) && (wc_20 < 1.6777215999999998E7))) ? (wc_20) : ((wc_20 - (floor(((wc_20 / 3.3554432E7) + 0.5)) * 3.3554432E7)))) + gl_perlin_origins[(size_t)(17)]), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = ((((((0.714285731f * cse_1) + (0.714285731f * cse_2)) + (0.357142866f * cse_3)) + (0.357142866f * cse_4)) + (0.178571433f * cse_5)) + (0.178571433f * cse_6));
    return n_21;
}

#if defined(GL_HAS_VEC8)
GL_NOINLINE __m256 gl_perlin_3d_v8(__m256i permOff, gl_f64x8 x, gl_f64x8 y, gl_f64x8 z, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_1_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_2_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_3_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_4_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_5_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_6_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_7_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_8_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_9_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_10_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_11_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_12_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_13_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_14_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_15_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_16_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_17_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_18_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_19_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_20_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_21_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);
GL_NOINLINE __m256 eval_root_0_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins);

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

GL_NOINLINE __m256 eval_root_1_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    __m256 n_21 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    n_21 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0625));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0625));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0625));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.06363293051359517));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.06363293051359517));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.06363293051359517));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(0), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[0])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[1])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[2])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(256), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[3])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[4])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[5])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(512), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[6])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[7])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[8])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(768), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[9])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[10])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[11])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(1024), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[12])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[13])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[14])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(1280), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[15])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[16])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[17])), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.357142866f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.357142866f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_6));
    return n_21;
}

GL_NOINLINE __m256 eval_root_2_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.25));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.25));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.25));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.2545317220543807));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.2545317220543807));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.2545317220543807));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(1536), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[18])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[19])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[20])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(1792), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[21])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[22])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[23])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_3_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    gl_f64x8 wc_21 = gl_f64x8_zero();
    gl_f64x8 wc_22 = gl_f64x8_zero();
    gl_f64x8 wc_23 = gl_f64x8_zero();
    gl_f64x8 wc_24 = gl_f64x8_zero();
    gl_f64x8 wc_25 = gl_f64x8_zero();
    gl_f64x8 wc_26 = gl_f64x8_zero();
    __m256 n_27 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    __m256 cse_7 = _mm256_setzero_ps();
    __m256 cse_8 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    wc_21 = gl_f64x8_set1(0.0);
    wc_22 = gl_f64x8_set1(0.0);
    wc_23 = gl_f64x8_set1(0.0);
    wc_24 = gl_f64x8_set1(0.0);
    wc_25 = gl_f64x8_set1(0.0);
    wc_26 = gl_f64x8_set1(0.0);
    n_27 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    cse_7 = _mm256_set1_ps(0.00000000f);
    cse_8 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0078125));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0078125));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0078125));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.007954116314199396));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.007954116314199396));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.007954116314199396));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_21 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0625));
    wc_22 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0625));
    wc_23 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0625));
    wc_24 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.06363293051359517));
    wc_25 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.06363293051359517));
    wc_26 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.06363293051359517));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(2048), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[24])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[25])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[26])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(2304), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[27])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[28])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[29])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(2560), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[30])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[31])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[32])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(2816), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[33])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[34])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[35])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(3072), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[36])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[37])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[38])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(3328), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[39])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[40])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[41])), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d_v8(_mm256_set1_epi32(3584), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_21, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_21, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_21, _mm256_and_si256(gl_f64x8_cmp_ge(wc_21, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_21, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[42])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_22, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_22, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_22, _mm256_and_si256(gl_f64x8_cmp_ge(wc_22, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_22, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[43])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_23, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_23, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_23, _mm256_and_si256(gl_f64x8_cmp_ge(wc_23, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_23, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[44])), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d_v8(_mm256_set1_epi32(3840), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_24, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_24, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_24, _mm256_and_si256(gl_f64x8_cmp_ge(wc_24, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_24, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[45])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_25, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_25, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_25, _mm256_and_si256(gl_f64x8_cmp_ge(wc_25, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_25, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[46])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_26, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_26, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_26, _mm256_and_si256(gl_f64x8_cmp_ge(wc_26, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_26, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[47])), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_6)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_7)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_8));
    return n_27;
}

GL_NOINLINE __m256 eval_root_4_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    gl_f64x8 wc_21 = gl_f64x8_zero();
    gl_f64x8 wc_22 = gl_f64x8_zero();
    gl_f64x8 wc_23 = gl_f64x8_zero();
    gl_f64x8 wc_24 = gl_f64x8_zero();
    gl_f64x8 wc_25 = gl_f64x8_zero();
    gl_f64x8 wc_26 = gl_f64x8_zero();
    __m256 n_27 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    __m256 cse_7 = _mm256_setzero_ps();
    __m256 cse_8 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    wc_21 = gl_f64x8_set1(0.0);
    wc_22 = gl_f64x8_set1(0.0);
    wc_23 = gl_f64x8_set1(0.0);
    wc_24 = gl_f64x8_set1(0.0);
    wc_25 = gl_f64x8_set1(0.0);
    wc_26 = gl_f64x8_set1(0.0);
    n_27 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    cse_7 = _mm256_set1_ps(0.00000000f);
    cse_8 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.06363293051359517));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.06363293051359517));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.06363293051359517));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.12726586102719034));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.12726586102719034));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.12726586102719034));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.25));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.25));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.25));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.2545317220543807));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.2545317220543807));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.2545317220543807));
    wc_21 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.5));
    wc_22 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.5));
    wc_23 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.5));
    wc_24 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.5090634441087614));
    wc_25 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.5090634441087614));
    wc_26 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.5090634441087614));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(4096), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[48])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[49])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[50])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(4352), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[51])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[52])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[53])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(4608), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[54])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[55])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[56])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(4864), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[57])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[58])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[59])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(5120), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[60])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[61])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[62])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(5376), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[63])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[64])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[65])), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d_v8(_mm256_set1_epi32(5632), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_21, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_21, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_21, _mm256_and_si256(gl_f64x8_cmp_ge(wc_21, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_21, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[66])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_22, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_22, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_22, _mm256_and_si256(gl_f64x8_cmp_ge(wc_22, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_22, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[67])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_23, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_23, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_23, _mm256_and_si256(gl_f64x8_cmp_ge(wc_23, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_23, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[68])), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d_v8(_mm256_set1_epi32(5888), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_24, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_24, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_24, _mm256_and_si256(gl_f64x8_cmp_ge(wc_24, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_24, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[69])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_25, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_25, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_25, _mm256_and_si256(gl_f64x8_cmp_ge(wc_25, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_25, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[70])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_26, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_26, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_26, _mm256_and_si256(gl_f64x8_cmp_ge(wc_26, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_26, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[71])), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_6)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_7)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_8));
    return n_27;
}

GL_NOINLINE __m256 eval_root_5_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    gl_f64x8 wc_21 = gl_f64x8_zero();
    gl_f64x8 wc_22 = gl_f64x8_zero();
    gl_f64x8 wc_23 = gl_f64x8_zero();
    gl_f64x8 wc_24 = gl_f64x8_zero();
    gl_f64x8 wc_25 = gl_f64x8_zero();
    gl_f64x8 wc_26 = gl_f64x8_zero();
    __m256 n_27 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    __m256 cse_7 = _mm256_setzero_ps();
    __m256 cse_8 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    wc_21 = gl_f64x8_set1(0.0);
    wc_22 = gl_f64x8_set1(0.0);
    wc_23 = gl_f64x8_set1(0.0);
    wc_24 = gl_f64x8_set1(0.0);
    wc_25 = gl_f64x8_set1(0.0);
    wc_26 = gl_f64x8_set1(0.0);
    n_27 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    cse_7 = _mm256_set1_ps(0.00000000f);
    cse_8 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0625));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0625));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0625));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.06363293051359517));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.06363293051359517));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.06363293051359517));
    wc_21 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.125));
    wc_22 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.125));
    wc_23 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.125));
    wc_24 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.12726586102719034));
    wc_25 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.12726586102719034));
    wc_26 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.12726586102719034));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(6144), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[72])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[73])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[74])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(6400), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[75])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[76])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[77])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(6656), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[78])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[79])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[80])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(6912), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[81])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[82])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[83])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(7168), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[84])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[85])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[86])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(7424), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[87])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[88])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[89])), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d_v8(_mm256_set1_epi32(7680), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_21, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_21, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_21, _mm256_and_si256(gl_f64x8_cmp_ge(wc_21, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_21, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[90])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_22, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_22, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_22, _mm256_and_si256(gl_f64x8_cmp_ge(wc_22, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_22, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[91])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_23, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_23, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_23, _mm256_and_si256(gl_f64x8_cmp_ge(wc_23, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_23, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[92])), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d_v8(_mm256_set1_epi32(7936), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_24, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_24, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_24, _mm256_and_si256(gl_f64x8_cmp_ge(wc_24, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_24, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[93])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_25, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_25, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_25, _mm256_and_si256(gl_f64x8_cmp_ge(wc_25, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_25, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[94])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_26, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_26, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_26, _mm256_and_si256(gl_f64x8_cmp_ge(wc_26, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_26, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[95])), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_6)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_7)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_8));
    return n_27;
}

GL_NOINLINE __m256 eval_root_6_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    gl_f64x8 wc_21 = gl_f64x8_zero();
    gl_f64x8 wc_22 = gl_f64x8_zero();
    gl_f64x8 wc_23 = gl_f64x8_zero();
    gl_f64x8 wc_24 = gl_f64x8_zero();
    gl_f64x8 wc_25 = gl_f64x8_zero();
    gl_f64x8 wc_26 = gl_f64x8_zero();
    __m256 n_27 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    __m256 cse_7 = _mm256_setzero_ps();
    __m256 cse_8 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    wc_21 = gl_f64x8_set1(0.0);
    wc_22 = gl_f64x8_set1(0.0);
    wc_23 = gl_f64x8_set1(0.0);
    wc_24 = gl_f64x8_set1(0.0);
    wc_25 = gl_f64x8_set1(0.0);
    wc_26 = gl_f64x8_set1(0.0);
    n_27 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    cse_7 = _mm256_set1_ps(0.00000000f);
    cse_8 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.001953125));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.001953125));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.001953125));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.001988529078549849));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.001988529078549849));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.001988529078549849));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.00390625));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.00390625));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.00390625));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.003977058157099698));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.003977058157099698));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.003977058157099698));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0078125));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0078125));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0078125));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.007954116314199396));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.007954116314199396));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.007954116314199396));
    wc_21 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_22 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_23 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_24 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_25 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_26 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(8192), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[96])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[97])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[98])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(8448), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[99])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[100])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[101])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(8704), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[102])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[103])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[104])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(8960), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[105])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[106])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[107])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(9216), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[108])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[109])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[110])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(9472), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[111])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[112])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[113])), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d_v8(_mm256_set1_epi32(9728), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_21, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_21, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_21, _mm256_and_si256(gl_f64x8_cmp_ge(wc_21, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_21, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[114])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_22, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_22, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_22, _mm256_and_si256(gl_f64x8_cmp_ge(wc_22, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_22, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[115])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_23, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_23, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_23, _mm256_and_si256(gl_f64x8_cmp_ge(wc_23, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_23, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[116])), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d_v8(_mm256_set1_epi32(9984), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_24, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_24, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_24, _mm256_and_si256(gl_f64x8_cmp_ge(wc_24, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_24, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[117])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_25, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_25, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_25, _mm256_and_si256(gl_f64x8_cmp_ge(wc_25, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_25, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[118])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_26, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_26, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_26, _mm256_and_si256(gl_f64x8_cmp_ge(wc_26, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_26, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[119])), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_6)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_7)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_8));
    return n_27;
}

GL_NOINLINE __m256 eval_root_7_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    gl_f64x8 wc_21 = gl_f64x8_zero();
    gl_f64x8 wc_22 = gl_f64x8_zero();
    gl_f64x8 wc_23 = gl_f64x8_zero();
    gl_f64x8 wc_24 = gl_f64x8_zero();
    gl_f64x8 wc_25 = gl_f64x8_zero();
    gl_f64x8 wc_26 = gl_f64x8_zero();
    __m256 n_27 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    __m256 cse_7 = _mm256_setzero_ps();
    __m256 cse_8 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    wc_21 = gl_f64x8_set1(0.0);
    wc_22 = gl_f64x8_set1(0.0);
    wc_23 = gl_f64x8_set1(0.0);
    wc_24 = gl_f64x8_set1(0.0);
    wc_25 = gl_f64x8_set1(0.0);
    wc_26 = gl_f64x8_set1(0.0);
    n_27 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    cse_7 = _mm256_set1_ps(0.00000000f);
    cse_8 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.00390625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.00390625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.00390625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.003977058157099698));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.003977058157099698));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.003977058157099698));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0078125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0078125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0078125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.007954116314199396));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.007954116314199396));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.007954116314199396));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_21 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_22 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_23 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_24 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_25 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_26 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(10240), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[120])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[121])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[122])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(10496), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[123])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[124])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[125])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(10752), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[126])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[127])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[128])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(11008), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[129])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[130])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[131])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(11264), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[132])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[133])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[134])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(11520), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[135])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[136])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[137])), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d_v8(_mm256_set1_epi32(11776), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_21, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_21, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_21, _mm256_and_si256(gl_f64x8_cmp_ge(wc_21, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_21, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[138])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_22, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_22, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_22, _mm256_and_si256(gl_f64x8_cmp_ge(wc_22, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_22, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[139])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_23, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_23, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_23, _mm256_and_si256(gl_f64x8_cmp_ge(wc_23, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_23, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[140])), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d_v8(_mm256_set1_epi32(12032), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_24, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_24, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_24, _mm256_and_si256(gl_f64x8_cmp_ge(wc_24, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_24, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[141])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_25, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_25, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_25, _mm256_and_si256(gl_f64x8_cmp_ge(wc_25, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_25, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[142])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_26, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_26, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_26, _mm256_and_si256(gl_f64x8_cmp_ge(wc_26, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_26, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[143])), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_6)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_7)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_8));
    return n_27;
}

GL_NOINLINE __m256 eval_root_8_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    __m256 n_15 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    n_15 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.12726586102719034));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.12726586102719034));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.12726586102719034));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(12288), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[144])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[145])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[146])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(12544), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[147])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[148])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[149])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(12800), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[150])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[151])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[152])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(13056), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[153])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[154])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[155])), gl_perlin_padj_all, gl_perlin_origins);
    n_15 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_4));
    return n_15;
}

GL_NOINLINE __m256 eval_root_9_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.125));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.125));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.125));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.12726586102719034));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.12726586102719034));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.12726586102719034));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(13312), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[156])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[157])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[158])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(13568), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[159])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[160])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[161])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(2.50000000f), cse_1), _mm256_mul_ps(_mm256_set1_ps(2.50000000f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_10_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx), gl_f64x8_set1(1.5));
    ny_1 = gl_f64x8_mul(gl_f64x8_from_i32x8(by), gl_f64x8_set1(1.5));
    nz_2 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz), gl_f64x8_set1(1.5));
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.00390625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.00390625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.00390625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.003977058157099698));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.003977058157099698));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.003977058157099698));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(13824), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[162])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[163])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[164])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(14080), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[165])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[166])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[167])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_11_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx), gl_f64x8_set1(4.0));
    ny_1 = gl_f64x8_mul(gl_f64x8_from_i32x8(by), gl_f64x8_set1(4.0));
    nz_2 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz), gl_f64x8_set1(4.0));
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0078125));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0078125));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0078125));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.007954116314199396));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.007954116314199396));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.007954116314199396));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(14336), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[168])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[169])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[170])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(14592), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[171])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[172])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[173])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_12_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx), gl_f64x8_set1(4.0));
    ny_1 = gl_f64x8_mul(gl_f64x8_from_i32x8(by), gl_f64x8_set1(4.0));
    nz_2 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz), gl_f64x8_set1(4.0));
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0078125));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0078125));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0078125));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.007954116314199396));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.007954116314199396));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.007954116314199396));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(14848), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[174])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[175])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[176])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(15104), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[177])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[178])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[179])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_13_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(15360), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[180])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[181])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[182])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(15616), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[183])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[184])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[185])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_14_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    __m256 n_21 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    n_21 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.125));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.125));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.125));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.12726586102719034));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.12726586102719034));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.12726586102719034));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(15872), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[186])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[187])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[188])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(16128), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[189])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[190])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[191])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(16384), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[192])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[193])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[194])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(16640), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[195])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[196])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[197])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(16896), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[198])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[199])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[200])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(17152), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[201])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[202])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[203])), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_6));
    return n_21;
}

GL_NOINLINE __m256 eval_root_15_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.00390625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.00390625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.00390625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.003977058157099698));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.003977058157099698));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.003977058157099698));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(17408), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[204])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[205])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[206])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(17664), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[207])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[208])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[209])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_16_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    __m256 n_21 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    n_21 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0625));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0625));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0625));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.06363293051359517));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.06363293051359517));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.06363293051359517));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(17920), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[210])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[211])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[212])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(18176), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[213])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[214])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[215])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(18432), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[216])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[217])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[218])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(18688), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[219])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[220])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[221])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(18944), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[222])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[223])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[224])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(19200), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[225])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[226])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[227])), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.357142866f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.357142866f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_6));
    return n_21;
}

GL_NOINLINE __m256 eval_root_17_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    gl_f64x8 wc_21 = gl_f64x8_zero();
    gl_f64x8 wc_22 = gl_f64x8_zero();
    gl_f64x8 wc_23 = gl_f64x8_zero();
    gl_f64x8 wc_24 = gl_f64x8_zero();
    gl_f64x8 wc_25 = gl_f64x8_zero();
    gl_f64x8 wc_26 = gl_f64x8_zero();
    __m256 n_27 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    __m256 cse_7 = _mm256_setzero_ps();
    __m256 cse_8 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    wc_21 = gl_f64x8_set1(0.0);
    wc_22 = gl_f64x8_set1(0.0);
    wc_23 = gl_f64x8_set1(0.0);
    wc_24 = gl_f64x8_set1(0.0);
    wc_25 = gl_f64x8_set1(0.0);
    wc_26 = gl_f64x8_set1(0.0);
    n_27 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    cse_7 = _mm256_set1_ps(0.00000000f);
    cse_8 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx), gl_f64x8_set1(0.2));
    ny_1 = gl_f64x8_mul(gl_f64x8_from_i32x8(by), gl_f64x8_set1(0.2));
    nz_2 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz), gl_f64x8_set1(0.2));
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.25));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.25));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.25));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.2545317220543807));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.2545317220543807));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.2545317220543807));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.5));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.5));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.5));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.5090634441087614));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.5090634441087614));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.5090634441087614));
    wc_15 = nx_0;
    wc_16 = ny_1;
    wc_17 = nz_2;
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(1.0181268882175227));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(1.0181268882175227));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(1.0181268882175227));
    wc_21 = gl_f64x8_mul(nx_0, gl_f64x8_set1(2.0));
    wc_22 = gl_f64x8_mul(ny_1, gl_f64x8_set1(2.0));
    wc_23 = gl_f64x8_mul(nz_2, gl_f64x8_set1(2.0));
    wc_24 = gl_f64x8_mul(nx_0, gl_f64x8_set1(2.0362537764350455));
    wc_25 = gl_f64x8_mul(ny_1, gl_f64x8_set1(2.0362537764350455));
    wc_26 = gl_f64x8_mul(nz_2, gl_f64x8_set1(2.0362537764350455));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(19456), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[228])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[229])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[230])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(19712), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[231])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[232])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[233])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(19968), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[234])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[235])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[236])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(20224), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[237])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[238])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[239])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(20480), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[240])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[241])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[242])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(20736), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[243])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[244])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[245])), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d_v8(_mm256_set1_epi32(20992), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_21, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_21, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_21, _mm256_and_si256(gl_f64x8_cmp_ge(wc_21, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_21, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[246])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_22, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_22, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_22, _mm256_and_si256(gl_f64x8_cmp_ge(wc_22, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_22, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[247])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_23, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_23, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_23, _mm256_and_si256(gl_f64x8_cmp_ge(wc_23, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_23, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[248])), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d_v8(_mm256_set1_epi32(21248), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_24, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_24, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_24, _mm256_and_si256(gl_f64x8_cmp_ge(wc_24, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_24, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[249])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_25, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_25, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_25, _mm256_and_si256(gl_f64x8_cmp_ge(wc_25, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_25, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[250])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_26, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_26, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_26, _mm256_and_si256(gl_f64x8_cmp_ge(wc_26, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_26, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[251])), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_6)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_7)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_8));
    return n_27;
}

GL_NOINLINE __m256 eval_root_18_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx), gl_f64x8_set1(0.75));
    ny_1 = gl_f64x8_mul(gl_f64x8_from_i32x8(by), gl_f64x8_set1(0.75));
    nz_2 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz), gl_f64x8_set1(0.75));
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.00390625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.00390625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.00390625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.003977058157099698));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.003977058157099698));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.003977058157099698));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(21504), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[252])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[253])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[254])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(21760), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[255])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[256])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[257])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_19_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    __m256 n_21 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    n_21 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0625));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0625));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0625));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.06363293051359517));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.06363293051359517));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.06363293051359517));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(22016), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[258])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[259])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[260])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(22272), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[261])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[262])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[263])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(22528), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[264])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[265])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[266])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(22784), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[267])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[268])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[269])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(23040), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[270])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[271])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[272])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(23296), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[273])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[274])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[275])), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.357142866f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.357142866f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_6));
    return n_21;
}

GL_NOINLINE __m256 eval_root_20_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    gl_f64x8 wc_21 = gl_f64x8_zero();
    gl_f64x8 wc_22 = gl_f64x8_zero();
    gl_f64x8 wc_23 = gl_f64x8_zero();
    gl_f64x8 wc_24 = gl_f64x8_zero();
    gl_f64x8 wc_25 = gl_f64x8_zero();
    gl_f64x8 wc_26 = gl_f64x8_zero();
    __m256 n_27 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    __m256 cse_7 = _mm256_setzero_ps();
    __m256 cse_8 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    wc_21 = gl_f64x8_set1(0.0);
    wc_22 = gl_f64x8_set1(0.0);
    wc_23 = gl_f64x8_set1(0.0);
    wc_24 = gl_f64x8_set1(0.0);
    wc_25 = gl_f64x8_set1(0.0);
    wc_26 = gl_f64x8_set1(0.0);
    n_27 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    cse_7 = _mm256_set1_ps(0.00000000f);
    cse_8 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx), gl_f64x8_set1(1.28));
    ny_1 = gl_f64x8_mul(gl_f64x8_from_i32x8(by), gl_f64x8_set1(1.28));
    nz_2 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz), gl_f64x8_set1(1.28));
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0625));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0625));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0625));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.06363293051359517));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.06363293051359517));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.06363293051359517));
    wc_21 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.125));
    wc_22 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.125));
    wc_23 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.125));
    wc_24 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.12726586102719034));
    wc_25 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.12726586102719034));
    wc_26 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.12726586102719034));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(23552), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[276])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[277])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[278])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(23808), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[279])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[280])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[281])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(24064), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[282])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[283])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[284])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(24320), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[285])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[286])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[287])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(24576), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[288])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[289])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[290])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(24832), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[291])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[292])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[293])), gl_perlin_padj_all, gl_perlin_origins);
    cse_7 = gl_perlin_3d_v8(_mm256_set1_epi32(25088), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_21, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_21, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_21, _mm256_and_si256(gl_f64x8_cmp_ge(wc_21, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_21, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[294])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_22, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_22, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_22, _mm256_and_si256(gl_f64x8_cmp_ge(wc_22, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_22, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[295])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_23, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_23, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_23, _mm256_and_si256(gl_f64x8_cmp_ge(wc_23, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_23, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[296])), gl_perlin_padj_all, gl_perlin_origins);
    cse_8 = gl_perlin_3d_v8(_mm256_set1_epi32(25344), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_24, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_24, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_24, _mm256_and_si256(gl_f64x8_cmp_ge(wc_24, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_24, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[297])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_25, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_25, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_25, _mm256_and_si256(gl_f64x8_cmp_ge(wc_25, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_25, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[298])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_26, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_26, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_26, _mm256_and_si256(gl_f64x8_cmp_ge(wc_26, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_26, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[299])), gl_perlin_padj_all, gl_perlin_origins);
    n_27 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.711111128f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.355555564f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.177777782f), cse_6)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_7)), _mm256_mul_ps(_mm256_set1_ps(0.0888888910f), cse_8));
    return n_27;
}

GL_NOINLINE __m256 eval_root_21_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    __m256 n_9 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    n_9 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_mul(gl_f64x8_from_i32x8(bx), gl_f64x8_set1(1.17));
    ny_1 = gl_f64x8_mul(gl_f64x8_from_i32x8(by), gl_f64x8_set1(1.17));
    nz_2 = gl_f64x8_mul(gl_f64x8_from_i32x8(bz), gl_f64x8_set1(1.17));
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.125));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.125));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.125));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.12726586102719034));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.12726586102719034));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.12726586102719034));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(25600), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[300])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[301])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[302])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(25856), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[303])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[304])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[305])), gl_perlin_padj_all, gl_perlin_origins);
    n_9 = _mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.833333313f), cse_2));
    return n_9;
}

GL_NOINLINE __m256 eval_root_0_v8(__m256i bx, __m256i by, __m256i bz, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    (void)bx;
    (void)by;
    (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    gl_f64x8 nx_0 = gl_f64x8_zero();
    gl_f64x8 ny_1 = gl_f64x8_zero();
    gl_f64x8 nz_2 = gl_f64x8_zero();
    gl_f64x8 wc_3 = gl_f64x8_zero();
    gl_f64x8 wc_4 = gl_f64x8_zero();
    gl_f64x8 wc_5 = gl_f64x8_zero();
    gl_f64x8 wc_6 = gl_f64x8_zero();
    gl_f64x8 wc_7 = gl_f64x8_zero();
    gl_f64x8 wc_8 = gl_f64x8_zero();
    gl_f64x8 wc_9 = gl_f64x8_zero();
    gl_f64x8 wc_10 = gl_f64x8_zero();
    gl_f64x8 wc_11 = gl_f64x8_zero();
    gl_f64x8 wc_12 = gl_f64x8_zero();
    gl_f64x8 wc_13 = gl_f64x8_zero();
    gl_f64x8 wc_14 = gl_f64x8_zero();
    gl_f64x8 wc_15 = gl_f64x8_zero();
    gl_f64x8 wc_16 = gl_f64x8_zero();
    gl_f64x8 wc_17 = gl_f64x8_zero();
    gl_f64x8 wc_18 = gl_f64x8_zero();
    gl_f64x8 wc_19 = gl_f64x8_zero();
    gl_f64x8 wc_20 = gl_f64x8_zero();
    __m256 n_21 = _mm256_setzero_ps();
    __m256 cse_1 = _mm256_setzero_ps();
    __m256 cse_2 = _mm256_setzero_ps();
    __m256 cse_3 = _mm256_setzero_ps();
    __m256 cse_4 = _mm256_setzero_ps();
    __m256 cse_5 = _mm256_setzero_ps();
    __m256 cse_6 = _mm256_setzero_ps();
    nx_0 = gl_f64x8_set1(0.0);
    ny_1 = gl_f64x8_set1(0.0);
    nz_2 = gl_f64x8_set1(0.0);
    wc_3 = gl_f64x8_set1(0.0);
    wc_4 = gl_f64x8_set1(0.0);
    wc_5 = gl_f64x8_set1(0.0);
    wc_6 = gl_f64x8_set1(0.0);
    wc_7 = gl_f64x8_set1(0.0);
    wc_8 = gl_f64x8_set1(0.0);
    wc_9 = gl_f64x8_set1(0.0);
    wc_10 = gl_f64x8_set1(0.0);
    wc_11 = gl_f64x8_set1(0.0);
    wc_12 = gl_f64x8_set1(0.0);
    wc_13 = gl_f64x8_set1(0.0);
    wc_14 = gl_f64x8_set1(0.0);
    wc_15 = gl_f64x8_set1(0.0);
    wc_16 = gl_f64x8_set1(0.0);
    wc_17 = gl_f64x8_set1(0.0);
    wc_18 = gl_f64x8_set1(0.0);
    wc_19 = gl_f64x8_set1(0.0);
    wc_20 = gl_f64x8_set1(0.0);
    n_21 = _mm256_set1_ps(0.00000000f);
    cse_1 = _mm256_set1_ps(0.00000000f);
    cse_2 = _mm256_set1_ps(0.00000000f);
    cse_3 = _mm256_set1_ps(0.00000000f);
    cse_4 = _mm256_set1_ps(0.00000000f);
    cse_5 = _mm256_set1_ps(0.00000000f);
    cse_6 = _mm256_set1_ps(0.00000000f);
    nx_0 = gl_f64x8_from_i32x8(bx);
    ny_1 = gl_f64x8_from_i32x8(by);
    nz_2 = gl_f64x8_from_i32x8(bz);
    wc_3 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015625));
    wc_4 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015625));
    wc_5 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015625));
    wc_6 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.015908232628398793));
    wc_7 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.015908232628398793));
    wc_8 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.015908232628398793));
    wc_9 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.03125));
    wc_10 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.03125));
    wc_11 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.03125));
    wc_12 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.031816465256797585));
    wc_13 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.031816465256797585));
    wc_14 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.031816465256797585));
    wc_15 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.0625));
    wc_16 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.0625));
    wc_17 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.0625));
    wc_18 = gl_f64x8_mul(nx_0, gl_f64x8_set1(0.06363293051359517));
    wc_19 = gl_f64x8_mul(ny_1, gl_f64x8_set1(0.06363293051359517));
    wc_20 = gl_f64x8_mul(nz_2, gl_f64x8_set1(0.06363293051359517));
    cse_1 = gl_perlin_3d_v8(_mm256_set1_epi32(0), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_3, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_3, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_3, _mm256_and_si256(gl_f64x8_cmp_ge(wc_3, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_3, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[0])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_4, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_4, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_4, _mm256_and_si256(gl_f64x8_cmp_ge(wc_4, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_4, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[1])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_5, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_5, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_5, _mm256_and_si256(gl_f64x8_cmp_ge(wc_5, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_5, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[2])), gl_perlin_padj_all, gl_perlin_origins);
    cse_2 = gl_perlin_3d_v8(_mm256_set1_epi32(256), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_6, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_6, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_6, _mm256_and_si256(gl_f64x8_cmp_ge(wc_6, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_6, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[3])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_7, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_7, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_7, _mm256_and_si256(gl_f64x8_cmp_ge(wc_7, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_7, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[4])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_8, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_8, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_8, _mm256_and_si256(gl_f64x8_cmp_ge(wc_8, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_8, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[5])), gl_perlin_padj_all, gl_perlin_origins);
    cse_3 = gl_perlin_3d_v8(_mm256_set1_epi32(512), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_9, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_9, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_9, _mm256_and_si256(gl_f64x8_cmp_ge(wc_9, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_9, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[6])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_10, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_10, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_10, _mm256_and_si256(gl_f64x8_cmp_ge(wc_10, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_10, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[7])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_11, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_11, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_11, _mm256_and_si256(gl_f64x8_cmp_ge(wc_11, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_11, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[8])), gl_perlin_padj_all, gl_perlin_origins);
    cse_4 = gl_perlin_3d_v8(_mm256_set1_epi32(768), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_12, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_12, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_12, _mm256_and_si256(gl_f64x8_cmp_ge(wc_12, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_12, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[9])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_13, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_13, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_13, _mm256_and_si256(gl_f64x8_cmp_ge(wc_13, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_13, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[10])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_14, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_14, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_14, _mm256_and_si256(gl_f64x8_cmp_ge(wc_14, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_14, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[11])), gl_perlin_padj_all, gl_perlin_origins);
    cse_5 = gl_perlin_3d_v8(_mm256_set1_epi32(1024), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_15, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_15, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_15, _mm256_and_si256(gl_f64x8_cmp_ge(wc_15, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_15, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[12])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_16, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_16, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_16, _mm256_and_si256(gl_f64x8_cmp_ge(wc_16, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_16, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[13])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_17, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_17, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_17, _mm256_and_si256(gl_f64x8_cmp_ge(wc_17, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_17, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[14])), gl_perlin_padj_all, gl_perlin_origins);
    cse_6 = gl_perlin_3d_v8(_mm256_set1_epi32(1280), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_18, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_18, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_18, _mm256_and_si256(gl_f64x8_cmp_ge(wc_18, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_18, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[15])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_19, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_19, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_19, _mm256_and_si256(gl_f64x8_cmp_ge(wc_19, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_19, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[16])), gl_f64x8_add(gl_f64x8_blendv(gl_f64x8_sub(wc_20, gl_f64x8_mul(gl_f64x8_floor(gl_f64x8_add(gl_f64x8_div(wc_20, gl_f64x8_set1(3.3554432E7)), gl_f64x8_set1(0.5))), gl_f64x8_set1(3.3554432E7))), wc_20, _mm256_and_si256(gl_f64x8_cmp_ge(wc_20, gl_f64x8_set1(-1.6777215999999998E7)), gl_f64x8_cmp_lt(wc_20, gl_f64x8_set1(1.6777215999999998E7)))), gl_f64x8_set1(gl_perlin_origins[17])), gl_perlin_padj_all, gl_perlin_origins);
    n_21 = _mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_1), _mm256_mul_ps(_mm256_set1_ps(0.714285731f), cse_2)), _mm256_mul_ps(_mm256_set1_ps(0.357142866f), cse_3)), _mm256_mul_ps(_mm256_set1_ps(0.357142866f), cse_4)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_5)), _mm256_mul_ps(_mm256_set1_ps(0.178571433f), cse_6));
    return n_21;
}

#endif


/* === Direct Host C MaterialRule Helpers (shared with GpuVanillaSurfaceCompiler) === */
typedef uint8_t uchar;
typedef uint16_t ushort;
typedef uint32_t uint;
typedef uint64_t ulong;
static inline int gl_host_min_i(int a, int b) { return a < b ? a : b; }
static inline int gl_host_max_i(int a, int b) { return a > b ? a : b; }
static inline int gl_host_clamp_i(int x, int lo, int hi) { return x < lo ? lo : (x > hi ? hi : x); }
static inline float gl_host_clamp_f(float x, float lo, float hi) { return x < lo ? lo : (x > hi ? hi : x); }

static inline ulong gl_rotl64(const ulong x, const int k) {
    return (x << k) | (x >> (64 - k));
}

static inline ulong gl_mth_get_seed(const int x, const int y, const int z) {
    const ulong ux = (ulong)(int64_t)(int)((uint)x * 3129871u);
    const ulong uz = (ulong)(int64_t)z * 116129781ULL;
    const ulong seed = ux ^ uz ^ (ulong)(int64_t)y;
    const int64_t mixed = (int64_t)(seed * seed * 42317861ULL + seed * 11ULL);
    return (ulong)(mixed >> 16);
}

static inline ulong gl_xoroshiro_next(ulong* s0_p, ulong* s1_p) {
    ulong s0 = *s0_p;
    ulong s1 = *s1_p;
    if ((s0 | s1) == 0ULL) {
        s0 = 0x9E3779B97F4A7C15ULL;
        s1 = 0x6A09E667F3BCC909ULL;
    }
    ulong res = gl_rotl64(s0 + s1, 17) + s0;
    s1 ^= s0;
    *s0_p = gl_rotl64(s0, 49) ^ s1 ^ (s1 << 21);
    *s1_p = gl_rotl64(s1, 28);
    return res;
}

static inline float gl_xoroshiro_next_float(ulong* s0_p, ulong* s1_p) {
    return (float)(gl_xoroshiro_next(s0_p, s1_p) >> 40) * 5.9604645e-8f;
}

static inline int gl_xoroshiro_next_int(ulong* s0_p, ulong* s1_p, const uint bound) {
    ulong random_bits = (ulong)(uint)gl_xoroshiro_next(s0_p, s1_p);
    ulong prod = random_bits * (ulong)bound;
    uint frac = (uint)prod;
    if (frac < bound) {
        const uint threshold = (uint)(0u - bound) % bound;
        while (frac < threshold) {
            random_bits = (ulong)(uint)gl_xoroshiro_next(s0_p, s1_p);
            prod = random_bits * (ulong)bound;
            frac = (uint)prod;
        }
    }
    return (int)(prod >> 32);
}

static inline float gl_xoroshiro_next_double_f32(ulong* s0_p, ulong* s1_p) {
    return (float)(gl_xoroshiro_next(s0_p, s1_p) >> 11) * 1.11022302e-16f;
}

static inline int gl_vertical_gradient(
    const int bx, const int by, const int bz,
    const int true_y, const int false_y, const float inv_span,
    const ulong seed_lo, const ulong seed_hi)
{
    if (by <= true_y) return 1;
    if (by >= false_y) return 0;
    ulong s0 = gl_mth_get_seed(bx, by, bz) ^ seed_lo;
    ulong s1 = seed_hi;
    const float prob = 1.0f - (float)(by - true_y) * inv_span;
    return gl_xoroshiro_next_float(&s0, &s1) < prob ? 1 : 0;
}

static inline ulong gl_legacy_init(const int x, const int y, const int z, const ulong factory_seed) {
    return ((gl_mth_get_seed(x, y, z) ^ factory_seed) ^ 25214903917ULL) & 281474976710655ULL;
}

static inline int gl_legacy_next(ulong* s_p, const int bits) {
    const ulong next_s = ((*s_p) * 25214903917ULL + 11ULL) & 281474976710655ULL;
    *s_p = next_s;
    return (int)((int64_t)next_s >> (48 - bits));
}

static inline float gl_legacy_next_float(ulong* s_p) {
    return (float)gl_legacy_next(s_p, 24) * 5.9604645e-8f;
}

static inline float gl_legacy_next_double_f32(ulong* s_p) {
    const int upper = gl_legacy_next(s_p, 26);
    const int lower = gl_legacy_next(s_p, 27);
    return (float)upper * 1.4901161193847656e-8f + (float)lower * 1.1102230246251565e-16f;
}

static inline int gl_legacy_next_int(ulong* s_p, const int bound) {
    if ((bound & (bound - 1)) == 0) {
        return (int)(((int64_t)bound * (int64_t)gl_legacy_next(s_p, 31)) >> 31);
    }
    int sample;
    int modulo;
    do {
        sample = gl_legacy_next(s_p, 31);
        modulo = sample % bound;
    } while (sample - modulo + (bound - 1) < 0);
    return modulo;
}

static inline int gl_vertical_gradient_legacy(
    const int bx, const int by, const int bz,
    const int true_y, const int false_y, const float inv_span,
    const ulong factory_seed)
{
    if (by <= true_y) return 1;
    if (by >= false_y) return 0;
    ulong s = gl_legacy_init(bx, by, bz, factory_seed);
    const float prob = 1.0f - (float)(by - true_y) * inv_span;
    return gl_legacy_next_float(&s) < prob ? 1 : 0;
}

static inline int64_t gl_lcg_next(const int64_t seed, const int64_t salt) {
    const ulong s = (ulong)seed;
    return (int64_t)(s * (s * 6364136223846793005ULL + 1442695040888963407ULL) + (ulong)salt);
}

static inline float gl_biome_fiddle(const int64_t rval) {
    return (float)(((rval >> 24) & 1023LL) - 512LL) * (0.9f / 1024.0f);
}

static inline int gl_biome_manager_get(
    const int x, const int y, const int z,
    const int64_t zoom_seed,
    const uchar* GL_RESTRICT chunk_biomes,
    const int min_qx, const int min_qy, const int min_qz, const int q_size_y)
{
    const int abs_x = x - 2;
    const int abs_y = y - 2;
    const int abs_z = z - 2;
    const int parent_x = abs_x >> 2;
    const int parent_y = abs_y >> 2;
    const int parent_z = abs_z >> 2;
    const float fx = (float)(abs_x & 3) * 0.25f;
    const float fy = (float)(abs_y & 3) * 0.25f;
    const float fz = (float)(abs_z & 3) * 0.25f;
    int min_i = 0;
    float min_dist = 1.0e30f;
    for (int i = 0; i < 8; i++) {
        const int xe = (i & 4) == 0;
        const int ye = (i & 2) == 0;
        const int ze = (i & 1) == 0;
        const int cx = xe ? parent_x : (parent_x + 1);
        const int cy = ye ? parent_y : (parent_y + 1);
        const int cz = ze ? parent_z : (parent_z + 1);
        const float dx = xe ? fx : (fx - 1.0f);
        const float dy = ye ? fy : (fy - 1.0f);
        const float dz = ze ? fz : (fz - 1.0f);
        int64_t rv = zoom_seed;
        rv = gl_lcg_next(rv, (int64_t)cx);
        rv = gl_lcg_next(rv, (int64_t)cy);
        rv = gl_lcg_next(rv, (int64_t)cz);
        rv = gl_lcg_next(rv, (int64_t)cx);
        rv = gl_lcg_next(rv, (int64_t)cy);
        rv = gl_lcg_next(rv, (int64_t)cz);
        const float fidx = gl_biome_fiddle(rv); rv = gl_lcg_next(rv, zoom_seed);
        const float fidy = gl_biome_fiddle(rv); rv = gl_lcg_next(rv, zoom_seed);
        const float fidz = gl_biome_fiddle(rv);
        const float sx = dx + fidx, sy = dy + fidy, sz = dz + fidz;
        const float d = sz * sz + sy * sy + sx * sx;
        if (d < min_dist) { min_dist = d; min_i = i; }
    }
    int qx = ((min_i & 4) == 0 ? parent_x : (parent_x + 1)) - min_qx + 1;
    int qy = ((min_i & 2) == 0 ? parent_y : (parent_y + 1)) - min_qy;
    int qz = ((min_i & 1) == 0 ? parent_z : (parent_z + 1)) - min_qz + 1;
    qx = gl_host_clamp_i(qx, 0, 5);
    qz = gl_host_clamp_i(qz, 0, 5);
    qy = gl_host_clamp_i(qy, 0, q_size_y - 1);
    return (int)chunk_biomes[(qx + qz * 6) * q_size_y + qy];
}

static inline int gl_biome_in_mask(
    int* biome_id_p,
    const int x, const int y, const int z,
    const int64_t zoom_seed,
    const uchar* GL_RESTRICT chunk_biomes,
    const int min_qx, const int min_qy, const int min_qz, const int q_size_y,
    const ulong m0, const ulong m1, const ulong m2, const ulong m3)
{
    int b = *biome_id_p;
    if (b < 0) {
        b = gl_biome_manager_get(x, y, z, zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y);
        *biome_id_p = b;
    }
    if (b < 64) return (int)((m0 >> b) & 1ULL);
    if (b < 128) return (int)((m1 >> (b - 64)) & 1ULL);
    if (b < 192) return (int)((m2 >> (b - 128)) & 1ULL);
    if (b < 254) return (int)((m3 >> (b - 192)) & 1ULL);
    return 0;
}

#define GL_BIOME_ERODED_BADLANDS 0
#define GL_BIOME_FROZEN_OCEAN 1
#define GL_BIOME_DEEP_FROZEN_OCEAN 2

static const float gl_s2_gx[12] = {1.0f,-1.0f,1.0f,-1.0f,1.0f,-1.0f,1.0f,-1.0f,0.0f,0.0f,0.0f,0.0f};
static const float gl_s2_gy[12] = {1.0f,1.0f,-1.0f,-1.0f,0.0f,0.0f,0.0f,0.0f,1.0f,-1.0f,1.0f,-1.0f};
static inline float gl_simplex_2d(const uchar* perm, const float xin, const float yin) {
    const float F2 = 0.3660254037844386f;
    const float G2 = 0.21132486540518713f;
    const float s = (xin + yin) * F2;
    const int i = (int)floor(xin + s);
    const int j = (int)floor(yin + s);
    const float t = (float)(i + j) * G2;
    const float x0 = xin - ((float)i - t);
    const float y0 = yin - ((float)j - t);
    const int i1 = (x0 > y0) ? 1 : 0;
    const int j1 = (x0 > y0) ? 0 : 1;
    const float x1 = x0 - (float)i1 + G2;
    const float y1 = y0 - (float)j1 + G2;
    const float x2 = x0 - 1.0f + 2.0f * G2;
    const float y2 = y0 - 1.0f + 2.0f * G2;
    const int ii = i & 255;
    const int jj = j & 255;
    const int gi0 = (int)perm[(ii + (int)perm[jj]) & 255] % 12;
    const int gi1 = (int)perm[(ii + i1 + (int)perm[(jj + j1) & 255]) & 255] % 12;
    const int gi2 = (int)perm[(ii + 1 + (int)perm[(jj + 1) & 255]) & 255] % 12;
    float n = 0.0f;
    float t0 = 0.5f - x0 * x0 - y0 * y0;
    if (t0 > 0.0f) { t0 *= t0; n += t0 * t0 * (gl_s2_gx[gi0] * x0 + gl_s2_gy[gi0] * y0); }
    float t1 = 0.5f - x1 * x1 - y1 * y1;
    if (t1 > 0.0f) { t1 *= t1; n += t1 * t1 * (gl_s2_gx[gi1] * x1 + gl_s2_gy[gi1] * y1); }
    float t2 = 0.5f - x2 * x2 - y2 * y2;
    if (t2 > 0.0f) { t2 *= t2; n += t2 * t2 * (gl_s2_gx[gi2] * x2 + gl_s2_gy[gi2] * y2); }
    return 70.0f * n;
}

static const uchar gl_simplex_f0_perm[256] = {25,120,42,41,130,59,217,175,238,106,96,149,226,197,230,220,29,104,48,61,247,71,221,229,23,128,34,194,114,99,219,16,174,102,241,30,44,248,2,187,118,33,67,237,18,129,53,40,202,207,49,251,158,101,21,126,12,13,192,204,100,160,1,136,168,55,66,143,183,89,253,141,121,8,79,98,54,214,181,93,4,65,31,84,27,85,243,172,35,244,236,24,186,134,111,235,7,57,201,64,15,193,142,117,185,19,43,203,46,0,159,137,233,177,215,218,249,184,11,139,97,76,94,140,225,28,51,80,254,63,83,138,147,200,205,86,74,75,135,208,152,191,163,167,211,234,166,156,132,92,68,171,47,73,161,38,5,210,87,107,78,162,157,115,227,90,82,116,109,72,182,122,222,22,113,179,105,125,60,112,50,195,242,62,26,189,165,69,70,145,36,231,6,223,127,164,45,240,255,224,250,196,246,56,133,188,88,108,110,131,228,3,119,199,58,151,206,103,20,232,52,176,124,170,148,155,173,123,17,213,144,190,39,169,146,10,77,95,178,154,153,32,9,81,216,209,91,212,37,239,245,252,180,150,14,198};
static const uchar gl_simplex_f1_perm[256] = {170,4,190,99,254,177,81,122,193,198,2,55,205,16,181,120,241,40,127,29,15,240,203,94,32,70,82,183,60,86,73,206,215,56,75,230,207,238,104,78,6,41,7,26,67,119,189,242,28,228,54,19,136,249,87,130,128,171,212,173,31,147,142,161,35,186,152,34,44,239,46,61,137,57,139,174,5,50,69,180,200,1,21,129,110,233,39,135,76,123,24,118,48,49,248,164,151,162,72,218,192,64,204,168,149,95,93,237,132,232,17,96,201,83,111,13,141,154,208,224,153,253,47,102,196,124,90,107,191,84,179,235,126,42,185,155,115,158,247,210,51,113,140,236,178,89,117,8,98,103,58,33,22,194,163,20,221,176,187,202,150,214,244,108,222,226,251,112,159,157,62,133,27,250,217,144,85,12,184,169,213,23,11,131,227,138,71,125,156,88,216,43,14,59,246,116,209,197,25,105,74,167,30,97,219,252,91,77,225,9,243,79,229,100,38,160,148,195,80,134,145,53,68,166,199,146,231,188,10,106,245,0,45,165,66,223,92,121,65,37,220,211,234,143,109,18,63,172,182,255,101,175,36,3,52,114};
static const uchar gl_simplex_f2_perm[256] = {174,196,6,216,96,149,125,46,73,44,58,108,175,198,35,12,78,159,9,60,111,23,240,38,124,163,102,255,202,191,25,51,170,114,61,234,2,100,161,56,77,247,253,229,39,55,218,232,17,41,148,97,66,63,228,128,188,151,199,45,217,150,98,119,79,178,209,233,34,19,101,122,129,146,42,141,130,162,88,177,32,165,65,53,85,154,192,166,189,227,143,120,20,33,168,62,86,15,173,203,181,225,136,215,72,180,26,236,91,71,226,126,113,212,167,87,222,131,193,106,50,183,40,252,121,70,8,74,103,220,14,115,176,37,158,112,153,95,208,27,147,140,155,109,80,171,139,22,54,69,68,213,205,24,250,94,137,204,185,82,64,219,4,156,0,246,48,248,244,238,187,239,127,93,132,123,49,107,179,206,99,224,186,245,135,145,43,89,52,117,214,13,254,110,92,83,133,164,29,182,134,57,237,104,75,84,105,197,16,21,241,210,1,195,47,207,10,3,144,142,200,221,138,59,184,172,223,190,211,90,243,31,5,231,169,157,194,118,18,201,7,230,28,251,152,242,116,160,36,67,235,30,11,249,76,81};
static const uchar gl_simplex_info_perm[256] = {64,175,124,148,10,239,244,91,138,73,228,171,27,134,77,122,238,196,202,181,211,7,49,173,48,165,120,217,129,56,153,8,140,141,21,130,71,100,132,23,176,250,29,104,149,159,180,237,247,11,252,241,14,2,219,75,178,151,233,251,103,45,52,201,222,18,223,88,136,34,227,235,35,160,0,131,51,214,39,216,207,26,137,185,41,13,249,54,112,5,66,242,157,158,28,89,86,192,172,17,69,204,38,221,65,166,9,226,33,30,84,240,59,224,127,108,92,146,99,195,255,98,126,4,133,236,189,121,144,183,80,109,191,218,161,53,25,93,72,150,163,234,205,152,61,37,197,78,81,32,85,70,187,63,96,115,117,184,139,79,74,46,188,182,76,31,174,57,68,198,90,245,230,106,94,212,190,16,200,213,206,44,43,215,231,12,177,203,220,24,170,19,209,82,95,125,194,248,208,55,67,1,87,110,135,162,128,3,60,225,15,186,232,145,119,142,113,154,102,164,42,156,210,22,253,147,169,193,83,143,118,123,254,167,111,114,6,50,40,199,179,246,20,107,168,97,229,101,155,62,47,58,116,243,105,36};
static inline int gl_frozen_ocean_should_melt(const int bx, const int bz) {
    const float fx = (float)bx * 0.05f;
    const float fz = (float)bz * 0.05f;
    const float fnoise = gl_simplex_2d(gl_simplex_f0_perm, fx, fz) * 0.14285715f
        + gl_simplex_2d(gl_simplex_f1_perm, fx * 0.5f, fz * 0.5f) * 0.2857143f
        + gl_simplex_2d(gl_simplex_f2_perm, fx * 0.25f, fz * 0.25f) * 0.5714286f;
    const float edge = gl_simplex_2d(gl_simplex_info_perm, (float)bx * 0.2f, (float)bz * 0.2f);
    if (fnoise * 7.0f + edge < 0.3f) {
        const float small = gl_simplex_2d(gl_simplex_info_perm, (float)bx * 0.09f, (float)bz * 0.09f);
        if (small < 0.8f) return 1;
    }
    return 0;
}

static inline float gl_ore_trilinear(const float* grid, const int lx, const int by, const int lz) {
    const int rel_y = by + 64;
    const int cx = lx >> 2;
    const int cy = rel_y >> 3;
    const float fx = (float)(lx & 3) * 0.25f;
    const float fz = (float)(lz & 3) * 0.25f;
    const float fy = (float)(rel_y & 7) * 0.125f;
    const int cz = lz >> 2;
    const int b0 = cy * 25 + cz * 5 + cx;
    const int b1 = b0 + 25;
    const float x00 = grid[b0] + fx * (grid[b0 + 1] - grid[b0]);
    const float x10 = grid[b1] + fx * (grid[b1 + 1] - grid[b1]);
    const float x01 = grid[b0 + 5] + fx * (grid[b0 + 6] - grid[b0 + 5]);
    const float x11 = grid[b1 + 5] + fx * (grid[b1 + 6] - grid[b1 + 5]);
    const float y0 = x00 + fy * (x10 - x00);
    const float y1 = x01 + fy * (x11 - x01);
    return y0 + fz * (y1 - y0);
}

static float gl_get_n2d(const int slot, const int bx, const int bz, uint* n2d_mask, float* n2d_cache, const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins) {
    const uint bit = 1u << (uint)slot;
    if ((*n2d_mask & bit) != 0u) {
        return n2d_cache[slot];
    }
    const int by = 0;
    (void)bx; (void)by; (void)bz;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins;
    float v = 0.0f;
    switch (slot) {
        case 0: v = (float)(eval_root_1(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)); break;
        case 1: v = (float)(eval_root_2(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)); break;
        case 2: v = (float)(eval_root_3(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)); break;
        case 3: v = (float)(eval_root_4(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)); break;
        case 4: v = (float)(eval_root_5(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)); break;
        case 5: v = (float)(eval_root_6(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)); break;
        case 6: v = (float)(eval_root_7(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)); break;
        case 7: v = (float)(eval_root_9(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)); break;
        default: break;
    }
    *n2d_mask |= bit;
    n2d_cache[slot] = v;
    return v;
}

static int gl_eval_material_rule(
    const int bx, const int by, const int bz,
    const int64_t biome_zoom_seed,
    const uchar* GL_RESTRICT chunk_biomes,
    const int min_qx, const int min_qy, const int min_qz, const int q_size_y,
    const int surface_depth,
    const float surface_secondary,
    const int min_surface_level,
    const int grad_x, const int grad_z,
    const int stone_above, const int stone_below,
    const int water_height,
    const float clay_offset,
    const int lx, const int lz,
    const int ore_has_vein,
    const float* ore_toggle,
    const float* ore_vein_a,
    const float* ore_vein_b,
    uint* n2d_mask, float* n2d_cache,
    const int32_t* GL_RESTRICT gl_perlin_padj_all,
    const double* GL_RESTRICT gl_perlin_origins,
    const uint8_t* GL_RESTRICT gl_clay_bands,
    const uint64_t* GL_RESTRICT gl_rng_seeds,
    const int32_t generate_flat_bedrock)
{
    (void)bx; (void)by; (void)bz; (void)biome_zoom_seed; (void)chunk_biomes;
    (void)min_qx; (void)min_qy; (void)min_qz; (void)q_size_y;
    (void)surface_depth; (void)surface_secondary; (void)min_surface_level;
    (void)grad_x; (void)grad_z; (void)stone_above; (void)stone_below;
    (void)water_height; (void)clay_offset;
    (void)lx; (void)lz; (void)ore_has_vein; (void)ore_toggle; (void)ore_vein_a; (void)ore_vein_b;
    (void)n2d_mask; (void)n2d_cache;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins; (void)gl_clay_bands; (void)gl_rng_seeds; (void)generate_flat_bedrock;
    int biome_id = -1;
    (void)biome_id;
    if ((generate_flat_bedrock ? (by <= -64) : gl_vertical_gradient(bx, by, bz, -64, -59, 0.2f, gl_rng_seeds[0], gl_rng_seeds[1]))) {
        return 4;
    }
    if (ore_has_vein != 0 && by >= 0 && by < 50) {
        const float vt = gl_ore_trilinear(ore_toggle, lx, by, lz);
        const float v_signed = vt;
        if (v_signed >= 0.4f) {
            const float dist_edge = (float)gl_host_min_i(50 - by, by - 0);
            const float roundoff = gl_host_clamp_f(dist_edge * 0.05f, 0.0f, 1.0f) * 0.2f - 0.2f;
            if (v_signed - 0.4f + roundoff >= 0.0f) {
                const float va = fabs(gl_ore_trilinear(ore_vein_a, lx, by, lz));
                const float vb = fabs(gl_ore_trilinear(ore_vein_b, lx, by, lz));
                if (0.08f - fmax(va, vb) >= 0.0f) {
                    ulong os0 = gl_mth_get_seed(bx, by, bz) ^ gl_rng_seeds[2];
                    ulong os1 = gl_rng_seeds[3];
                    if (gl_xoroshiro_next_float(&os0, &os1) <= 0.7f) {
                        const float rich = 0.1f + gl_host_clamp_f((fabs(vt) - 0.4f) * 5.0f, 0.0f, 1.0f) * 0.2f;
                        if (gl_xoroshiro_next_float(&os0, &os1) < rich && (-0.3f - ((float)(eval_root_13(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)))) < 0.0f) {
                            return (gl_xoroshiro_next_float(&os0, &os1) < 0.02f) ? 6 : 5;
                        }
                        return 7;
                    }
                }
            }
        }
    }
    if (ore_has_vein != 0 && by >= -60 && by < -8) {
        const float vt = gl_ore_trilinear(ore_toggle, lx, by, lz);
        const float v_signed = -vt;
        if (v_signed >= 0.4f) {
            const float dist_edge = (float)gl_host_min_i(-8 - by, by - -60);
            const float roundoff = gl_host_clamp_f(dist_edge * 0.05f, 0.0f, 1.0f) * 0.2f - 0.2f;
            if (v_signed - 0.4f + roundoff >= 0.0f) {
                const float va = fabs(gl_ore_trilinear(ore_vein_a, lx, by, lz));
                const float vb = fabs(gl_ore_trilinear(ore_vein_b, lx, by, lz));
                if (0.08f - fmax(va, vb) >= 0.0f) {
                    ulong os0 = gl_mth_get_seed(bx, by, bz) ^ gl_rng_seeds[4];
                    ulong os1 = gl_rng_seeds[5];
                    if (gl_xoroshiro_next_float(&os0, &os1) <= 0.7f) {
                        const float rich = 0.1f + gl_host_clamp_f((fabs(vt) - 0.4f) * 5.0f, 0.0f, 1.0f) * 0.2f;
                        if (gl_xoroshiro_next_float(&os0, &os1) < rich && (-0.3f - ((float)(eval_root_13(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)))) < 0.0f) {
                            return (gl_xoroshiro_next_float(&os0, &os1) < 0.02f) ? 9 : 8;
                        }
                        return 10;
                    }
                }
            }
        }
    }
    if ((by >= min_surface_level)) {
        if ((stone_above <= (1))) {
            if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x8ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                if ((by >= (97 + surface_depth * 2))) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.909f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= -0.5454f)) {
                        return 11;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.1818f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.1818f)) {
                        return 11;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.5454f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.909f)) {
                        return 11;
                    }
                    if ((water_height == -2147483648 || by >= (water_height + -1))) {
                        return 12;
                    }
                    return 13;
                }
            }
            if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x10ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                if ((by >= 62)) {
                    if ((!((by >= 63)))) {
                        if ((gl_get_n2d(1, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.0f && gl_get_n2d(1, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                            return 2;
                        }
                    }
                }
            }
            if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x20ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                if ((by >= 60)) {
                    if ((!((by >= 63)))) {
                        if ((gl_get_n2d(1, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.0f && gl_get_n2d(1, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                            return 2;
                        }
                    }
                }
            }
        }
        if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x49ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
            if ((stone_above <= (1))) {
                if ((by >= 256)) {
                    return 14;
                }
                if (((by + stone_above) >= (74 + surface_depth * 1))) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.909f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= -0.5454f)) {
                        return 15;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.1818f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.1818f)) {
                        return 15;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.5454f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.909f)) {
                        return 15;
                    }
                    {
                        const int cb_idx = (by + (int)floor(clay_offset * 4.0f + 0.5f)) % 192;
                        return (int)gl_clay_bands[cb_idx < 0 ? cb_idx + 192 : cb_idx];
                    }
                }
                if ((water_height == -2147483648 || by >= (water_height + -1))) {
                    if ((stone_below <= (1))) {
                        return 16;
                    }
                    return 17;
                }
                if ((!((surface_depth <= 0)))) {
                    return 14;
                }
                if ((water_height == -2147483648 || (by + stone_above) >= (water_height + -6 + surface_depth * -1))) {
                    return 18;
                }
                if ((stone_below <= (1))) {
                    return 1;
                }
                return 19;
            }
            if (((by + stone_above) >= (63 + surface_depth * -1))) {
                if ((by >= 63)) {
                    if ((!(((by + stone_above) >= (74 + surface_depth * 1))))) {
                        return 14;
                    }
                }
                {
                    const int cb_idx = (by + (int)floor(clay_offset * 4.0f + 0.5f)) % 192;
                    return (int)gl_clay_bands[cb_idx < 0 ? cb_idx + 192 : cb_idx];
                }
            }
            if ((stone_above <= (1 + surface_depth))) {
                if ((water_height == -2147483648 || (by + stone_above) >= (water_height + -6 + surface_depth * -1))) {
                    return 18;
                }
            }
        }
        if ((stone_above <= (1))) {
            if ((water_height == -2147483648 || by >= (water_height + -1))) {
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x6ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((surface_depth <= 0)) {
                        return 0;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x80ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((grad_x <= -4 || grad_z >= 4)) {
                        return 20;
                    }
                    if ((gl_get_n2d(2, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.0f && gl_get_n2d(2, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.2f)) {
                        return 20;
                    }
                    if ((gl_get_n2d(3, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.0f && gl_get_n2d(3, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.025f)) {
                        return 21;
                    }
                    if ((water_height == -2147483648 || by >= (water_height + -1))) {
                        return 22;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x100ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((grad_x <= -4 || grad_z >= 4)) {
                        return 1;
                    }
                    if ((gl_get_n2d(4, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.35f && gl_get_n2d(4, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.6f)) {
                        if ((water_height == -2147483648 || by >= (water_height + -1))) {
                            return 23;
                        }
                    }
                    if ((water_height == -2147483648 || by >= (water_height + -1))) {
                        return 22;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x200ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((grad_x <= -4 || grad_z >= 4)) {
                        return 1;
                    }
                    if ((water_height == -2147483648 || by >= (water_height + -1))) {
                        return 22;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x400ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(4, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.35f && gl_get_n2d(4, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.6f)) {
                        if ((water_height == -2147483648 || by >= (water_height + -1))) {
                            return 23;
                        }
                    }
                    if ((water_height == -2147483648 || by >= (water_height + -1))) {
                        return 22;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x800ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(5, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.0125f && gl_get_n2d(5, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.0125f)) {
                        return 24;
                    }
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x1000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(6, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.05f && gl_get_n2d(6, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.05f)) {
                        if ((stone_below <= (1))) {
                            return 1;
                        }
                        return 19;
                    }
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x2000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.121212125f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 1;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x1C000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((stone_below <= (1))) {
                        return 25;
                    }
                    return 26;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x20000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((stone_below <= (1))) {
                        return 25;
                    }
                    return 26;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x40000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x80000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= -0.4f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= -0.1f)) {
                        return 27;
                    }
                    if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= 0.0f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= 0.4f)) {
                        return 28;
                    }
                    if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= 0.4f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= 1.0e30f)) {
                        return 27;
                    }
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x20ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    return 29;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x100000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.21212122f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 1;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.060606062f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 11;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x200000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.24242425f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        if ((stone_below <= (1))) {
                            return 1;
                        }
                        return 19;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.121212125f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 1;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.121212125f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        if ((water_height == -2147483648 || by >= (water_height + -1))) {
                            return 12;
                        }
                        return 13;
                    }
                    if ((stone_below <= (1))) {
                        return 1;
                    }
                    return 19;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0xC00000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.21212122f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 11;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.11515152f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 30;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x1000000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((water_height == -2147483648 || by >= (water_height + -1))) {
                        return 22;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x2000000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    return 31;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x4000000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(7, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 1.2f && gl_get_n2d(7, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 11;
                    }
                }
                if ((water_height == -2147483648 || by >= (water_height + -1))) {
                    return 12;
                }
                return 13;
            }
        }
        if ((water_height == -2147483648 || (by + stone_above) >= (water_height + -6 + surface_depth * -1))) {
            if ((stone_above <= (1))) {
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x6ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((surface_depth <= 0)) {
                        return 2;
                    }
                }
            }
            if ((stone_above <= (1 + surface_depth))) {
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x80ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((grad_x <= -4 || grad_z >= 4)) {
                        return 20;
                    }
                    if ((gl_get_n2d(2, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.5f && gl_get_n2d(2, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.2f)) {
                        return 20;
                    }
                    if ((gl_get_n2d(3, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.0625f && gl_get_n2d(3, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.025f)) {
                        return 21;
                    }
                    if ((water_height == -2147483648 || by >= (water_height + -1))) {
                        return 22;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x100ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((grad_x <= -4 || grad_z >= 4)) {
                        return 1;
                    }
                    if ((gl_get_n2d(4, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.45f && gl_get_n2d(4, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.58f)) {
                        if ((water_height == -2147483648 || by >= (water_height + -1))) {
                            return 23;
                        }
                    }
                    if ((water_height == -2147483648 || by >= (water_height + -1))) {
                        return 22;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x200ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x400ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(4, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.45f && gl_get_n2d(4, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.58f)) {
                        if ((water_height == -2147483648 || by >= (water_height + -1))) {
                            return 23;
                        }
                    }
                    return 13;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x800ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(5, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.0125f && gl_get_n2d(5, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.0125f)) {
                        return 24;
                    }
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x1000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(6, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.05f && gl_get_n2d(6, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 0.05f)) {
                        if ((stone_below <= (1))) {
                            return 1;
                        }
                        return 19;
                    }
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x2000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.121212125f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 1;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x1C000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((stone_below <= (1))) {
                        return 25;
                    }
                    return 26;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x20000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((stone_below <= (1))) {
                        return 25;
                    }
                    return 26;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x40000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x80000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= -0.4f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= -0.1f)) {
                        return 27;
                    }
                    if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= 0.0f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= 0.4f)) {
                        return 28;
                    }
                    if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= 0.4f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= 1.0e30f)) {
                        return 27;
                    }
                    return 1;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x20ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    return 29;
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x100000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.21212122f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 1;
                    }
                }
                if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x200000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.24242425f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        if ((stone_below <= (1))) {
                            return 1;
                        }
                        return 19;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= 0.121212125f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 1;
                    }
                    if ((gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) >= -0.121212125f && gl_get_n2d(0, bx, bz, n2d_mask, n2d_cache, gl_perlin_padj_all, gl_perlin_origins) <= 1.0e30f)) {
                        return 13;
                    }
                    if ((stone_below <= (1))) {
                        return 1;
                    }
                    return 19;
                }
                return 13;
            }
            if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x1C000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                if ((stone_above <= (1 + surface_depth + (int)((surface_secondary + 1.0f) * 3.0f)))) {
                    return 25;
                }
            }
            if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x20000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                if ((stone_above <= (1 + surface_depth + (int)((surface_secondary + 1.0f) * 15.0f)))) {
                    return 25;
                }
            }
        }
        if ((stone_above <= (1))) {
            if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x280ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                return 1;
            }
            if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x18004000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
                if ((stone_below <= (1))) {
                    return 25;
                }
                return 26;
            }
            if ((stone_below <= (1))) {
                return 1;
            }
            return 19;
        }
    }
    if (gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, 0x80000ULL, 0x0ULL, 0x0ULL, 0x0ULL)) {
        if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= -0.4f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= -0.1f)) {
            return 27;
        }
        if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= 0.0f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= 0.4f)) {
            return 28;
        }
        if ((((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) >= 0.4f && ((float)(eval_root_8(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins))) <= 1.0e30f)) {
            return 27;
        }
    }
    if (gl_vertical_gradient(bx, by, bz, 0, 8, 0.125f, gl_rng_seeds[6], gl_rng_seeds[7])) {
        return 32;
    }
    return -1;
}

static const int32_t gl_ore_dx400[400] = {0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16,0,4,8,12,16};
static const int32_t gl_ore_dz400[400] = {0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16,0,0,0,0,0,4,4,4,4,4,8,8,8,8,8,12,12,12,12,12,16,16,16,16,16};
static const int32_t gl_ore_y400[400] = {-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-64,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-56,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-48,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-40,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-32,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-24,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-16,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,-8,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,16,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,24,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,32,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,40,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,48,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56,56};

int32_t GL_VANILLA_FN(gl_v_ow_apply_surface_chunk)(
    uint8_t* GL_RESTRICT out_voxels,
    uint16_t* GL_RESTRICT out_meta,
    uint8_t* GL_RESTRICT out_chunk_flag,
    int32_t origin_bx,
    int32_t origin_by,
    int32_t origin_bz,
    const uint8_t* GL_RESTRICT chunk_biomes,
    const float* GL_RESTRICT prelim_corners4,
    int32_t section_count,
    int32_t min_block_y,
    int64_t biome_zoom_seed,
    uint16_t* GL_RESTRICT out_heightmaps,
    const int32_t* GL_RESTRICT gl_perlin_padj_all,
    const double* GL_RESTRICT gl_perlin_origins,
    const uint8_t* GL_RESTRICT gl_clay_bands,
    const uint64_t* GL_RESTRICT gl_rng_seeds,
    int32_t generate_flat_bedrock
) {
    (void)origin_by;
    (void)gl_perlin_padj_all; (void)gl_perlin_origins; (void)gl_clay_bands; (void)gl_rng_seeds; (void)generate_flat_bedrock;
    if (out_voxels == NULL || out_meta == NULL || out_chunk_flag == NULL || chunk_biomes == NULL || prelim_corners4 == NULL || section_count <= 0 || section_count > 64) {
        return -1;
    }
    const int q_size_y = section_count * 4;
    const int min_qx = origin_bx >> 2;
    const int min_qy = min_block_y >> 2;
    const int min_qz = origin_bz >> 2;
    const int max_block_y = min_block_y + section_count * 16 - 1;
    int top_non_empty_sec = -1;
    for (int s = section_count - 1; s >= 0; --s) {
        const uint64_t* GL_RESTRICT w = (const uint64_t*)(out_voxels + ((size_t)s << 12));
        uint64_t acc = 0ULL;
        for (int i = 0; i < 512; ++i) { acc |= w[i]; }
        if (acc != 0ULL) { top_non_empty_sec = s; break; }
    }
    const int scan_max_y = top_non_empty_sec >= 0 ? (min_block_y + top_non_empty_sec * 16 + 15) : (min_block_y - 1);
    int max_written_y = scan_max_y;
    int col_world_surface[256];
    int col_surf_biome[256];
    int chunk_special_flag = 0;
    for (int lz = 0; lz < 16; ++lz) {
        const int bz = origin_bz + lz;
        for (int lx = 0; lx < 16; ++lx) {
            const int bx = origin_bx + lx;
            const int col_idx = (lz << 4) | lx;
            int world_surf_y = min_block_y;
            for (int y = scan_max_y; y >= min_block_y; --y) {
                const int s_idx = (y - min_block_y) >> 4;
                if (out_voxels[s_idx * 4096 + (((y & 15) << 8) | col_idx)] != 0) {
                    world_surf_y = y + 1;
                    break;
                }
            }
            const int surf_biome = gl_biome_manager_get(bx, world_surf_y, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y);
            col_surf_biome[col_idx] = surf_biome;
            if (surf_biome == GL_BIOME_ERODED_BADLANDS) {
                const int by = 0;
                const float bs = fabs((float)(eval_root_16(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)) * 8.25f);
                const float bp = (float)(eval_root_17(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)) * 15.0f;
                const float pbuf = fmin(bs, bp);
                if (pbuf > 0.0f) {
                    const float pfloor = fabs((float)(eval_root_18(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)) * 1.5f);
                    const float ext_top = 64.0f + fmin(pbuf * pbuf * 2.5f, ceil(pfloor * 50.0f) + 24.0f);
                    const int ext_start_y = gl_host_min_i((int)floor(ext_top), max_block_y);
                    if (world_surf_y <= ext_start_y) {
                        int hit_water = 0;
                        for (int ey = ext_start_y; ey >= min_block_y; --ey) {
                            const uchar ec = out_voxels[((ey - min_block_y) >> 4) * 4096 + (((ey & 15) << 8) | col_idx)];
                            if (ec == 1) break;
                            if (ec == 2) { hit_water = 1; break; }
                        }
                        if (hit_water == 0) {
                            for (int ey = ext_start_y; ey >= min_block_y; --ey) {
                                const int ev_idx = ((ey - min_block_y) >> 4) * 4096 + (((ey & 15) << 8) | col_idx);
                                if (out_voxels[ev_idx] != 0) break;
                                out_voxels[ev_idx] = 1;
                            }
                            if (ext_start_y + 1 > world_surf_y) world_surf_y = ext_start_y + 1;
                        }
                    }
                }
            }
            col_world_surface[col_idx] = world_surf_y;
            if (world_surf_y > max_written_y) max_written_y = world_surf_y;
        }
    }
    if (chunk_special_flag == 0) {
        GL_ALIGNAS(32) float col_surf_noise[256];
        GL_ALIGNAS(32) float col_surf_sec[256];
        GL_ALIGNAS(32) float col_clay_off[256];
#if defined(GL_HAS_VEC8)
        {
            const __m256i by_v8 = _mm256_setzero_si256();
            const __m256i lx_lo = _mm256_add_epi32(_mm256_set1_epi32(origin_bx), _mm256_setr_epi32(0, 1, 2, 3, 4, 5, 6, 7));
            const __m256i lx_hi = _mm256_add_epi32(_mm256_set1_epi32(origin_bx), _mm256_setr_epi32(8, 9, 10, 11, 12, 13, 14, 15));
            (void)by_v8;
            for (int lz = 0; lz < 16; ++lz) {
                const __m256i bz_v8 = _mm256_set1_epi32(origin_bz + lz);
                const int row = lz << 4;
                __m256i bx_v8 = lx_lo;
                _mm256_store_ps(col_surf_noise + row, eval_root_0_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins));
                _mm256_store_ps(col_surf_sec + row, eval_root_14_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins));
                _mm256_store_ps(col_clay_off + row, eval_root_15_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins));
                bx_v8 = lx_hi;
                _mm256_store_ps(col_surf_noise + row + 8, eval_root_0_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins));
                _mm256_store_ps(col_surf_sec + row + 8, eval_root_14_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins));
                _mm256_store_ps(col_clay_off + row + 8, eval_root_15_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins));
            }
        }
#else
        for (int lz = 0; lz < 16; ++lz) {
            const int bz = origin_bz + lz;
            const int by = 0; (void)by;
            for (int lx = 0; lx < 16; ++lx) {
                const int bx = origin_bx + lx;
                const int ci = (lz << 4) | lx;
                col_surf_noise[ci] = (float)(eval_root_0(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins));
                col_surf_sec[ci] = (float)(eval_root_14(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins));
                col_clay_off[ci] = (float)(eval_root_15(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins));
            }
        }
#endif
        int ore_has_vein = 0;
        GL_ALIGNAS(32) float ore_toggle[400];
        GL_ALIGNAS(32) float ore_vein_a[400];
        GL_ALIGNAS(32) float ore_vein_b[400];
#if defined(GL_HAS_VEC8)
        {
            const __m256i ox_v8 = _mm256_set1_epi32(origin_bx);
            const __m256i oz_v8 = _mm256_set1_epi32(origin_bz);
            for (int oidx = 0; oidx < 400; oidx += 8) {
                const __m256i bx_v8 = _mm256_add_epi32(ox_v8, _mm256_loadu_si256((const __m256i*)(gl_ore_dx400 + oidx)));
                const __m256i by_v8 = _mm256_loadu_si256((const __m256i*)(gl_ore_y400 + oidx));
                const __m256i bz_v8 = _mm256_add_epi32(oz_v8, _mm256_loadu_si256((const __m256i*)(gl_ore_dz400 + oidx)));
                const __m256 ov_v8 = eval_root_10_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins);
                _mm256_store_ps(ore_toggle + oidx, ov_v8);
                if (ore_has_vein == 0) {
                    for (int k = 0; k < 8; ++k) {
                        const int by = gl_ore_y400[oidx + k];
                        const float ov = ore_toggle[oidx + k];
                        if ((by >= 0 && by <= 56 && ov >= 0.38f) || (by >= -64 && by <= 0 && ov <= -0.38f)) { ore_has_vein = 1; break; }
                    }
                }
            }
            if (ore_has_vein != 0) {
                for (int oidx = 0; oidx < 400; oidx += 8) {
                    const __m256i bx_v8 = _mm256_add_epi32(ox_v8, _mm256_loadu_si256((const __m256i*)(gl_ore_dx400 + oidx)));
                    const __m256i by_v8 = _mm256_loadu_si256((const __m256i*)(gl_ore_y400 + oidx));
                    const __m256i bz_v8 = _mm256_add_epi32(oz_v8, _mm256_loadu_si256((const __m256i*)(gl_ore_dz400 + oidx)));
                    _mm256_store_ps(ore_vein_a + oidx, eval_root_11_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins));
                    _mm256_store_ps(ore_vein_b + oidx, eval_root_12_v8(bx_v8, by_v8, bz_v8, gl_perlin_padj_all, gl_perlin_origins));
                }
            }
        }
#else
        for (int oidx = 0; oidx < 400; ++oidx) {
            const int bx = origin_bx + gl_ore_dx400[oidx];
            const int by = gl_ore_y400[oidx];
            const int bz = origin_bz + gl_ore_dz400[oidx];
            const float ov = (float)(eval_root_10(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins));
            ore_toggle[oidx] = ov;
            if ((by >= 0 && by <= 56 && ov >= 0.38f) || (by >= -64 && by <= 0 && ov <= -0.38f)) { ore_has_vein = 1; }
        }
        if (ore_has_vein != 0) {
            for (int oidx = 0; oidx < 400; ++oidx) {
                const int bx = origin_bx + gl_ore_dx400[oidx];
                const int by = gl_ore_y400[oidx];
                const int bz = origin_bz + gl_ore_dz400[oidx];
                ore_vein_a[oidx] = (float)(eval_root_11(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins));
                ore_vein_b[oidx] = (float)(eval_root_12(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins));
            }
        }
#endif
        for (int lz = 0; lz < 16; ++lz) {
            const int bz = origin_bz + lz;
            for (int lx = 0; lx < 16; ++lx) {
                const int bx = origin_bx + lx;
                const int col_idx = (lz << 4) | lx;
                const int world_surf_y = col_world_surface[col_idx];
                const int surf_biome = col_surf_biome[col_idx];
                (void)surf_biome;
                const int grad_x = col_world_surface[(lz << 4) | gl_host_min_i(lx + 1, 15)] - col_world_surface[(lz << 4) | gl_host_max_i(lx - 1, 0)];
                const int grad_z = col_world_surface[(gl_host_min_i(lz + 1, 15) << 4) | lx] - col_world_surface[(gl_host_max_i(lz - 1, 0) << 4) | lx];
                const int by = 0;
                (void)by;
                const float surf_noise_val = col_surf_noise[col_idx];
                ulong ns0 = gl_mth_get_seed(bx, 0, bz) ^ gl_rng_seeds[8];
                ulong ns1 = gl_rng_seeds[9];
                const int surface_depth = (int)(surf_noise_val * 2.75f + 3.0f + gl_xoroshiro_next_double_f32(&ns0, &ns1) * 0.25f);
                const float surface_secondary = col_surf_sec[col_idx];
                const float clay_offset = col_clay_off[col_idx];
                    const float pfx = (float)lx * 0.0625f;
                    const float pfz = (float)lz * 0.0625f;
                    const float px0 = prelim_corners4[0] + pfx * (prelim_corners4[1] - prelim_corners4[0]);
                    const float px1 = prelim_corners4[2] + pfx * (prelim_corners4[3] - prelim_corners4[2]);
                    const float prelim_val = px0 + pfz * (px1 - px0);
                    const int min_surface_level = (int)floor(prelim_val) + surface_depth - 8;
                    uint n2d_mask = 0u;
                    float n2d_cache[8] = {0};
                    int stone_above = 0;
                    int water_height = -2147483648;
                    int next_ceiling_y = 2147483647;
                    const int start_y = gl_host_min_i(world_surf_y, max_block_y);
                    for (int y = start_y; y >= min_block_y; --y) {
                        const int s_idx = (y - min_block_y) >> 4;
                        const int ly = y & 15;
                        const int v_idx = s_idx * 4096 + ((ly << 8) | col_idx);
                        const uchar old_code = out_voxels[v_idx];
                        if (old_code == 0) {
                            stone_above = 0;
                            water_height = -2147483648;
                        } else if (old_code == 2 || old_code == 3) {
                            if (water_height == -2147483648) water_height = y + 1;
                        } else {
                            if (next_ceiling_y >= y) {
                                next_ceiling_y = min_block_y;
                                for (int look_y = y - 1; look_y >= min_block_y; --look_y) {
                                    const int ls = (look_y - min_block_y) >> 4;
                                    const uchar nc = out_voxels[ls * 4096 + (((look_y & 15) << 8) | col_idx)];
                                    if (nc == 0 || nc == 2 || nc == 3) { next_ceiling_y = look_y + 1; break; }
                                }
                            }
                            stone_above++;
                            const int stone_below = y - next_ceiling_y + 1;
                            const int mat = gl_eval_material_rule(
                                bx, y, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y,
                                surface_depth, surface_secondary, min_surface_level,
                                grad_x, grad_z, stone_above, stone_below, water_height, clay_offset,
                                lx, lz, ore_has_vein, ore_toggle, ore_vein_a, ore_vein_b,
                                &n2d_mask, n2d_cache,
                                gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);
                            if (mat >= 0) { out_voxels[v_idx] = (uchar)mat; }
                        }
                    }
                    if (surf_biome == GL_BIOME_FROZEN_OCEAN || surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN) {
                        const float ice_surf = fabs((float)(eval_root_19(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)) * 8.25f);
                        const float ice_pil = (float)(eval_root_20(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)) * 15.0f;
                        const float iceberg = fmin(ice_surf, ice_pil);
                        if (iceberg > 1.8f) {
                            const float ice_roof = fabs((float)(eval_root_21(bx, by, bz, gl_perlin_padj_all, gl_perlin_origins)) * 1.5f);
                            float top = fmin(iceberg * iceberg * 1.2f, ceil(ice_roof * 40.0f) + 14.0f);
                            if (surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN || gl_frozen_ocean_should_melt(bx, bz)) { top -= 2.0f; }
                            if (top > 2.0f) {
                                const int ext_bot = (int)((float)63 - top - 7.0f);
                                const int ext_top = (int)(top + (float)63);
                                ulong fs0 = gl_mth_get_seed(bx, 0, bz) ^ gl_rng_seeds[8];
                                ulong fs1 = gl_rng_seeds[9];
                                const int max_snow = 2 + gl_xoroshiro_next_int(&fs0, &fs1, 4u);
                                const int min_snow_y = 81 + gl_xoroshiro_next_int(&fs0, &fs1, 10u);
                                int snow_d = 0;
                                const int fy_start = gl_host_min_i(gl_host_max_i(world_surf_y, ext_top + 1), max_block_y);
                                if (fy_start > max_written_y) max_written_y = fy_start;
                                const int fy_end = gl_host_max_i(min_surface_level, min_block_y);
                                for (int fy = fy_start; fy >= fy_end; --fy) {
                                    const int fv_idx = ((fy - min_block_y) >> 4) * 4096 + (((fy & 15) << 8) | col_idx);
                                    const uchar fc = out_voxels[fv_idx];
                                    int place_ice = 0;
                                    if (fc == 0 && fy < ext_top && gl_xoroshiro_next_double_f32(&fs0, &fs1) > 0.01f) place_ice = 1;
                                    else if (fc == 2 && fy > ext_bot && fy < 63 && gl_xoroshiro_next_double_f32(&fs0, &fs1) > 0.15f) place_ice = 1;
                                    if (place_ice != 0) {
                                        if (snow_d <= max_snow && fy > min_snow_y) { out_voxels[fv_idx] = (uchar)22; snow_d++; }
                                        else { out_voxels[fv_idx] = (uchar)20; }
                                    }
                                }
                            }
                        }
                    }
            }
        }
    }
    if (out_heightmaps != NULL) {
        const int hm_start_ry = max_written_y >= min_block_y ? gl_host_min_i(section_count * 16 - 1, max_written_y - min_block_y) : -1;
        for (int col_idx = 0; col_idx < 256; ++col_idx) {
            int col_hm_surf = 0;
            int col_hm_ocean = 0;
            for (int ry = hm_start_ry; ry >= 0; --ry) {
                const uint c = (uint)out_voxels[(ry >> 4) * 4096 + (((ry & 15) << 8) | col_idx)];
                if (c != 0u) {
                    const ulong c_bit = (1ULL << c);
                    if (col_hm_surf == 0 && (0x1FFFFFFFFEULL & c_bit) != 0ULL) col_hm_surf = ry + 1;
                    if ((0x1FFF7FFFF2ULL & c_bit) != 0ULL) {
                        col_hm_ocean = ry + 1;
                        if (col_hm_surf == 0) col_hm_surf = ry + 1;
                        break;
                    }
                }
            }
            out_heightmaps[col_idx] = (ushort)col_hm_surf;
            out_heightmaps[256 + col_idx] = (ushort)col_hm_ocean;
        }
    }
    for (int s = 0; s < section_count; ++s) {
        const uchar* __restrict__ sv = out_voxels + ((size_t)s << 12);
        uint non_empty = 0u;
        uint fluid_cnt = 0u;
        uint first_c = (uint)sv[0];
        uint uniform_flag = 1u;
        for (int i = 0; i < 4096; ++i) {
            const uint c = (uint)sv[i];
            if (c != first_c) uniform_flag = 0u;
            if (c != 0u) non_empty++;
            if (c == 2u || c == 3u) fluid_cnt++;
        }
        out_meta[s * 4 + 0] = (ushort)non_empty;
        out_meta[s * 4 + 1] = (ushort)uniform_flag;
        out_meta[s * 4 + 2] = (ushort)first_c;
        out_meta[s * 4 + 3] = (ushort)fluid_cnt;
    }
    *out_chunk_flag = (uchar)(chunk_special_flag != 0 ? 1 : 0);
    return 0;
}
