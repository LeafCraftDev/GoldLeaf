/*
 * Hardware AES-NI + SSE4.1 single-stream and interleaved 8-way/4-way AES-128-CFB8
 * cipher kernels for GoldLeaf ABI 5u (goldleaf-ADR-028, goldleaf-ADR-051, S-001, S-002, S-004).
 *
 * Portable C11 baseline TU: AES-NI instructions are isolated inside target("aes,sse4.1")
 * functions dispatched strictly behind a runtime CPUID.01H:ECX (AES + SSE4.1) check so
 * older x86_64 CPUs never hit SIGILL and non-x86_64 hosts compile cleanly and return
 * GL_ERR_UNAVAILABLE (falling back to OpenSSL / Java JCE). Zero dynamic allocation.
 */

#include "goldleaf_native.h"

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#if (defined(__x86_64__) || defined(_M_X64)) && (defined(__GNUC__) || defined(__clang__))
#include <cpuid.h>
#include <immintrin.h>
#define GL_HAS_X86_AESNI_TU 1
#else
#define GL_HAS_X86_AESNI_TU 0
#endif

static void gl_aes_secure_zero(void* ptr, size_t len) {
    volatile uint8_t* p = (volatile uint8_t*)ptr;
    while (len-- > 0u) {
        *p++ = 0u;
    }
}

#if GL_HAS_X86_AESNI_TU

static int gl_cpu_supports_aesni_sse41(void) {
    unsigned int eax = 0u, ebx = 0u, ecx = 0u, edx = 0u;
    if (!__get_cpuid(1u, &eax, &ebx, &ecx, &edx)) {
        return 0;
    }
    /* ECX bit 25 = AES-NI, ECX bit 19 = SSE4.1 */
    return ((ecx & (1u << 25)) != 0u) && ((ecx & (1u << 19)) != 0u);
}

__attribute__((target("aes,sse4.1")))
static inline __m128i gl_aes128_assist(__m128i temp1, __m128i temp2) {
    temp2 = _mm_shuffle_epi32(temp2, 0xff);
    __m128i temp3 = _mm_slli_si128(temp1, 0x4);
    temp1 = _mm_xor_si128(temp1, temp3);
    temp3 = _mm_slli_si128(temp3, 0x4);
    temp1 = _mm_xor_si128(temp1, temp3);
    temp3 = _mm_slli_si128(temp3, 0x4);
    temp1 = _mm_xor_si128(temp1, temp3);
    return _mm_xor_si128(temp1, temp2);
}

__attribute__((target("aes,sse4.1")))
static void gl_aes128_cfb8_init_aesni(uint8_t* ctx192, const uint8_t* key16, const uint8_t* iv16) {
    __m128i k = _mm_loadu_si128((const __m128i*)key16);
    _mm_storeu_si128((__m128i*)(ctx192 + 0), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x01)); _mm_storeu_si128((__m128i*)(ctx192 + 16), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x02)); _mm_storeu_si128((__m128i*)(ctx192 + 32), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x04)); _mm_storeu_si128((__m128i*)(ctx192 + 48), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x08)); _mm_storeu_si128((__m128i*)(ctx192 + 64), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x10)); _mm_storeu_si128((__m128i*)(ctx192 + 80), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x20)); _mm_storeu_si128((__m128i*)(ctx192 + 96), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x40)); _mm_storeu_si128((__m128i*)(ctx192 + 112), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x80)); _mm_storeu_si128((__m128i*)(ctx192 + 128), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x1b)); _mm_storeu_si128((__m128i*)(ctx192 + 144), k);
    k = gl_aes128_assist(k, _mm_aeskeygenassist_si128(k, 0x36)); _mm_storeu_si128((__m128i*)(ctx192 + 160), k);
    _mm_storeu_si128((__m128i*)(ctx192 + 176), _mm_loadu_si128((const __m128i*)iv16));
}

__attribute__((target("aes,sse4.1")))
static void gl_aes128_cfb8_enc_1way_aesni(uint8_t* ctx192, uint8_t* buf, size_t len) {
    const __m128i r0 = _mm_loadu_si128((const __m128i*)(ctx192 + 0));
    const __m128i r1 = _mm_loadu_si128((const __m128i*)(ctx192 + 16));
    const __m128i r2 = _mm_loadu_si128((const __m128i*)(ctx192 + 32));
    const __m128i r3 = _mm_loadu_si128((const __m128i*)(ctx192 + 48));
    const __m128i r4 = _mm_loadu_si128((const __m128i*)(ctx192 + 64));
    const __m128i r5 = _mm_loadu_si128((const __m128i*)(ctx192 + 80));
    const __m128i r6 = _mm_loadu_si128((const __m128i*)(ctx192 + 96));
    const __m128i r7 = _mm_loadu_si128((const __m128i*)(ctx192 + 112));
    const __m128i r8 = _mm_loadu_si128((const __m128i*)(ctx192 + 128));
    const __m128i r9 = _mm_loadu_si128((const __m128i*)(ctx192 + 144));
    const __m128i r10 = _mm_loadu_si128((const __m128i*)(ctx192 + 160));
    __m128i s = _mm_loadu_si128((const __m128i*)(ctx192 + 176));

    for (size_t i = 0u; i < len; i++) {
        __m128i t = _mm_xor_si128(s, r0);
        t = _mm_aesenc_si128(t, r1);
        t = _mm_aesenc_si128(t, r2);
        t = _mm_aesenc_si128(t, r3);
        t = _mm_aesenc_si128(t, r4);
        t = _mm_aesenc_si128(t, r5);
        t = _mm_aesenc_si128(t, r6);
        t = _mm_aesenc_si128(t, r7);
        t = _mm_aesenc_si128(t, r8);
        t = _mm_aesenc_si128(t, r9);
        t = _mm_aesenclast_si128(t, r10);
        uint8_t c = (uint8_t)_mm_cvtsi128_si32(t) ^ buf[i];
        buf[i] = c;
        s = _mm_insert_epi8(_mm_srli_si128(s, 1), (int)c, 15);
    }
    _mm_storeu_si128((__m128i*)(ctx192 + 176), s);
}

__attribute__((target("aes,sse4.1")))
static void gl_aes128_cfb8_dec_1way_aesni(uint8_t* ctx192, uint8_t* buf, size_t len) {
    const __m128i r0 = _mm_loadu_si128((const __m128i*)(ctx192 + 0));
    const __m128i r1 = _mm_loadu_si128((const __m128i*)(ctx192 + 16));
    const __m128i r2 = _mm_loadu_si128((const __m128i*)(ctx192 + 32));
    const __m128i r3 = _mm_loadu_si128((const __m128i*)(ctx192 + 48));
    const __m128i r4 = _mm_loadu_si128((const __m128i*)(ctx192 + 64));
    const __m128i r5 = _mm_loadu_si128((const __m128i*)(ctx192 + 80));
    const __m128i r6 = _mm_loadu_si128((const __m128i*)(ctx192 + 96));
    const __m128i r7 = _mm_loadu_si128((const __m128i*)(ctx192 + 112));
    const __m128i r8 = _mm_loadu_si128((const __m128i*)(ctx192 + 128));
    const __m128i r9 = _mm_loadu_si128((const __m128i*)(ctx192 + 144));
    const __m128i r10 = _mm_loadu_si128((const __m128i*)(ctx192 + 160));
    __m128i s = _mm_loadu_si128((const __m128i*)(ctx192 + 176));

    size_t i = 0u;
    if (len >= 8u) {
        uint8_t win[24];
        _mm_storeu_si128((__m128i*)win, s);
        for (; i + 8u <= len; i += 8u) {
            memcpy(win + 16, buf + i, 8u);
            __m128i t0 = _mm_xor_si128(_mm_loadu_si128((const __m128i*)(win + 0)), r0);
            __m128i t1 = _mm_xor_si128(_mm_loadu_si128((const __m128i*)(win + 1)), r0);
            __m128i t2 = _mm_xor_si128(_mm_loadu_si128((const __m128i*)(win + 2)), r0);
            __m128i t3 = _mm_xor_si128(_mm_loadu_si128((const __m128i*)(win + 3)), r0);
            __m128i t4 = _mm_xor_si128(_mm_loadu_si128((const __m128i*)(win + 4)), r0);
            __m128i t5 = _mm_xor_si128(_mm_loadu_si128((const __m128i*)(win + 5)), r0);
            __m128i t6 = _mm_xor_si128(_mm_loadu_si128((const __m128i*)(win + 6)), r0);
            __m128i t7 = _mm_xor_si128(_mm_loadu_si128((const __m128i*)(win + 7)), r0);
#define GL_DEC_R(rv) \
            t0 = _mm_aesenc_si128(t0, rv); \
            t1 = _mm_aesenc_si128(t1, rv); \
            t2 = _mm_aesenc_si128(t2, rv); \
            t3 = _mm_aesenc_si128(t3, rv); \
            t4 = _mm_aesenc_si128(t4, rv); \
            t5 = _mm_aesenc_si128(t5, rv); \
            t6 = _mm_aesenc_si128(t6, rv); \
            t7 = _mm_aesenc_si128(t7, rv);
            GL_DEC_R(r1); GL_DEC_R(r2); GL_DEC_R(r3); GL_DEC_R(r4); GL_DEC_R(r5);
            GL_DEC_R(r6); GL_DEC_R(r7); GL_DEC_R(r8); GL_DEC_R(r9);
#undef GL_DEC_R
            t0 = _mm_aesenclast_si128(t0, r10);
            t1 = _mm_aesenclast_si128(t1, r10);
            t2 = _mm_aesenclast_si128(t2, r10);
            t3 = _mm_aesenclast_si128(t3, r10);
            t4 = _mm_aesenclast_si128(t4, r10);
            t5 = _mm_aesenclast_si128(t5, r10);
            t6 = _mm_aesenclast_si128(t6, r10);
            t7 = _mm_aesenclast_si128(t7, r10);
            buf[i + 0u] = (uint8_t)_mm_cvtsi128_si32(t0) ^ win[16];
            buf[i + 1u] = (uint8_t)_mm_cvtsi128_si32(t1) ^ win[17];
            buf[i + 2u] = (uint8_t)_mm_cvtsi128_si32(t2) ^ win[18];
            buf[i + 3u] = (uint8_t)_mm_cvtsi128_si32(t3) ^ win[19];
            buf[i + 4u] = (uint8_t)_mm_cvtsi128_si32(t4) ^ win[20];
            buf[i + 5u] = (uint8_t)_mm_cvtsi128_si32(t5) ^ win[21];
            buf[i + 6u] = (uint8_t)_mm_cvtsi128_si32(t6) ^ win[22];
            buf[i + 7u] = (uint8_t)_mm_cvtsi128_si32(t7) ^ win[23];
            s = _mm_loadu_si128((const __m128i*)(win + 8));
            _mm_storeu_si128((__m128i*)win, s);
        }
        gl_aes_secure_zero(win, sizeof(win));
    }

    for (; i < len; i++) {
        __m128i t = _mm_xor_si128(s, r0);
        t = _mm_aesenc_si128(t, r1);
        t = _mm_aesenc_si128(t, r2);
        t = _mm_aesenc_si128(t, r3);
        t = _mm_aesenc_si128(t, r4);
        t = _mm_aesenc_si128(t, r5);
        t = _mm_aesenc_si128(t, r6);
        t = _mm_aesenc_si128(t, r7);
        t = _mm_aesenc_si128(t, r8);
        t = _mm_aesenc_si128(t, r9);
        t = _mm_aesenclast_si128(t, r10);
        uint8_t c = buf[i];
        buf[i] = (uint8_t)_mm_cvtsi128_si32(t) ^ c;
        s = _mm_insert_epi8(_mm_srli_si128(s, 1), (int)c, 15);
    }
    _mm_storeu_si128((__m128i*)(ctx192 + 176), s);
}

#define GL_LD_RK(c, off) _mm_loadu_si128((const __m128i*)((c) + (off)))

#define GL_ENC4_R(off) \
    t0 = _mm_aesenc_si128(t0, GL_LD_RK(c0, off)); \
    t1 = _mm_aesenc_si128(t1, GL_LD_RK(c1, off)); \
    t2 = _mm_aesenc_si128(t2, GL_LD_RK(c2, off)); \
    t3 = _mm_aesenc_si128(t3, GL_LD_RK(c3, off));

__attribute__((target("aes,sse4.1")))
static void gl_aes128_cfb8_enc_4way_aesni(uint8_t* const ctxs[4], uint8_t* const bufs[4], size_t len) {
    uint8_t* c0 = ctxs[0]; uint8_t* c1 = ctxs[1]; uint8_t* c2 = ctxs[2]; uint8_t* c3 = ctxs[3];
    uint8_t* b0 = bufs[0]; uint8_t* b1 = bufs[1]; uint8_t* b2 = bufs[2]; uint8_t* b3 = bufs[3];
    __m128i s0 = GL_LD_RK(c0, 176), s1 = GL_LD_RK(c1, 176), s2 = GL_LD_RK(c2, 176), s3 = GL_LD_RK(c3, 176);
    for (size_t i = 0u; i < len; i++) {
        __m128i t0 = _mm_xor_si128(s0, GL_LD_RK(c0, 0));
        __m128i t1 = _mm_xor_si128(s1, GL_LD_RK(c1, 0));
        __m128i t2 = _mm_xor_si128(s2, GL_LD_RK(c2, 0));
        __m128i t3 = _mm_xor_si128(s3, GL_LD_RK(c3, 0));
        GL_ENC4_R(16); GL_ENC4_R(32); GL_ENC4_R(48); GL_ENC4_R(64); GL_ENC4_R(80);
        GL_ENC4_R(96); GL_ENC4_R(112); GL_ENC4_R(128); GL_ENC4_R(144);
        t0 = _mm_aesenclast_si128(t0, GL_LD_RK(c0, 160));
        t1 = _mm_aesenclast_si128(t1, GL_LD_RK(c1, 160));
        t2 = _mm_aesenclast_si128(t2, GL_LD_RK(c2, 160));
        t3 = _mm_aesenclast_si128(t3, GL_LD_RK(c3, 160));
        uint8_t x0 = (uint8_t)_mm_cvtsi128_si32(t0) ^ b0[i]; b0[i] = x0;
        uint8_t x1 = (uint8_t)_mm_cvtsi128_si32(t1) ^ b1[i]; b1[i] = x1;
        uint8_t x2 = (uint8_t)_mm_cvtsi128_si32(t2) ^ b2[i]; b2[i] = x2;
        uint8_t x3 = (uint8_t)_mm_cvtsi128_si32(t3) ^ b3[i]; b3[i] = x3;
        s0 = _mm_insert_epi8(_mm_srli_si128(s0, 1), (int)x0, 15);
        s1 = _mm_insert_epi8(_mm_srli_si128(s1, 1), (int)x1, 15);
        s2 = _mm_insert_epi8(_mm_srli_si128(s2, 1), (int)x2, 15);
        s3 = _mm_insert_epi8(_mm_srli_si128(s3, 1), (int)x3, 15);
    }
    _mm_storeu_si128((__m128i*)(c0 + 176), s0);
    _mm_storeu_si128((__m128i*)(c1 + 176), s1);
    _mm_storeu_si128((__m128i*)(c2 + 176), s2);
    _mm_storeu_si128((__m128i*)(c3 + 176), s3);
}

__attribute__((target("aes,sse4.1")))
static void gl_aes128_cfb8_enc_4way_shared_aesni(
    uint8_t* const ctxs[4], const uint8_t* src, uint8_t* const dsts[4], size_t len
) {
    uint8_t* c0 = ctxs[0]; uint8_t* c1 = ctxs[1]; uint8_t* c2 = ctxs[2]; uint8_t* c3 = ctxs[3];
    uint8_t* b0 = dsts[0]; uint8_t* b1 = dsts[1]; uint8_t* b2 = dsts[2]; uint8_t* b3 = dsts[3];
    __m128i s0 = GL_LD_RK(c0, 176), s1 = GL_LD_RK(c1, 176), s2 = GL_LD_RK(c2, 176), s3 = GL_LD_RK(c3, 176);
    for (size_t i = 0u; i < len; i++) {
        uint8_t p = src[i];
        __m128i t0 = _mm_xor_si128(s0, GL_LD_RK(c0, 0));
        __m128i t1 = _mm_xor_si128(s1, GL_LD_RK(c1, 0));
        __m128i t2 = _mm_xor_si128(s2, GL_LD_RK(c2, 0));
        __m128i t3 = _mm_xor_si128(s3, GL_LD_RK(c3, 0));
        GL_ENC4_R(16); GL_ENC4_R(32); GL_ENC4_R(48); GL_ENC4_R(64); GL_ENC4_R(80);
        GL_ENC4_R(96); GL_ENC4_R(112); GL_ENC4_R(128); GL_ENC4_R(144);
        t0 = _mm_aesenclast_si128(t0, GL_LD_RK(c0, 160));
        t1 = _mm_aesenclast_si128(t1, GL_LD_RK(c1, 160));
        t2 = _mm_aesenclast_si128(t2, GL_LD_RK(c2, 160));
        t3 = _mm_aesenclast_si128(t3, GL_LD_RK(c3, 160));
        uint8_t x0 = (uint8_t)_mm_cvtsi128_si32(t0) ^ p; b0[i] = x0;
        uint8_t x1 = (uint8_t)_mm_cvtsi128_si32(t1) ^ p; b1[i] = x1;
        uint8_t x2 = (uint8_t)_mm_cvtsi128_si32(t2) ^ p; b2[i] = x2;
        uint8_t x3 = (uint8_t)_mm_cvtsi128_si32(t3) ^ p; b3[i] = x3;
        s0 = _mm_insert_epi8(_mm_srli_si128(s0, 1), (int)x0, 15);
        s1 = _mm_insert_epi8(_mm_srli_si128(s1, 1), (int)x1, 15);
        s2 = _mm_insert_epi8(_mm_srli_si128(s2, 1), (int)x2, 15);
        s3 = _mm_insert_epi8(_mm_srli_si128(s3, 1), (int)x3, 15);
    }
    _mm_storeu_si128((__m128i*)(c0 + 176), s0);
    _mm_storeu_si128((__m128i*)(c1 + 176), s1);
    _mm_storeu_si128((__m128i*)(c2 + 176), s2);
    _mm_storeu_si128((__m128i*)(c3 + 176), s3);
}

#define GL_ENC8_R(off) \
    t0 = _mm_aesenc_si128(t0, GL_LD_RK(c0, off)); \
    t1 = _mm_aesenc_si128(t1, GL_LD_RK(c1, off)); \
    t2 = _mm_aesenc_si128(t2, GL_LD_RK(c2, off)); \
    t3 = _mm_aesenc_si128(t3, GL_LD_RK(c3, off)); \
    t4 = _mm_aesenc_si128(t4, GL_LD_RK(c4, off)); \
    t5 = _mm_aesenc_si128(t5, GL_LD_RK(c5, off)); \
    t6 = _mm_aesenc_si128(t6, GL_LD_RK(c6, off)); \
    t7 = _mm_aesenc_si128(t7, GL_LD_RK(c7, off));

__attribute__((target("aes,sse4.1")))
static void gl_aes128_cfb8_enc_8way_aesni(uint8_t* const ctxs[8], uint8_t* const bufs[8], size_t len) {
    uint8_t* c0 = ctxs[0]; uint8_t* c1 = ctxs[1]; uint8_t* c2 = ctxs[2]; uint8_t* c3 = ctxs[3];
    uint8_t* c4 = ctxs[4]; uint8_t* c5 = ctxs[5]; uint8_t* c6 = ctxs[6]; uint8_t* c7 = ctxs[7];
    uint8_t* b0 = bufs[0]; uint8_t* b1 = bufs[1]; uint8_t* b2 = bufs[2]; uint8_t* b3 = bufs[3];
    uint8_t* b4 = bufs[4]; uint8_t* b5 = bufs[5]; uint8_t* b6 = bufs[6]; uint8_t* b7 = bufs[7];
    __m128i s0 = GL_LD_RK(c0, 176), s1 = GL_LD_RK(c1, 176), s2 = GL_LD_RK(c2, 176), s3 = GL_LD_RK(c3, 176);
    __m128i s4 = GL_LD_RK(c4, 176), s5 = GL_LD_RK(c5, 176), s6 = GL_LD_RK(c6, 176), s7 = GL_LD_RK(c7, 176);
    for (size_t i = 0u; i < len; i++) {
        __m128i t0 = _mm_xor_si128(s0, GL_LD_RK(c0, 0));
        __m128i t1 = _mm_xor_si128(s1, GL_LD_RK(c1, 0));
        __m128i t2 = _mm_xor_si128(s2, GL_LD_RK(c2, 0));
        __m128i t3 = _mm_xor_si128(s3, GL_LD_RK(c3, 0));
        __m128i t4 = _mm_xor_si128(s4, GL_LD_RK(c4, 0));
        __m128i t5 = _mm_xor_si128(s5, GL_LD_RK(c5, 0));
        __m128i t6 = _mm_xor_si128(s6, GL_LD_RK(c6, 0));
        __m128i t7 = _mm_xor_si128(s7, GL_LD_RK(c7, 0));
        GL_ENC8_R(16); GL_ENC8_R(32); GL_ENC8_R(48); GL_ENC8_R(64); GL_ENC8_R(80);
        GL_ENC8_R(96); GL_ENC8_R(112); GL_ENC8_R(128); GL_ENC8_R(144);
        t0 = _mm_aesenclast_si128(t0, GL_LD_RK(c0, 160));
        t1 = _mm_aesenclast_si128(t1, GL_LD_RK(c1, 160));
        t2 = _mm_aesenclast_si128(t2, GL_LD_RK(c2, 160));
        t3 = _mm_aesenclast_si128(t3, GL_LD_RK(c3, 160));
        t4 = _mm_aesenclast_si128(t4, GL_LD_RK(c4, 160));
        t5 = _mm_aesenclast_si128(t5, GL_LD_RK(c5, 160));
        t6 = _mm_aesenclast_si128(t6, GL_LD_RK(c6, 160));
        t7 = _mm_aesenclast_si128(t7, GL_LD_RK(c7, 160));
        uint8_t x0 = (uint8_t)_mm_cvtsi128_si32(t0) ^ b0[i]; b0[i] = x0;
        uint8_t x1 = (uint8_t)_mm_cvtsi128_si32(t1) ^ b1[i]; b1[i] = x1;
        uint8_t x2 = (uint8_t)_mm_cvtsi128_si32(t2) ^ b2[i]; b2[i] = x2;
        uint8_t x3 = (uint8_t)_mm_cvtsi128_si32(t3) ^ b3[i]; b3[i] = x3;
        uint8_t x4 = (uint8_t)_mm_cvtsi128_si32(t4) ^ b4[i]; b4[i] = x4;
        uint8_t x5 = (uint8_t)_mm_cvtsi128_si32(t5) ^ b5[i]; b5[i] = x5;
        uint8_t x6 = (uint8_t)_mm_cvtsi128_si32(t6) ^ b6[i]; b6[i] = x6;
        uint8_t x7 = (uint8_t)_mm_cvtsi128_si32(t7) ^ b7[i]; b7[i] = x7;
        s0 = _mm_insert_epi8(_mm_srli_si128(s0, 1), (int)x0, 15);
        s1 = _mm_insert_epi8(_mm_srli_si128(s1, 1), (int)x1, 15);
        s2 = _mm_insert_epi8(_mm_srli_si128(s2, 1), (int)x2, 15);
        s3 = _mm_insert_epi8(_mm_srli_si128(s3, 1), (int)x3, 15);
        s4 = _mm_insert_epi8(_mm_srli_si128(s4, 1), (int)x4, 15);
        s5 = _mm_insert_epi8(_mm_srli_si128(s5, 1), (int)x5, 15);
        s6 = _mm_insert_epi8(_mm_srli_si128(s6, 1), (int)x6, 15);
        s7 = _mm_insert_epi8(_mm_srli_si128(s7, 1), (int)x7, 15);
    }
    _mm_storeu_si128((__m128i*)(c0 + 176), s0);
    _mm_storeu_si128((__m128i*)(c1 + 176), s1);
    _mm_storeu_si128((__m128i*)(c2 + 176), s2);
    _mm_storeu_si128((__m128i*)(c3 + 176), s3);
    _mm_storeu_si128((__m128i*)(c4 + 176), s4);
    _mm_storeu_si128((__m128i*)(c5 + 176), s5);
    _mm_storeu_si128((__m128i*)(c6 + 176), s6);
    _mm_storeu_si128((__m128i*)(c7 + 176), s7);
}

__attribute__((target("aes,sse4.1")))
static void gl_aes128_cfb8_enc_8way_shared_aesni(
    uint8_t* const ctxs[8], const uint8_t* src, uint8_t* const dsts[8], size_t len
) {
    uint8_t* c0 = ctxs[0]; uint8_t* c1 = ctxs[1]; uint8_t* c2 = ctxs[2]; uint8_t* c3 = ctxs[3];
    uint8_t* c4 = ctxs[4]; uint8_t* c5 = ctxs[5]; uint8_t* c6 = ctxs[6]; uint8_t* c7 = ctxs[7];
    uint8_t* b0 = dsts[0]; uint8_t* b1 = dsts[1]; uint8_t* b2 = dsts[2]; uint8_t* b3 = dsts[3];
    uint8_t* b4 = dsts[4]; uint8_t* b5 = dsts[5]; uint8_t* b6 = dsts[6]; uint8_t* b7 = dsts[7];
    __m128i s0 = GL_LD_RK(c0, 176), s1 = GL_LD_RK(c1, 176), s2 = GL_LD_RK(c2, 176), s3 = GL_LD_RK(c3, 176);
    __m128i s4 = GL_LD_RK(c4, 176), s5 = GL_LD_RK(c5, 176), s6 = GL_LD_RK(c6, 176), s7 = GL_LD_RK(c7, 176);
    for (size_t i = 0u; i < len; i++) {
        uint8_t p = src[i];
        __m128i t0 = _mm_xor_si128(s0, GL_LD_RK(c0, 0));
        __m128i t1 = _mm_xor_si128(s1, GL_LD_RK(c1, 0));
        __m128i t2 = _mm_xor_si128(s2, GL_LD_RK(c2, 0));
        __m128i t3 = _mm_xor_si128(s3, GL_LD_RK(c3, 0));
        __m128i t4 = _mm_xor_si128(s4, GL_LD_RK(c4, 0));
        __m128i t5 = _mm_xor_si128(s5, GL_LD_RK(c5, 0));
        __m128i t6 = _mm_xor_si128(s6, GL_LD_RK(c6, 0));
        __m128i t7 = _mm_xor_si128(s7, GL_LD_RK(c7, 0));
        GL_ENC8_R(16); GL_ENC8_R(32); GL_ENC8_R(48); GL_ENC8_R(64); GL_ENC8_R(80);
        GL_ENC8_R(96); GL_ENC8_R(112); GL_ENC8_R(128); GL_ENC8_R(144);
        t0 = _mm_aesenclast_si128(t0, GL_LD_RK(c0, 160));
        t1 = _mm_aesenclast_si128(t1, GL_LD_RK(c1, 160));
        t2 = _mm_aesenclast_si128(t2, GL_LD_RK(c2, 160));
        t3 = _mm_aesenclast_si128(t3, GL_LD_RK(c3, 160));
        t4 = _mm_aesenclast_si128(t4, GL_LD_RK(c4, 160));
        t5 = _mm_aesenclast_si128(t5, GL_LD_RK(c5, 160));
        t6 = _mm_aesenclast_si128(t6, GL_LD_RK(c6, 160));
        t7 = _mm_aesenclast_si128(t7, GL_LD_RK(c7, 160));
        uint8_t x0 = (uint8_t)_mm_cvtsi128_si32(t0) ^ p; b0[i] = x0;
        uint8_t x1 = (uint8_t)_mm_cvtsi128_si32(t1) ^ p; b1[i] = x1;
        uint8_t x2 = (uint8_t)_mm_cvtsi128_si32(t2) ^ p; b2[i] = x2;
        uint8_t x3 = (uint8_t)_mm_cvtsi128_si32(t3) ^ p; b3[i] = x3;
        uint8_t x4 = (uint8_t)_mm_cvtsi128_si32(t4) ^ p; b4[i] = x4;
        uint8_t x5 = (uint8_t)_mm_cvtsi128_si32(t5) ^ p; b5[i] = x5;
        uint8_t x6 = (uint8_t)_mm_cvtsi128_si32(t6) ^ p; b6[i] = x6;
        uint8_t x7 = (uint8_t)_mm_cvtsi128_si32(t7) ^ p; b7[i] = x7;
        s0 = _mm_insert_epi8(_mm_srli_si128(s0, 1), (int)x0, 15);
        s1 = _mm_insert_epi8(_mm_srli_si128(s1, 1), (int)x1, 15);
        s2 = _mm_insert_epi8(_mm_srli_si128(s2, 1), (int)x2, 15);
        s3 = _mm_insert_epi8(_mm_srli_si128(s3, 1), (int)x3, 15);
        s4 = _mm_insert_epi8(_mm_srli_si128(s4, 1), (int)x4, 15);
        s5 = _mm_insert_epi8(_mm_srli_si128(s5, 1), (int)x5, 15);
        s6 = _mm_insert_epi8(_mm_srli_si128(s6, 1), (int)x6, 15);
        s7 = _mm_insert_epi8(_mm_srli_si128(s7, 1), (int)x7, 15);
    }
    _mm_storeu_si128((__m128i*)(c0 + 176), s0);
    _mm_storeu_si128((__m128i*)(c1 + 176), s1);
    _mm_storeu_si128((__m128i*)(c2 + 176), s2);
    _mm_storeu_si128((__m128i*)(c3 + 176), s3);
    _mm_storeu_si128((__m128i*)(c4 + 176), s4);
    _mm_storeu_si128((__m128i*)(c5 + 176), s5);
    _mm_storeu_si128((__m128i*)(c6 + 176), s6);
    _mm_storeu_si128((__m128i*)(c7 + 176), s7);
}

#undef GL_LD_RK
#undef GL_ENC4_R
#undef GL_ENC8_R

static void gl_aes_sort_desc(uint8_t** ctxs, uint8_t** bufs, int32_t* lens, int n) {
    for (int i = 1; i < n; i++) {
        uint8_t* kc = ctxs[i];
        uint8_t* kb = bufs[i];
        int32_t kl = lens[i];
        int j = i - 1;
        while (j >= 0 && lens[j] < kl) {
            ctxs[j + 1] = ctxs[j];
            bufs[j + 1] = bufs[j];
            lens[j + 1] = lens[j];
            j--;
        }
        ctxs[j + 1] = kc;
        bufs[j + 1] = kb;
        lens[j + 1] = kl;
    }
}

static int gl_aes_compact(uint8_t** ctxs, uint8_t** bufs, int32_t* lens, int active) {
    int w = 0;
    for (int r = 0; r < active; r++) {
        if (lens[r] > 0) {
            if (w != r) {
                ctxs[w] = ctxs[r];
                bufs[w] = bufs[r];
                lens[w] = lens[r];
            }
            w++;
        }
    }
    return w;
}

static void gl_aes_batch_chunk(uint8_t** ctxs, uint8_t** bufs, int32_t* lens, int n) {
    gl_aes_sort_desc(ctxs, bufs, lens, n);
    int active = gl_aes_compact(ctxs, bufs, lens, n);

    while (active >= 8) {
        int32_t min_len = lens[7];
        for (int k = 0; k < 7; k++) {
            if (lens[k] < min_len) {
                min_len = lens[k];
            }
        }
        if (min_len > 0) {
            gl_aes128_cfb8_enc_8way_aesni(ctxs, bufs, (size_t)min_len);
            for (int k = 0; k < 8; k++) {
                bufs[k] += min_len;
                lens[k] -= min_len;
            }
        }
        active = gl_aes_compact(ctxs, bufs, lens, active);
        gl_aes_sort_desc(ctxs, bufs, lens, active);
    }

    while (active >= 4) {
        int32_t min_len = lens[3];
        for (int k = 0; k < 3; k++) {
            if (lens[k] < min_len) {
                min_len = lens[k];
            }
        }
        if (min_len > 0) {
            gl_aes128_cfb8_enc_4way_aesni(ctxs, bufs, (size_t)min_len);
            for (int k = 0; k < 4; k++) {
                bufs[k] += min_len;
                lens[k] -= min_len;
            }
        }
        active = gl_aes_compact(ctxs, bufs, lens, active);
        gl_aes_sort_desc(ctxs, bufs, lens, active);
    }

    for (int k = 0; k < active; k++) {
        if (lens[k] > 0) {
            gl_aes128_cfb8_enc_1way_aesni(ctxs[k], bufs[k], (size_t)lens[k]);
        }
    }
}

#endif /* GL_HAS_X86_AESNI_TU */

GL_EXPORT uint32_t gl_aes128_cfb8_caps(void) {
#if GL_HAS_X86_AESNI_TU
    return gl_cpu_supports_aesni_sse41() ? GL_AES_CAP_AESNI : 0u;
#else
    return 0u;
#endif
}

GL_EXPORT int32_t gl_aes128_cfb8_init(uint8_t* ctx192, const uint8_t* key16, const uint8_t* iv16) {
    if (GL_UNLIKELY(ctx192 == NULL || key16 == NULL || iv16 == NULL)) {
        return GL_ERR_NULL;
    }
#if GL_HAS_X86_AESNI_TU
    if (!gl_cpu_supports_aesni_sse41()) {
        return GL_ERR_UNAVAILABLE;
    }
    gl_aes128_cfb8_init_aesni(ctx192, key16, iv16);
    return GL_OK;
#else
    return GL_ERR_UNAVAILABLE;
#endif
}

GL_EXPORT int32_t gl_aes128_cfb8_encrypt_1way(uint8_t* ctx192, uint8_t* buf, int32_t len) {
    if (GL_UNLIKELY(ctx192 == NULL || (buf == NULL && len > 0))) {
        return GL_ERR_NULL;
    }
    if (GL_UNLIKELY(len < 0)) {
        return GL_ERR_INVALID_ARG;
    }
    if (len == 0) {
        return GL_OK;
    }
#if GL_HAS_X86_AESNI_TU
    if (!gl_cpu_supports_aesni_sse41()) {
        return GL_ERR_UNAVAILABLE;
    }
    gl_aes128_cfb8_enc_1way_aesni(ctx192, buf, (size_t)len);
    return GL_OK;
#else
    return GL_ERR_UNAVAILABLE;
#endif
}

GL_EXPORT int32_t gl_aes128_cfb8_decrypt_1way(uint8_t* ctx192, uint8_t* buf, int32_t len) {
    if (GL_UNLIKELY(ctx192 == NULL || (buf == NULL && len > 0))) {
        return GL_ERR_NULL;
    }
    if (GL_UNLIKELY(len < 0)) {
        return GL_ERR_INVALID_ARG;
    }
    if (len == 0) {
        return GL_OK;
    }
#if GL_HAS_X86_AESNI_TU
    if (!gl_cpu_supports_aesni_sse41()) {
        return GL_ERR_UNAVAILABLE;
    }
    gl_aes128_cfb8_dec_1way_aesni(ctx192, buf, (size_t)len);
    return GL_OK;
#else
    return GL_ERR_UNAVAILABLE;
#endif
}

GL_EXPORT int32_t gl_aes128_cfb8_encrypt_batch(
    const uint64_t* ctx_ptrs,
    const uint64_t* buf_ptrs,
    const int32_t* lens,
    int32_t count
) {
    if (GL_UNLIKELY(count < 0)) {
        return GL_ERR_INVALID_ARG;
    }
    if (count == 0) {
        return GL_OK;
    }
    if (GL_UNLIKELY(ctx_ptrs == NULL || buf_ptrs == NULL || lens == NULL)) {
        return GL_ERR_NULL;
    }
#if GL_HAS_X86_AESNI_TU
    if (!gl_cpu_supports_aesni_sse41()) {
        return GL_ERR_UNAVAILABLE;
    }
    enum { CHUNK_MAX = 64 };
    uint8_t* ctxs[CHUNK_MAX];
    uint8_t* bufs[CHUNK_MAX];
    int32_t chunk_lens[CHUNK_MAX];

    for (int32_t base = 0; base < count; base += CHUNK_MAX) {
        int32_t n = count - base;
        if (n > CHUNK_MAX) {
            n = CHUNK_MAX;
        }
        int valid = 0;
        for (int32_t i = 0; i < n; i++) {
            const int32_t l = lens[base + i];
            if (GL_UNLIKELY(l < 0)) {
                return GL_ERR_INVALID_ARG;
            }
            if (l > 0) {
                const uint64_t cptr = ctx_ptrs[base + i];
                const uint64_t bptr = buf_ptrs[base + i];
                if (GL_UNLIKELY(cptr == 0ULL || bptr == 0ULL)) {
                    return GL_ERR_NULL;
                }
                ctxs[valid] = (uint8_t*)(uintptr_t)cptr;
                bufs[valid] = (uint8_t*)(uintptr_t)bptr;
                chunk_lens[valid] = l;
                valid++;
            }
        }
        if (valid > 0) {
            gl_aes_batch_chunk(ctxs, bufs, chunk_lens, valid);
        }
    }
    return GL_OK;
#else
    return GL_ERR_UNAVAILABLE;
#endif
}

GL_EXPORT int32_t gl_aes128_cfb8_encrypt_shared_batch(
    const uint64_t* ctx_ptrs,
    const uint8_t* src,
    const uint64_t* dst_ptrs,
    int32_t len,
    int32_t count
) {
    if (GL_UNLIKELY(len < 0 || count < 0)) {
        return GL_ERR_INVALID_ARG;
    }
    if (len == 0 || count == 0) {
        return GL_OK;
    }
    if (GL_UNLIKELY(ctx_ptrs == NULL || src == NULL || dst_ptrs == NULL)) {
        return GL_ERR_NULL;
    }
#if GL_HAS_X86_AESNI_TU
    if (!gl_cpu_supports_aesni_sse41()) {
        return GL_ERR_UNAVAILABLE;
    }
    enum { CHUNK_MAX = 64 };
    uint8_t* ctxs[CHUNK_MAX];
    uint8_t* dsts[CHUNK_MAX];

    for (int32_t base = 0; base < count; base += CHUNK_MAX) {
        int32_t n = count - base;
        if (n > CHUNK_MAX) {
            n = CHUNK_MAX;
        }
        int valid = 0;
        for (int32_t i = 0; i < n; i++) {
            const uint64_t cptr = ctx_ptrs[base + i];
            const uint64_t dptr = dst_ptrs[base + i];
            if (GL_UNLIKELY(cptr == 0ULL || dptr == 0ULL)) {
                return GL_ERR_NULL;
            }
            ctxs[valid] = (uint8_t*)(uintptr_t)cptr;
            dsts[valid] = (uint8_t*)(uintptr_t)dptr;
            valid++;
        }
        int pos = 0;
        while (pos + 8 <= valid) {
            gl_aes128_cfb8_enc_8way_shared_aesni(ctxs + pos, src, dsts + pos, (size_t)len);
            pos += 8;
        }
        while (pos + 4 <= valid) {
            gl_aes128_cfb8_enc_4way_shared_aesni(ctxs + pos, src, dsts + pos, (size_t)len);
            pos += 4;
        }
        while (pos < valid) {
            memcpy(dsts[pos], src, (size_t)len);
            gl_aes128_cfb8_enc_1way_aesni(ctxs[pos], dsts[pos], (size_t)len);
            pos++;
        }
    }
    return GL_OK;
#else
    return GL_ERR_UNAVAILABLE;
#endif
}

GL_EXPORT void gl_aes128_cfb8_wipe(uint8_t* ctx192) {
    if (ctx192 != NULL) {
        gl_aes_secure_zero(ctx192, (size_t)GL_AES128_CFB8_CTX_BYTES);
    }
}
